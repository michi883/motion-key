package dev.motionkey.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import dev.motionkey.capture.CameraSession
import dev.motionkey.capture.CaptureDriver
import dev.motionkey.capture.CaptureSession
import dev.motionkey.capture.DemoLibrary
import dev.motionkey.capture.FramingAdvice
import dev.motionkey.capture.FramingCheck
import dev.motionkey.capture.HandLandmarkAnalyzer
import dev.motionkey.capture.LandmarkRecorder
import dev.motionkey.actions.ActionDispatcher
import dev.motionkey.actions.CreatorAction
import dev.motionkey.actions.CreatorSections
import dev.motionkey.actions.CreatorStudio
import dev.motionkey.gestures.GestureRegistry
import dev.motionkey.gestures.GestureSlot
import dev.motionkey.inference.GestureBindings
import dev.motionkey.inference.ModelMetadata
import dev.motionkey.inference.ModelStore
import dev.motionkey.inference.RecognitionEngine
import dev.motionkey.inference.RecognitionPhase
import dev.motionkey.media.CameraMediaController
import dev.motionkey.media.MediaItem
import dev.motionkey.media.MediaLibrary
import dev.motionkey.media.MediaSharing
import dev.motionkey.training.BuildPipeline
import dev.motionkey.training.ControlReadiness
import dev.motionkey.training.DatasetFingerprint
import dev.motionkey.training.DatasetReadiness
import dev.motionkey.training.GestureModelStatus
import dev.motionkey.training.ModelFreshness
import dev.motionkey.training.ModelStatusReport
import dev.motionkey.training.ResetPlan
import dev.motionkey.training.TrainedGesture
import dev.motionkey.training.TrainingRequirements
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executors

/**
 * MotionKey: teach the phone gestures you invent, then use them from across the
 * room.
 *
 * **Three sections, six full-screen pages, one job each** ([NavSection],
 * [Screen]). Teach is where gestures are created and the model is built; Control
 * is where recognition is deliberately started and used; Media is everything the
 * gestures captured. The app used to be two modes sharing one layout — a
 * permanently large camera preview with a short scrolling control panel
 * underneath it — which meant every setup decision was read four lines at a time
 * through a letterbox, and the preview took half the screen even while the user
 * was typing a gesture name.
 *
 * **Recognition is asked for, never assumed.** [Screen.CONTROL] is a landing page
 * with the camera off; only [Screen.USE] recognizes, and only the *Start gesture
 * control* button goes there. Even then nothing fires until `GestureArming` has
 * watched the user do nothing — see [engineArm], which is called on entry and
 * after every interruption. Before that, opening the recognition screen while
 * holding a gesture performed an action nobody asked for, because the camera is
 * bound for the life of the Activity and the sliding window began filling the
 * instant the pipeline existed.
 *
 * **One camera call site, always mounted.** The `PreviewView` belongs to this
 * Activity and is placed by exactly one composable, at the back of a `Box`.
 * Screens that have nothing to do with the camera draw over it; screens that do
 * float their controls on top of it. Two call sites — even alternating ones —
 * re-parent the view and crash with "The specified child already has a parent",
 * and a composable-owned binding restarts the camera on every navigation.
 *
 * Two performance rules hold in here, both learned by watching the frame rate:
 * anything derived from the filesystem is computed behind a `remember` keyed on a
 * revision counter, and anything that changes at camera frame rate is read inside
 * the smallest composable that needs it. Landmark frames arrive 15-20 times a
 * second; a `listFiles()` in the recomposition path is 15-20 disk walks a second.
 */
class MainActivity : ComponentActivity() {

    private lateinit var recorder: LandmarkRecorder
    private lateinit var store: ModelStore
    private lateinit var engine: RecognitionEngine
    private lateinit var registry: GestureRegistry
    private lateinit var builder: BuildPipeline
    private lateinit var library: DemoLibrary
    private lateinit var mediaLibrary: MediaLibrary
    private lateinit var mediaController: CameraMediaController
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    private var analyzer: HandLandmarkAnalyzer? = null
    private var camera: CameraSession? = null
    private var analyzerError: String? = null
    private val hand = mutableStateOf<HandSnapshot?>(null)
    private val captureError = mutableStateOf<String?>(null)
    private val trail = WristTrail()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Phone on a tripod, creator across the room: the screen must stay awake.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        recorder = LandmarkRecorder()
        store = ModelStore(this)
        registry = GestureRegistry(File(filesDir, "gestures.json"))
        builder = BuildPipeline(store)
        library = DemoLibrary(File(filesDir, "demos"))
        mediaLibrary = MediaLibrary(File(filesDir, "media"))

        // The capture seam. It reaches the analyzer's latest frame for photos and
        // the session's video use case for recordings, and both are created
        // below — hence the lambdas: this is built once, and resolves what it
        // needs at the moment an action fires.
        mediaController = CameraMediaController(
            context = this,
            library = mediaLibrary,
            frames = { analyzer?.latestFrame },
            videoCapture = { camera?.videoCapture },
            scope = lifecycleScope,
            onPhotoSaved = { engine.studio.onPhotoSaved(it) },
            onVideoSaved = { engine.studio.onVideoSaved(it) },
        )
        engine = RecognitionEngine(
            context = this,
            studio = CreatorStudio(media = mediaController),
            // The live mapping, read fresh on every trigger straight from the
            // registry — never from the model's labels.json, and never captured
            // once at start. Editing a gesture's action applies to the very next
            // gesture, with no rebuild.
            bindings = { GestureBindings.of(registry.slots()) },
        )
        try {
            val created = HandLandmarkAnalyzer(
                context = this,
                // A failure downstream of the landmarker is a pipeline bug, not a
                // bad frame. It reaches the screen instead of vanishing into a log.
                onConsumerError = { e ->
                    captureError.value = e.message ?: e::class.java.simpleName
                },
            ) { frame, aspect, timestampMs, latencyMs, luma ->
                // Analysis thread. The recorder ignores frames unless a clip is
                // being captured, and the engine ignores them unless recognizing.
                recorder.onFrame(frame, aspect, timestampMs)
                engine.onLandmarkFrame(frame, aspect, timestampMs, latencyMs)
                trail.push(frame)
                hand.value = HandSnapshot(
                    frame = frame.copyOf(),
                    aspect = aspect,
                    detectMillis = latencyMs,
                    trail = trail.toFloatArray(),
                    luma = luma,
                )
            }
            analyzer = created
            camera = CameraSession(this, created, analysisExecutor)
        } catch (e: Exception) {
            analyzerError = e.message ?: "Hand Landmarker unavailable"
        }
        setContent { MotionKeyTheme { MotionKeyApp() } }
    }

    override fun onDestroy() {
        engine.close()
        // A recording left rolling would keep a file open past the camera going
        // away, and the mp4 would never finalize.
        mediaController.abandon()
        camera?.unbind()
        analyzer?.close()
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    @Composable
    private fun MotionKeyApp() {
        var screen by remember { mutableStateOf(Screen.HOME) }
        var slots by remember { mutableStateOf(registry.slots()) }
        var editing by remember { mutableStateOf<GestureEditing?>(null) }
        var nameError by remember { mutableStateOf<String?>(null) }
        // Default matches `adb reverse tcp:8000 tcp:8000` (scripts/connect_pixel.sh),
        // so a USB-tethered Pixel needs no IP address. Same Wi-Fi instead? Use
        // http://<laptop-ip>:8000. Emulator? http://10.0.2.2:8000.
        var serverUrl by remember { mutableStateOf(DEFAULT_SERVER_URL) }
        var notice by remember {
            mutableStateOf(
                analyzerError?.let { "Hand Landmarker failed: $it" }
                    // A registry that would not load used to be invisible: the
                    // gestures were simply gone, with nothing to explain it.
                    ?: registry.loadError?.let {
                        "Your saved gestures could not be read ($it). " +
                            "Create them again — this is a bug, please report it."
                    }
            )
        }
        var busy by remember { mutableStateOf(false) }
        var demoRevision by remember { mutableStateOf(0) }
        var showDiagnostics by remember { mutableStateOf(false) }
        var hudAnchor by remember { mutableStateOf(HudAnchor.BOTTOM) }
        var mediaRevision by remember { mutableStateOf(0) }
        var viewingMedia by remember { mutableStateOf<MediaItem?>(null) }
        // Where Media was opened from, so closing it returns there rather than
        // ending a gesture control session to answer a glance at a thumbnail.
        var mediaReturn by remember { mutableStateOf(Screen.GESTURES) }
        // The two surfaces that are layers rather than pages: help, which is a
        // glance and a dismissal, and Advanced, which is where everything that
        // is not the workflow went. Neither is a Screen — a nav tab must not be
        // able to land on either, and Back must close them before it leaves the
        // page underneath.
        var helpTopic by remember { mutableStateOf<HelpTopic?>(null) }
        var showAdvanced by remember { mutableStateOf(false) }
        var pendingReset by remember { mutableStateOf<PendingReset?>(null) }
        var cameraError by remember { mutableStateOf<String?>(null) }
        var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }

        val scope = rememberCoroutineScope()
        val recognition by engine.state.collectAsState()
        val studio by engine.studio.state.collectAsState()
        val build by builder.state.collectAsState()
        val driver = remember {
            CaptureDriver(
                recorder = recorder,
                library = library,
                scope = scope,
                onDatasetChanged = { demoRevision++ },
            )
        }
        val session by driver.session.collectAsState()

        // Everything below reads the filesystem, so it is computed once per change
        // rather than once per recomposition.
        val clips = remember(slots, demoRevision) {
            (listOf(GestureRegistry.BACKGROUND_NAME) + slots.map { it.name })
                .associateWith { library.clips(it) }
        }
        val readiness = remember(slots, demoRevision) {
            DatasetReadiness.of(slots) { clips[it]?.size ?: 0 }
        }
        // The model is only "yours" while it matches this exact dataset.
        //
        // Keyed on `recognition.running` as well: starting Use mode with nothing
        // installed falls back to the bundled sample model, so freshness has to be
        // recomputed *after* that — otherwise the phone recognizes with someone
        // else's synthetic model and says nothing about it.
        val currentFingerprint = remember(slots, demoRevision) {
            DatasetFingerprint.of(slots) { clips[it]?.map { file -> file.name }.orEmpty() }
        }
        val installedFingerprint =
            remember(build.installedSummary, demoRevision, recognition.running) {
                DatasetFingerprint.Record.decode(store.installedFingerprint())
            }
        val freshness = remember(currentFingerprint, installedFingerprint, recognition.running) {
            ModelFreshness.of(
                modelInstalled = store.isModelAvailable(),
                recorded = installedFingerprint,
                current = currentFingerprint,
            )
        }
        val model = remember(freshness, readiness, build) {
            ModelStatusReport.of(freshness, readiness, build)
        }
        val installedMetadata = remember(build.installedSummary, screen) { store.installedMetadata() }
        val trainedGestures = remember(installedMetadata) {
            installedMetadata?.classes?.map { TrainedGesture(it.name) }
        }
        val gestureStatus: (GestureSlot) -> GestureModelStatus = { slot ->
            GestureModelStatus.of(
                name = slot.name,
                trained = trainedGestures,
                recordedDigest = installedFingerprint?.forClass(slot.name),
                currentDigest = currentFingerprint.forClass(slot.name).orEmpty(),
            )
        }

        // Which parts of the creator surface Use mode should draw: the actions
        // bound to gestures the installed model can actually recognize. An action
        // on a gesture that is not in the model cannot fire, so promising its
        // section would be promising something recognition cannot deliver.
        val sections = remember(slots, trainedGestures) {
            val recognizable = trainedGestures?.map { it.name }?.toSet()
            CreatorSections.of(
                slots.filter { recognizable == null || it.name in recognizable }
                    .map { it.action }
            )
        }
        LaunchedEffect(sections) { engine.studio.retain(sections) }

        // Everything captured, re-read when it changes rather than per frame. The
        // studio is deliberately *not* seeded from this: its counts are one
        // session's worth, and a photo count inherited from an hour ago is
        // indistinguishable on screen from one produced a second ago.
        val mediaItems = remember(mediaRevision, screen) { mediaLibrary.items() }
        val installedKib = remember(build.installedSummary, screen) {
            store.installedModelBytes() / 1024
        }

        // Can gesture control be started at all? Answered here, before the camera
        // is involved, so the user is never sent into a recognition screen with
        // no model, a stale one, or nothing bound to a usable action.
        val controlReadiness = remember(model, slots, installedMetadata) {
            ControlReadiness.of(
                model = model,
                slots = slots,
                metadataReadable = installedMetadata != null,
            )
        }

        var cameraGranted by remember {
            mutableStateOf(
                ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
            )
        }
        val permissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            cameraGranted = granted
            if (!granted) notice = "Camera permission is required to see your gestures."
        }
        LaunchedEffect(Unit) {
            if (!cameraGranted) permissionLauncher.launch(Manifest.permission.CAMERA)
        }

        // Bound once, for as long as the screen is up — not once per destination.
        LaunchedEffect(cameraGranted, analyzer) {
            if (cameraGranted) cameraError = camera?.bind(this@MainActivity)
        }

        // Recognition follows the screen — and only one screen recognizes, and the
        // only way onto it is the Start button on the landing page.
        //
        // Every entry runs the full sequence: the studio is cleared so no count
        // from a previous session is on screen, the model is loaded, and the
        // pipeline comes up *disarmed*. Nothing can fire until GestureArming has
        // seen consecutive neutral windows.
        //
        // Leaving stops the engine outright, which is what makes every re-entry —
        // from Media, from Teach, from anywhere — a fresh arming sequence rather
        // than a resumption of a session that may have a half-collected gesture in
        // its window.
        LaunchedEffect(screen) {
            if (screen.recognizing) {
                captureError.value = null
                // Belt and braces. The Start button already resets before it
                // navigates — an effect cannot, because it runs a frame late —
                // but this covers any other way the screen is re-entered, and
                // reset() is idempotent.
                engine.studio.reset()
                engine.start()?.let { notice = it }
                engine.arm()
                while (true) {
                    nowMs = System.currentTimeMillis()
                    delay(TIMER_TICK_MS)
                }
            } else {
                engine.stop()
            }
        }

        // Interruptions that do not change the screen.
        //
        // The app going to the background and coming back leaves the camera bound
        // and the pipeline holding whatever it last saw, and the user's hand is
        // very often in front of the lens at exactly that moment — they have just
        // picked the phone up, or dismissed a permission dialog, or taken a call.
        // Re-arming on every resume costs a disarmed second and removes the whole
        // class of "it fired when I came back" surprises. Pausing disarms too, so
        // a frame that arrives during teardown cannot dispatch.
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_RESUME -> engine.arm()
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        // Coming back from the permission dialog is the same situation as coming
        // back from the background, and it is not always accompanied by a
        // lifecycle event on every OEM build.
        LaunchedEffect(cameraGranted) { engine.arm() }

        val cameraReady = cameraGranted && analyzer != null && cameraError == null

        // Keep the HUD off the hand. Read here rather than inside the HUD so the
        // anchor is one piece of state both bands agree on.
        LaunchedEffect(screen) {
            while (screen.recognizing) {
                val snapshot = hand.value
                val wristY = snapshot
                    ?.takeIf { it.present }
                    ?.frame
                    ?.get(dev.motionkey.inference.LandmarkFormat.channel(
                        dev.motionkey.inference.LandmarkFormat.WRIST, 1
                    ))
                hudAnchor = HudPlacement.anchor(hudAnchor, wristY)
                delay(HUD_ANCHOR_TICK_MS)
            }
        }

        // A capture landing on disk is what the Recent media grid is a view of.
        // Keyed on the counts rather than polled, so nothing runs per frame.
        LaunchedEffect(studio.photoCount, studio.videoCount) { mediaRevision++ }

        // A notice describes something that just happened, so it stops being
        // news. Leaving it up until dismissed means the newest thing on screen
        // is often minutes old — which is the same staleness the creator surface
        // was fixed for.
        LaunchedEffect(notice) {
            if (notice != null) {
                delay(NOTICE_MS)
                notice = null
            }
        }

        /** Framing advice, read at frame rate — so only its caller recomposes. */
        val advice: () -> FramingAdvice = {
            val snapshot = hand.value
            if (snapshot == null) {
                FramingAdvice.NO_HAND
            } else {
                FramingCheck.evaluate(
                    frame = snapshot.frame,
                    aspect = snapshot.aspect,
                    luma = snapshot.luma,
                    allowNoHand = session?.everyday == true,
                )
            }
        }

        val diagnostics: () -> Diagnostics = {
            val snapshot = hand.value
            Diagnostics(
                delegate = analyzer?.delegateName,
                detectMillis = snapshot?.detectMillis ?: 0.0,
                luma = snapshot?.luma ?: -1f,
                handSpan = snapshot?.handSpan ?: 0f,
                modelKib = installedKib,
                // The *live* mapping, resolved exactly as a trigger would resolve
                // it. Printing what labels.json was trained with would show the
                // one thing diagnostics must not: a mapping that is not the one
                // that will fire.
                modelClasses = installedMetadata?.classes
                    ?.joinToString { c ->
                        GestureBindings.of(slots).resolve(c)
                            .let { "${it.displayName}→${it.actionId ?: "—"}" }
                    }
                    ?: "none installed",
                freshness = freshness,
                sequenceFrames = installedMetadata?.sequenceFrames ?: 0,
                fps = installedMetadata?.fps ?: 0,
                modelFormat = if (installedMetadata != null) ModelMetadata.FORMAT else "—",
                buildSession = build.session,
                buildOutcome = build.failure?.let { (stage, reason) -> "${stage.title}: $reason" }
                    ?: build.installedSummary
                    ?: "no build this session",
            )
        }

        fun openSession(
            className: String,
            displayName: String,
            everyday: Boolean,
            recorded: Int = clips[className]?.size ?: library.count(className),
        ) {
            notice = null
            val minimum = TrainingRequirements.requiredFor(className)
            val recommended = TrainingRequirements.recommendedFor(className)
            driver.start(
                if (everyday) {
                    CaptureSession.forEveryday(
                        className, displayName, minimum, recommended, recorded
                    )
                } else {
                    CaptureSession.forGesture(
                        className, displayName, minimum, recommended, recorded
                    )
                }
            )
            screen = Screen.RECORD
        }

        fun closeSession() {
            driver.close()
            screen = Screen.GESTURES
        }

        fun buildAndInstall() {
            scope.launch {
                busy = true
                driver.close()
                // A model is about to be replaced underneath the interpreter.
                if (engine.isRunning) engine.stop()
                try {
                    builder.run(serverUrl, slots, library::clips)
                } finally {
                    busy = false
                    demoRevision++
                }
            }
        }

        /**
         * Performs a confirmed reset. Local state goes first and unconditionally:
         * the server call is best effort, and an unreachable training machine must
         * never be the reason a user cannot start over on their own phone.
         */
        fun performReset(request: PendingReset) {
            scope.launch {
                busy = true
                try {
                    driver.close()
                    if (engine.isRunning) engine.stop()
                    when (request.scope) {
                        ResetScope.EVERYTHING -> {
                            registry.clear()
                            library.deleteEverything()
                            // Captures are the user's own photos and videos, and
                            // "reset everything" that leaves them behind is not
                            // the promise the confirmation made.
                            mediaController.abandon()
                            mediaLibrary.deleteEverything()
                            engine.studio.reset()
                            mediaRevision++
                            store.clearInstalled()
                            val session = build.session
                            builder.reset()
                            slots = registry.slots()
                            if (session != null) {
                                runCatching { store.deleteSession(serverUrl, session) }
                            }
                            notice = "Everything reset. Create a gesture to start again."
                        }

                        // Re-record replaces only the examples: the gesture keeps
                        // its name and its action, and the session opens straight
                        // away so "re-record" is one decision, not two.
                        ResetScope.RE_RECORD -> {
                            request.className?.let { library.deleteAll(it) }
                            request.slot?.let {
                                openSession(it.name, it.displayName, everyday = false, recorded = 0)
                            }
                        }

                        ResetScope.DELETE_GESTURE -> {
                            request.slot?.let { slot ->
                                registry.remove(slot.name)
                                library.deleteAll(slot.name)
                                slots = registry.slots()
                            }
                            notice = "Deleted “${request.displayName}”. Rebuild the model to " +
                                "stop recognition firing it."
                        }

                        ResetScope.MODEL -> {
                            store.clearInstalled()
                            builder.reset()
                            notice = "Model removed. Build again when you are ready."
                        }
                    }
                } finally {
                    demoRevision++
                    busy = false
                    // A re-record has already opened its recording session.
                    if (request.scope != ResetScope.RE_RECORD) screen = Screen.GESTURES
                }
            }
        }

        /**
         * Runs an action exactly as a recognized gesture would, minus the gesture.
         *
         * Through the real dispatcher rather than straight to the studio, so the
         * preview includes the haptic and the tone: "what will this feel like when
         * it fires" is most of what the user is asking, and a silent preview of a
         * buzzing action answers the wrong question. No model is involved, so this
         * works before a single example has been recorded.
         */
        fun testAction(action: CreatorAction) {
            val outcome = ActionDispatcher.dispatch(
                context = this@MainActivity,
                gestureName = "test",
                actionId = action.id,
                studio = engine.studio,
                nowMs = System.currentTimeMillis(),
            )
            nowMs = System.currentTimeMillis()
            notice = "Test: ${outcome.label}"
        }

        BackHandler(
            enabled = screen.back != null || editing != null || showAdvanced || helpTopic != null
        ) {
            when {
                // Layers first, innermost outwards: a Back that closed the page
                // under an open sheet would leave the sheet floating over a
                // screen it says nothing about.
                helpTopic != null -> helpTopic = null
                showAdvanced -> showAdvanced = false
                editing != null -> {
                    editing = null
                    nameError = null
                }

                screen == Screen.RECORD -> closeSession()
                // The viewer is a layer inside Media, so back closes it before
                // leaving the screen.
                screen == Screen.MEDIA && viewingMedia != null -> viewingMedia = null
                // Back to whatever opened it. Returning to gesture control this
                // way re-enters Screen.USE, which stops and restarts the engine,
                // which re-arms: a glance at a photo cannot leave a live pipeline
                // holding the window it had before the glance.
                screen == Screen.MEDIA -> screen = mediaReturn
                else -> screen = screen.back ?: Screen.GESTURES
            }
        }

        // One camera, one call site, at the back of the window — and **always
        // mounted**, whatever screen is up.
        //
        // Two call sites — one per screen — crashed on every switch: the shared
        // PreviewView was added to the new screen's AndroidView before the old one
        // released it ("The specified child already has a parent").
        //
        // Mounting it only on the screens that show it is just as broken, in a way
        // that looks like the camera being dead rather than a crash. CameraX cannot
        // configure a capture session until *every* attached use case supplies a
        // surface, and `PreviewView` supplies one only once it is in the view
        // hierarchy. Starting on the gesture list therefore left Preview surfaceless,
        // and five seconds later:
        //
        //     E/Camera2CameraImpl: Unable to configure camera 1, timeout!
        //     TimeoutException: Cannot complete surfaceList within 5000
        //
        // ImageAnalysis is attached to that same session, so it never delivered a
        // single frame — and attaching the surface later did not bring the session
        // back. Every recording came out empty ("Retry: no frames captured") with a
        // camera that was open the whole time.
        //
        // So the preview is mounted here once, always, at a size that never changes,
        // and screens that have nothing to do with it simply draw over it.
        Box(Modifier.fillMaxSize()) {
            val previewView = camera?.previewView
            if (previewView != null && cameraReady) {
                val snapshot = hand.value
                CameraPane(
                    previewView = previewView,
                    hand = snapshot,
                    modifier = Modifier.fillMaxSize(),
                    highlight = recognition.phase == RecognitionPhase.RECOGNIZED ||
                        recognition.phase == RecognitionPhase.FIRED,
                    partial = snapshot?.present == true && !snapshot.fullyVisible,
                )
            } else if (screen.cameraVisible) {
                // Only worth saying on a screen that was going to show the camera.
                CameraUnavailable(
                    cameraError
                        ?: analyzerError
                        ?: "Waiting for camera permission — MotionKey needs the front camera.",
                    Modifier.fillMaxSize(),
                )
            }

            // The persistent bar sits under every page that has one, so the
            // screen's own content is inset by its height and nothing is drawn
            // behind it. Media being on this bar is the point: what a capture
            // action produced used to be reachable only from an overflow menu and
            // from a thumbnail that appeared *after* a capture, so a user who
            // wanted yesterday's photos had to perform a gesture to make the door
            // appear.
            val navPadding = if (screen.showsNavBar) NAV_BAR_HEIGHT else 0.dp

            Box(Modifier.fillMaxSize().padding(bottom = navPadding)) {
            when (screen) {
                Screen.GESTURES -> GestureListScreen(
                    slots = slots,
                    readiness = readiness,
                    model = model,
                    busy = busy,
                    actions = GestureListActions(
                        openEditor = {
                            nameError = null
                            editing = GestureEditing(it)
                        },
                        deleteGesture = { slot ->
                            pendingReset = PendingReset(
                                scope = ResetScope.DELETE_GESTURE,
                                plan = ResetPlan.gesture(
                                    displayName = slot.displayName,
                                    action = slot.actionLabel,
                                    examples = clips[slot.name]?.size ?: 0,
                                ),
                                slot = slot,
                            )
                        },
                        // Re-recording keeps the gesture and its action and
                        // replaces only the examples. With none recorded yet
                        // there is nothing to replace, so it just opens.
                        reRecord = { slot ->
                            val recorded = clips[slot.name]?.size ?: 0
                            if (recorded == 0) {
                                openSession(slot.name, slot.displayName, everyday = false)
                            } else {
                                pendingReset = PendingReset(
                                    scope = ResetScope.RE_RECORD,
                                    plan = ResetPlan.reRecord(
                                        displayName = slot.displayName,
                                        action = slot.actionLabel,
                                        examples = recorded,
                                    ),
                                    slot = slot,
                                )
                            }
                        },
                        // Titled with the card the user just tapped, not with the
                        // class name. Tapping "Prevent accidental triggers" and
                        // landing on a screen headed "Everyday movements" reads
                        // as having opened the wrong thing —
                        // BACKGROUND_DISPLAY_NAME is the *class* name and belongs
                        // where a class name is wanted (the readiness list, the
                        // class table), not on the guided session.
                        recordEveryday = {
                            openSession(
                                GestureRegistry.BACKGROUND_NAME,
                                CaptureSession.EVERYDAY_TITLE,
                                everyday = true,
                            )
                        },
                        openBuild = { screen = Screen.BUILD },
                        // The landing page, never straight into recognition.
                        openControl = { screen = Screen.CONTROL },
                        resetEverything = {
                            pendingReset = PendingReset(
                                scope = ResetScope.EVERYTHING,
                                plan = ResetPlan.everything(
                                    gestures = slots.size,
                                    examples = clips.values.sumOf { it.size },
                                    captures = mediaItems.size,
                                    modelInstalled = store.isModelAvailable(),
                                    hasFingerprint = store.hasFingerprint(),
                                    serverSession = build.session,
                                ),
                            )
                        },
                        openAdvanced = { showAdvanced = true },
                        openHelp = { helpTopic = it },
                    ),
                )

                Screen.RECORD -> session?.let {
                    RecordScreen(
                        session = it,
                        advice = advice,
                        actions = RecordActions(
                            again = driver::again,
                            replaceLast = driver::deleteLastAndRetry,
                            deleteLast = driver::deleteLast,
                            restart = driver::restart,
                            pause = driver::pause,
                            resume = driver::resume,
                            finish = driver::finish,
                            cancel = ::closeSession,
                            help = { helpTopic = HelpTopic.RECORD },
                        ),
                    )
                } ?: run { screen = Screen.GESTURES }

                Screen.BUILD -> BuildScreen(
                    readiness = readiness,
                    build = build,
                    model = model,
                    actions = BuildActions(
                        build = ::buildAndInstall,
                        useGestures = { screen = Screen.CONTROL },
                        back = { screen = Screen.GESTURES },
                        openAdvanced = { showAdvanced = true },
                        openHelp = { helpTopic = HelpTopic.BUILD },
                    ),
                )

                Screen.CONTROL -> ControlScreen(
                    slots = slots,
                    readiness = controlReadiness,
                    latestMedia = mediaItems.firstOrNull(),
                    mediaCount = mediaItems.size,
                    nowMs = nowMs,
                    studio = studio,
                    actions = ControlActions(
                        // The only route into recognition. Loading the model and
                        // coming up disarmed happen in the LaunchedEffect keyed
                        // on the screen; the studio is cleared *here*, before the
                        // navigation, because an effect runs after the frame that
                        // triggered it. Resetting there left the recognition
                        // screen composing once against the previous session —
                        // an old photo count, an old take duration, an old result
                        // — and that one frame was not cosmetic: it started a
                        // shutter flash for a photo taken minutes ago, which the
                        // reset then cancelled mid-delay and left over the camera.
                        // See [ShutterFlash].
                        start = {
                            engine.studio.reset()
                            screen = Screen.USE
                        },
                        openMedia = {
                            mediaReturn = Screen.CONTROL
                            mediaRevision++
                            screen = Screen.MEDIA
                        },
                        openGestures = { screen = Screen.GESTURES },
                        openBuild = { screen = Screen.BUILD },
                        resetScript = {
                            engine.studio.resetScript()
                            notice = "Teleprompter back to the first line."
                        },
                        openHelp = { helpTopic = HelpTopic.CONTROL },
                    ),
                )

                Screen.USE -> UseScreen(
                    state = recognition,
                    studio = studio,
                    nowMs = nowMs,
                    hudAnchor = hudAnchor,
                    diagnostics = diagnostics,
                    diagnosticsExpanded = showDiagnostics,
                    captureError = captureError.value,
                    actions = UseActions(
                        exit = { screen = Screen.CONTROL },
                        stopRecognizing = { engine.stop() },
                        toggleDiagnostics = { showDiagnostics = !showDiagnostics },
                        // Back to gesture control afterwards: checking a capture
                        // mid-session is a glance, not the end of the session.
                        // Re-entering re-arms, so the glance cannot leave a
                        // half-collected gesture in the window.
                        openMedia = {
                            mediaReturn = Screen.USE
                            mediaRevision++
                            screen = Screen.MEDIA
                        },
                        openHelp = { helpTopic = HelpTopic.USE },
                    ),
                )

                Screen.MEDIA -> MediaScreen(
                    items = mediaItems,
                    viewing = viewingMedia,
                    nowMs = nowMs,
                    actions = MediaActions(
                        back = {
                            viewingMedia = null
                            screen = mediaReturn
                        },
                        open = { viewingMedia = it },
                        close = { viewingMedia = null },
                        delete = { item ->
                            mediaLibrary.delete(item)
                            viewingMedia = null
                            mediaRevision++
                            notice = "Deleted ${if (item.isVideo) "video" else "photo"}."
                        },
                        share = { item ->
                            if (!MediaSharing.share(this@MainActivity, item)) {
                                notice = "Nothing on this phone can share that file."
                            }
                        },
                        openExternally = { item ->
                            if (!MediaSharing.open(this@MainActivity, item)) {
                                notice = "Nothing on this phone can open that file."
                            }
                        },
                        // The empty state's way out: an empty library seen before
                        // the first capture needs to point somewhere, or it reads
                        // as a broken screen rather than a new one.
                        openControl = {
                            viewingMedia = null
                            screen = Screen.CONTROL
                        },
                        openHelp = { helpTopic = it },
                    ),
                )
            }
            }

            if (screen.showsNavBar) {
                MotionKeyNavBar(
                    current = screen.section,
                    onSelect = { section ->
                        // Always to the head of the section. A tab that could land
                        // on Screen.USE would start recognition from a tap on a
                        // navigation control, which is the behaviour this redesign
                        // exists to remove.
                        val target = Screen.headOf(section)
                        if (target == Screen.MEDIA) {
                            mediaReturn = Screen.GESTURES
                            mediaRevision++
                            viewingMedia = null
                        }
                        screen = target
                    },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }

            // Notices float over whichever screen is up rather than living at the
            // bottom of one of them, so a message about a gesture the user just
            // saved is still readable from the screen they moved on to.
            notice?.takeIf {
                screen == Screen.GESTURES || screen == Screen.MEDIA || screen == Screen.CONTROL
            }?.let {
                // No action slot. Material3's one-row Snackbar lays the action
                // out over the start of the message rather than beside it at
                // this width, so "Dismiss" was painted on top of the text it was
                // meant to dismiss — and, before that, it had no onClick at all.
                // A notice that clears itself and can be tapped away needs
                // neither.
                Snackbar(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(12.dp)
                        .clickable { notice = null },
                ) { Text(it) }
            }

            // Two full-screen layers, drawn over everything including the nav
            // bar. They are layers rather than [Screen]s on purpose: a nav tab
            // must not be able to land on either, and the camera preview
            // underneath must stay mounted (an unmounted PreviewView times the
            // capture session out and ImageAnalysis then delivers nothing for
            // the rest of the run).
            editing?.let { open ->
                GestureSetupScreen(
                    editing = open.slot,
                    error = nameError,
                    onCancel = {
                        editing = null
                        nameError = null
                    },
                    // Creating a gesture changes the class list, so it
                    // legitimately needs a build. **Editing one does not.** The
                    // name, the action and the feedback preferences are local
                    // metadata: they are written here, resolved live by
                    // GestureBindings, and in force on the very next recognized
                    // gesture. Nothing about the classifier moves, no recordings
                    // move, and `demoRevision` is deliberately not bumped.
                    onSave = { edit ->
                        val current = open.slot
                        val result = if (current == null) {
                            registry.add(
                                displayName = edit.displayName,
                                action = edit.action,
                                haptics = edit.haptics,
                                sound = edit.sound,
                                photoCountdown = edit.photoCountdown,
                            )
                        } else {
                            registry.update(
                                current = current.name,
                                displayName = edit.displayName,
                                action = edit.action,
                                haptics = edit.haptics,
                                sound = edit.sound,
                                photoCountdown = edit.photoCountdown,
                            )
                        }
                        result.fold(
                            onSuccess = { saved ->
                                slots = registry.slots()
                                // A new class means a new dataset to train.
                                if (current == null) demoRevision++
                                editing = null
                                nameError = null
                                notice = saved.changeNote(current)
                            },
                            onFailure = { failure ->
                                nameError = GestureRegistry.errorOf(failure)
                                    ?.message(GestureRegistry.MAX_SLOTS)
                                    ?: failure.message
                            },
                        )
                    },
                    onTest = ::testAction,
                    onHelp = { helpTopic = HelpTopic.GESTURE_SETUP },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            if (showAdvanced) {
                AdvancedScreen(
                    info = AdvancedInfo(
                        modelInstalled = store.isModelAvailable(),
                        modelKib = installedKib,
                        modelFormat = if (installedMetadata != null) ModelMetadata.FORMAT else "—",
                        freshness = freshness.name.lowercase(),
                        // Per-gesture model standing lives here rather than on the
                        // cards: with three cards on screen it was three variations
                        // on a status the model card already states once, and
                        // re-recording one gesture made the other two look stale.
                        classes = slots.map { slot ->
                            "${slot.displayName} — ${gestureStatus(slot).label.lowercase()}"
                        },
                        device = "${Build.MANUFACTURER} ${Build.MODEL}",
                        androidVersion = Build.VERSION.RELEASE ?: "unknown",
                        delegate = analyzer?.delegateName,
                        serverSession = build.session,
                    ),
                    serverUrl = serverUrl,
                    onServerUrl = { serverUrl = it },
                    onRemoveModel = {
                        showAdvanced = false
                        pendingReset = PendingReset(
                            scope = ResetScope.MODEL,
                            plan = ResetPlan.model(
                                store.isModelAvailable(),
                                store.hasFingerprint(),
                            ),
                        )
                    },
                    onClose = { showAdvanced = false },
                    onHelp = { helpTopic = HelpTopic.ADVANCED },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // Help is the same shape everywhere: a title, a handful of one-line
        // points, and a dismissal. Nothing in it is actionable, so no workflow
        // can end up routing through it.
        helpTopic?.let { topic ->
            HelpSheet(topic = topic, onDismiss = { helpTopic = null })
        }

        pendingReset?.let { request ->
            ResetDialog(
                plan = request.plan,
                onConfirm = {
                    pendingReset = null
                    performReset(request)
                },
                onDismiss = { pendingReset = null },
            )
        }
    }

    /** Which kind of reset the confirmation is for. */
    private enum class ResetScope { EVERYTHING, RE_RECORD, DELETE_GESTURE, MODEL }

    /** A reset waiting on its confirmation dialog. */
    private data class PendingReset(
        val scope: ResetScope,
        val plan: ResetPlan,
        val slot: GestureSlot? = null,
    ) {
        val className: String? get() = slot?.name
        val displayName: String get() = slot?.displayName.orEmpty()
    }

    private companion object {
        const val DEFAULT_SERVER_URL = "http://127.0.0.1:8000"

        /** How often the HUD re-checks whether it is sitting on the user's hand. */
        const val HUD_ANCHOR_TICK_MS = 200L

        /** How often the take timer redraws. Fast enough to look live, slow enough to be free. */
        const val TIMER_TICK_MS = 250L

        /** How long a notice stays up. Long enough to read a sentence from arm's length. */
        const val NOTICE_MS = 5_000L

        /** Material's NavigationBar height, so pages inset rather than draw under it. */
        val NAV_BAR_HEIGHT = 80.dp
    }
}
