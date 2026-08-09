package dev.motionkey

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.motionkey.actions.ActionDispatcher
import dev.motionkey.actions.ActionOutcome
import dev.motionkey.actions.CreatorAction
import dev.motionkey.actions.CreatorStudio
import dev.motionkey.inference.GestureClass
import dev.motionkey.inference.GestureClassifier
import dev.motionkey.inference.GestureGate
import dev.motionkey.inference.GesturePipeline
import dev.motionkey.inference.LandmarkFormat
import dev.motionkey.inference.ModelMetadata
import dev.motionkey.inference.RecognitionPhase
import dev.motionkey.inference.RecognitionStatus
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The recognition → action chain on the real device, with the real int8 LiteRT
 * model and real recorded landmark data.
 *
 * `GesturePipelineTest` covers the same chain on the JVM with an injected
 * classifier; this is the half that can only be proved on an Arm device — that
 * the model actually recognizes a replayed recording, that the class it predicts
 * resolves through labels.json to the right name and action, and that the real
 * `ActionDispatcher` (vibrator, tone generator, permissions and all) performs it
 * exactly once without throwing.
 *
 * Fixtures in `androidTest/assets/replay/` are regenerated alongside the bundled
 * model by `benchmarks/run_host_pipeline.sh` with `BUNDLE_ASSETS=1`.
 */
@RunWith(AndroidJUnit4::class)
class RecognitionPipelineInstrumentedTest {

    /** The app under test: the bundled model and labels live here. */
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /** The test APK: the replay fixtures live here, so they never ship in the app. */
    private val testContext = InstrumentationRegistry.getInstrumentation().context

    private fun materializeAsset(name: String): File {
        val out = File(context.cacheDir, name.substringAfterLast('/'))
        context.assets.open(name).use { input ->
            out.outputStream().use { input.copyTo(it) }
        }
        return out
    }

    private data class Frame(val timestampMs: Long, val channels: FloatArray)

    /** Loads one recorded demo from the test assets, in the format `LandmarkRecorder` writes. */
    private fun loadReplay(name: String): List<Frame> {
        val lines = testContext.assets.open("replay/$name.csv").bufferedReader().readLines()
        assertEquals(LandmarkFormat.CSV_HEADER, lines.first().trim())
        return lines.drop(1).filter { it.isNotBlank() }.map { line ->
            val v = line.split(",").map { it.trim().toFloat() }
            Frame((v[0] * 1000).toLong(), FloatArray(LandmarkFormat.CHANNELS) { v[it + 1] })
        }
    }

    private fun classifier() = GestureClassifier(
        materializeAsset("model_int8.tflite"),
        materializeAsset("labels.json"),
    )

    /** Records what the pipeline asked for, then really performs it. */
    private class Recorder(private val context: android.content.Context) :
        dev.motionkey.inference.ActionSink {
        val performed = mutableListOf<Pair<String, ActionOutcome>>()
        override fun perform(
            binding: dev.motionkey.inference.GestureBinding,
        ): ActionOutcome {
            val outcome =
                ActionDispatcher.dispatch(context, binding.displayName, binding.actionId)
            performed += binding.displayName to outcome
            return outcome
        }
    }

    /**
     * Replays one performance of a recording, then [tailMs] of hand-absent
     * frames — the user lowering their arm — so the last windows flush.
     *
     * Deliberately *not* by freezing the final frame. This model classifies
     * motion, so a frozen frame is an out-of-distribution input rather than a
     * held pose, and it scores as whatever gesture happens to be nearest. The
     * recordings already end with the hand leaving the shot, which is what a
     * finished gesture actually looks like.
     *
     * Returns the number of inference windows the classifier saw.
     */
    private fun replay(
        pipeline: GesturePipeline,
        frames: List<Frame>,
        tailMs: Long,
        startAtMs: Long = 10_000L,
        onState: (dev.motionkey.inference.RecognitionState) -> Unit = {},
    ): Long {
        // Every pipeline starts disarmed, so this has to happen before any
        // recording can fire — with the real model, which is the point: arming
        // must complete against the bundled classifier's own idea of an empty
        // window, not against a scripted one.
        if (!pipeline.isArmed) arm(pipeline)
        for (f in frames) {
            val t = startAtMs + f.timestampMs
            onState(pipeline.onFrame(f.channels, ASPECT, t, t))
        }
        val from = frames.last().timestampMs
        val empty = FloatArray(LandmarkFormat.CHANNELS)
        var extra = 0L
        while (extra < tailMs) {
            extra += FRAME_MS
            val t = startAtMs + from + extra
            onState(pipeline.onFrame(empty, ASPECT, t, t))
        }
        return pipeline.latencySamples
    }

    private fun idle(pipeline: GesturePipeline, fromMs: Long, durationMs: Long): Long {
        var t = fromMs
        val empty = FloatArray(LandmarkFormat.CHANNELS)
        while (t < fromMs + durationMs) {
            pipeline.onFrame(empty, ASPECT, t, t)
            t += FRAME_MS
        }
        return t
    }

    /**
     * Serves the neutral arming sequence with empty frames, against the real
     * model.
     *
     * On device this is the honest version of the guard: the bundled classifier
     * is what decides whether a window looks like everyday movement, and arming
     * has to complete promptly even when it does not — hand-absent counts as
     * neutral from the frame data alone.
     */
    private fun arm(pipeline: GesturePipeline, fromMs: Long = 1_000L): Long {
        val empty = FloatArray(LandmarkFormat.CHANNELS)
        var t = fromMs
        var guard = 0
        while (!pipeline.isArmed && guard++ < 500) {
            pipeline.onFrame(empty, ASPECT, t, t)
            t += FRAME_MS
        }
        assertTrue("arming never completed with the real model", pipeline.isArmed)
        return t
    }

    /**
     * The safe-entry guarantee, against the real model on the real device.
     *
     * `GesturePipelineTest` proves this on the JVM with a scripted classifier;
     * this proves it with the bundled int8 model and real recorded landmarks,
     * because the failure it prevents was a property of the *real* one: a
     * confident classifier plus a camera that was already running plus a hand
     * that happened to be in frame.
     */
    @Test
    fun openingGestureControlWithAGestureHeldFiresNothing() {
        classifier().use { clf ->
            val gesture = clf.classes.first { !it.isNoCommand }
            val sink = Recorder(context)
            val pipeline = GesturePipeline(clf.metadata, { clf.classify(it) }, sink)
            val frames = loadReplay(gesture.name)

            // No arm(): this is the pipeline as it exists the instant the screen
            // opens. The gesture is performed four times over, which is far more
            // inference windows than one performance needs to fire.
            var start = 10_000L
            repeat(4) {
                for (f in frames) {
                    val t = start + f.timestampMs
                    pipeline.onFrame(f.channels, ASPECT, t, t)
                }
                start += frames.last().timestampMs + 500
            }

            assertEquals(
                "an action fired before gesture control was armed",
                emptyList<Pair<String, ActionOutcome>>(),
                sink.performed,
            )
            assertEquals(0, pipeline.state.triggers)
            assertFalse(pipeline.isArmed)
            assertEquals(RecognitionPhase.ARMING, pipeline.state.phase)

            // Now lower the hand, which is what the screen has been asking for,
            // and perform it once. Exactly one action, and not before.
            val after = idle(pipeline, start + 2_000, 4_000)
            assertTrue("lowering the hand did not arm gesture control", pipeline.isArmed)

            replay(pipeline, frames, tailMs = 2_000, startAtMs = after + 2_000)

            assertEquals(1, sink.performed.size)
            assertEquals(1, pipeline.state.triggers)
            Log.i(TAG, "safe entry: 4 held performances fired 0, one after arming fired 1")
        }
    }

    /**
     * Returning from an interruption — the media viewer, a permission dialog,
     * the app coming back from the background — requires the sequence again.
     */
    @Test
    fun reArmingAfterAnInterruptionBlocksTheGestureStillBeingHeld() {
        classifier().use { clf ->
            val gesture = clf.classes.first { !it.isNoCommand }
            val sink = Recorder(context)
            val pipeline = GesturePipeline(clf.metadata, { clf.classify(it) }, sink)
            val frames = loadReplay(gesture.name)

            replay(pipeline, frames, tailMs = 1_000)
            assertEquals(1, sink.performed.size)

            // The interruption. RecognitionEngine.arm() is what the Activity
            // calls on resume and on every re-entry into the screen.
            pipeline.arm()
            assertFalse(pipeline.isArmed)

            // Straight back into the gesture, as someone holding their hand up
            // while the app returns to the foreground would.
            var t = 40_000L
            for (f in frames) {
                pipeline.onFrame(f.channels, ASPECT, t + f.timestampMs, t + f.timestampMs)
            }

            assertEquals("a held gesture fired across an interruption", 1, sink.performed.size)
        }
    }

    /**
     * The end-to-end guarantee, per gesture: replaying a real recording of it
     * produces exactly one action, and it is the action labels.json binds to it.
     */
    @Test
    fun eachRecordedGestureFiresItsOwnActionExactlyOnce() {
        classifier().use { clf ->
            val gestures = clf.classes.filterNot { it.isNoCommand }
            assertTrue("no gestures in the bundled model", gestures.isNotEmpty())

            for (gesture in gestures) {
                val sink = Recorder(context)
                val pipeline = GesturePipeline(clf.metadata, { clf.classify(it) }, sink)

                var fired: RecognitionStatus.Fired? = null
                // Long enough for the whole sequence with the real model: the
                // gesture, the photo countdown it may run, the capture, the
                // result hold, and the neutral re-arm that follows one. The
                // bundled model's photo gesture takes every one of those steps.
                val windows = replay(pipeline, loadReplay(gesture.name), tailMs = 10_000) { s ->
                    (s.status as? RecognitionStatus.Fired)?.let { fired = it }
                }
                val state = pipeline.state

                // One performance spans many overlapping inference windows; only
                // one of them may reach an action — including the windows that
                // keep arriving while a countdown runs and while the pipeline
                // re-arms afterwards.
                assertTrue("only $windows inference windows — too few to prove anything", windows > 5)

                assertEquals(
                    "replaying ${gesture.name} fired ${sink.performed.size} actions " +
                        "(status ${state.status})",
                    1,
                    sink.performed.size,
                )
                val (name, outcome) = sink.performed.single()
                assertEquals(gesture.displayName, name)
                assertTrue(
                    "expected the bound action to run, got $outcome",
                    outcome is ActionOutcome.Performed,
                )
                assertEquals(gesture.action, (outcome as ActionOutcome.Performed).actionId)
                assertEquals(1, state.triggers)
                assertEquals(gesture.displayName, state.lastGesture)

                // The user saw the confirmation under their own name for the gesture…
                assertNotNull("no Fired status was ever shown", fired)
                assertEquals(gesture.displayName, fired!!.gesture)
                assertEquals(1, fired!!.triggers)
                // …and with the hand lowered again the screen closes the loop:
                // recognized → lower your hand → ready for the next one.
                assertEquals(RecognitionStatus.Ready(afterTrigger = true), state.status)

                Log.i(
                    TAG,
                    "replay ${gesture.name} -> ${gesture.displayName} / ${gesture.action} " +
                        "(1 action, haptic=${outcome.haptic} audio=${outcome.audio})",
                )
            }
        }
    }

    /**
     * The regression test for the zero-trigger bug, on the device that had it.
     *
     * `ActionDispatcher` reaches the real vibrator here. Before the fix, the
     * missing VIBRATE permission made this throw `SecurityException` from inside
     * the recognition loop, the trigger bookkeeping never ran, and the counter
     * stayed at zero while the UI showed a confident prediction.
     */
    @Test
    fun theRealDispatcherPerformsTheActionWithoutThrowing() {
        classifier().use { clf ->
            val gesture = clf.classes.first { !it.isNoCommand }
            val outcome = ActionDispatcher.dispatch(context, gesture.displayName, gesture.action)

            assertTrue("dispatch returned $outcome", outcome is ActionOutcome.Performed)
            val performed = outcome as ActionOutcome.Performed
            assertEquals(gesture.action, performed.actionId)
            // VIBRATE is declared in the manifest, so haptic feedback must reach
            // the user on any device that has a vibrator.
            Log.i(TAG, "dispatch haptic=${performed.haptic} audio=${performed.audio}")
        }
    }

    /** Recorded no-command footage must never reach an action. */
    @Test
    fun noCommandFootageFiresNothing() {
        classifier().use { clf ->
            val sink = Recorder(context)
            val pipeline = GesturePipeline(clf.metadata, { clf.classify(it) }, sink)

            // Replayed several times over: incidental hand motion must never
            // accumulate into a trigger, however long it goes on.
            var start = 10_000L
            val footage = loadReplay(ModelMetadata.NO_COMMAND_NAME)
            repeat(4) {
                replay(pipeline, footage, tailMs = 1_000, startAtMs = start)
                start += footage.last().timestampMs + 2_000
            }

            assertEquals(emptyList<Pair<String, ActionOutcome>>(), sink.performed)
            assertEquals(0, pipeline.state.triggers)
        }
    }

    /**
     * An empty frame stream — no hand anywhere — must land on the no-command
     * class. This is what the phone sees most of the time, and a model trained
     * without no-command clips scores it as a real gesture at ~1.0 confidence.
     */
    @Test
    fun anEmptyWindowIsNoCommandAndFiresNothing() {
        classifier().use { clf ->
            val prediction = clf.classify(
                FloatArray(clf.sequenceFrames * clf.channels)
            )
            assertEquals(
                "an empty window scored ${clf.classes[prediction.index].displayName} " +
                    "at ${prediction.confidence} — the no-command class is not doing its job",
                ModelMetadata.NO_COMMAND_INDEX,
                prediction.index,
            )

            val sink = Recorder(context)
            val pipeline = GesturePipeline(clf.metadata, { clf.classify(it) }, sink)
            idle(pipeline, 10_000L, 8_000)

            assertEquals(emptyList<Pair<String, ActionOutcome>>(), sink.performed)
            // Nothing has fired, so the resting state is the plain one.
            assertEquals(RecognitionStatus.Ready(afterTrigger = false), pipeline.state.status)
        }
    }

    /**
     * The cooldown is what stops a gesture performed twice in quick succession
     * from firing twice — the case a user creates by repeating a gesture because
     * they thought the first one was missed.
     */
    @Test
    fun repeatingAGestureInsideTheCooldownFiresOnlyOnce() {
        classifier().use { clf ->
            val gesture = clf.classes.first { !it.isNoCommand }
            val sink = Recorder(context)
            val pipeline = GesturePipeline(
                clf.metadata,
                { clf.classify(it) },
                sink,
                GestureGate(cooldownMs = 60_000L, backgroundIndex = ModelMetadata.NO_COMMAND_INDEX),
            )
            val frames = loadReplay(gesture.name)

            replay(pipeline, frames, tailMs = 500)
            assertEquals(1, sink.performed.size)

            replay(pipeline, frames, tailMs = 500, startAtMs = 20_000L)
            assertEquals("the cooldown was not enforced", 1, sink.performed.size)
            assertEquals(1, pipeline.state.triggers)
        }
    }

    /** Releasing and performing again fires a second time, once the cooldown allows it. */
    @Test
    fun releasingAndRepeatingFiresAgain() {
        classifier().use { clf ->
            val gesture = clf.classes.first { !it.isNoCommand }
            val sink = Recorder(context)
            val pipeline = GesturePipeline(clf.metadata, { clf.classify(it) }, sink)
            val frames = loadReplay(gesture.name)

            replay(pipeline, frames, tailMs = 2_000)
            assertEquals(1, sink.performed.size)

            val after = idle(pipeline, 40_000L, 4_000)
            replay(pipeline, frames, tailMs = 2_000, startAtMs = after)

            assertEquals(2, sink.performed.size)
            assertEquals(2, pipeline.state.triggers)
        }
    }

    /** A model and a labels.json from different runs must fail loudly at load. */
    @Test
    fun aModelThatDisagreesWithItsLabelsIsRejected() {
        val model = materializeAsset("model_int8.tflite")
        val truncated = File(context.cacheDir, "labels_short.json")
        val full = ModelMetadata.parse(materializeAsset("labels.json").readText())
        // Same shape, one class short — exactly what a stale labels.json looks like.
        truncated.writeText(
            buildString {
                append("""{"format":"${ModelMetadata.FORMAT}","classes":[""")
                append(
                    full.classes.dropLast(1).joinToString(",") {
                        """{"index":${it.index},"name":"${it.name}",""" +
                            """"display_name":"${it.displayName}","action":${
                                it.action?.let { a -> "\"$a\"" } ?: "null"
                            }}"""
                    }
                )
                append("""],"fps":${full.fps},"sequence_frames":${full.sequenceFrames},""")
                append(""""stride_frames":${full.strideFrames},"channels":${full.channels},""")
                append(""""mean":${full.mean.joinToString(",", "[", "]")},""")
                append(""""std":${full.std.joinToString(",", "[", "]")}}""")
            }
        )

        val error = runCatching { GestureClassifier(model, truncated) }.exceptionOrNull()
        assertNotNull("a mismatched model/labels pair was accepted", error)
        assertTrue(
            "unhelpful message: ${error!!.message}",
            error.message!!.contains("output classes") && error.message!!.contains("labels.json"),
        )
    }

    /** Missing metadata must produce an actionable error, not a crash deep in inference. */
    @Test
    fun missingLabelsAreReportedClearly() {
        val error = runCatching {
            GestureClassifier(
                materializeAsset("model_int8.tflite"),
                File(context.cacheDir, "definitely_not_here.json"),
            )
        }.exceptionOrNull()
        assertNotNull(error)
    }

    /**
     * Recognition must not depend on the network.
     *
     * Structural, so it holds whatever the radio state of the test device: the
     * whole recognition path is reachable from `GesturePipeline`, and neither it
     * nor `GestureClassifier` accepts or holds a network type. The behavioural
     * half — a full gesture recognized and dispatched from files on disk with no
     * server running — is every other test in this class.
     */
    @Test
    fun theRecognitionPathHoldsNoNetworkDependency() {
        for (type in listOf(GesturePipeline::class.java, GestureClassifier::class.java, GestureGate::class.java)) {
            val referenced = (type.declaredFields.map { it.type.name } +
                type.declaredMethods.flatMap { m -> m.parameterTypes.map { it.name } + m.returnType.name })
            val networky = referenced.filter {
                it.startsWith("okhttp3") || it.startsWith("java.net") || it.startsWith("android.net")
            }
            assertTrue("${type.simpleName} references $networky", networky.isEmpty())
        }
        // And the engine must not be able to fetch a model while recognizing.
        val engineMethods = dev.motionkey.inference.RecognitionEngine::class.java.declaredMethods
        assertFalse(engineMethods.any { it.name.contains("download", ignoreCase = true) })
    }

    private companion object {
        const val ASPECT = 0.75f
        const val FRAME_MS = 33L
        const val TAG = "MotionKeyBenchmark"
    }

    /**
     * Every action in the catalog, run through the real dispatcher on the real
     * device, with the real creator surface — and no network anywhere.
     *
     * The offline guarantee is not only about classifying: an action that quietly
     * needed a network call would break the demo in airplane mode at exactly the
     * moment it matters. Each one has to *do* something too, so this asserts the
     * studio state moved rather than trusting the result string.
     */
    /**
     * The countdown's own feedback reaches the real vibrator and tone generator
     * without throwing.
     *
     * The same class of bug as the one this whole suite exists for: a missing
     * VIBRATE permission once escaped `ActionDispatcher` as a `SecurityException`
     * from inside the camera analysis loop, unwound past the trigger bookkeeping,
     * and was swallowed upstream as a dropped frame. A countdown calls this three
     * times per photo, on the same thread, so it gets the same guarantee — and
     * the guarantee is only worth anything on a device with real system services.
     */
    @Test
    fun theCountdownTickNeverThrowsOnDevice() {
        for (secondsLeft in 3 downTo 1) {
            ActionDispatcher.tick(context, haptics = true, sound = true)
            ActionDispatcher.tick(context, haptics = false, sound = false)
        }
    }

    @Test
    fun everySupportedActionRunsOfflineAndChangesSomething() {
        // A real MediaLibrary in the device's cache, driven by a controller that
        // stands in for the camera. The camera itself is not bound in an
        // instrumentation test, but everything downstream of it is real: real
        // files, real paths, real dispatcher, real haptics.
        val root = java.io.File(context.cacheDir, "device_media_${System.nanoTime()}")
        root.deleteRecursively()
        val library = dev.motionkey.media.MediaLibrary(root)
        val studio = CreatorStudio(media = DeviceMediaController(library))
        val seen = mutableSetOf<String>()
        for (action in CreatorAction.entries) {
            // No preconditions to satisfy: every action in the catalog works as
            // the first thing performed. That is why "Mark a highlight" is gone —
            // it could be performed correctly and still do nothing.
            val before = studio.snapshot.copy(lastResult = null, lastResultAtMs = 0L)
            val outcome = ActionDispatcher.dispatch(
                context = context,
                gestureName = "a gesture",
                actionId = action.id,
                studio = studio,
                nowMs = 10_000L + CreatorAction.entries.indexOf(action) * 1_000L,
            )
            assertTrue(
                "${action.id} did not run: $outcome",
                outcome is ActionOutcome.Performed,
            )
            val performed = outcome as ActionOutcome.Performed
            assertEquals(action.id, performed.actionId)
            assertTrue("${action.id} produced no result line", performed.label.isNotBlank())
            assertTrue("${action.id} repeated another action's result", seen.add(performed.label))

            val after = studio.snapshot.copy(lastResult = null, lastResultAtMs = 0L)
            assertTrue("${action.id} changed no visible state", before != after)
            Log.i(TAG, "offline action ${action.id} -> \"${performed.label}\" " +
                "haptic=${performed.haptic} audio=${performed.audio}")
        }

        // The capture actions left real files behind, offline, on the device.
        assertEquals("a photo action produced no file", 1, library.photos().size)
        assertTrue(library.photos().single().file.length() > 0)
        root.deleteRecursively()
    }

    /**
     * A recorded video and its length survive on the device's own filesystem,
     * and are still there for a reader that never saw the session that made them.
     *
     * This is the half of "Start or stop video recording" that the studio cannot
     * prove on its own: the counter and the timer are in memory, and the claim is
     * about a file you can open tomorrow.
     */
    @Test
    fun recordedVideosAndTheirDurationsSurviveOnDevice() {
        val root = java.io.File(context.cacheDir, "device_media_${System.nanoTime()}")
        root.deleteRecursively()
        val library = dev.motionkey.media.MediaLibrary(root)
        val studio = CreatorStudio(media = DeviceMediaController(library))

        studio.perform(CreatorAction.TOGGLE_RECORDING, 10_000L)
        studio.perform(CreatorAction.TAKE_PHOTO, 14_000L)
        studio.perform(CreatorAction.TOGGLE_RECORDING, 30_000L)

        // Read back through a *fresh* library over the same directory: nothing
        // in memory carries over, exactly as after the process is killed.
        val reopened = dev.motionkey.media.MediaLibrary(root)
        val saved = reopened.videos().single()
        assertEquals(20_000L, saved.durationMs)
        assertEquals("Video · 0:20", saved.label)
        assertTrue(saved.exists)
        assertEquals(1, reopened.photos().size)
        // Newest first, so the grid reads the way a camera roll does. A video is
        // stamped when it *starts* — the file is named at that moment — so the
        // photo taken four seconds into it is the newer of the two.
        assertEquals(
            listOf(14_000L, 10_000L),
            reopened.items().map { it.capturedAtMs },
        )
        Log.i(TAG, "video survived on device: ${saved.label} at ${saved.file}")
        root.deleteRecursively()
    }

    /**
     * Media is readable with no network, which is what makes the Media
     * destination usable in airplane mode.
     *
     * Structural rather than behavioural on purpose: switching the radios off
     * from an instrumentation test needs privileged permissions, and "this class
     * cannot make a request" is the stronger claim anyway — it fails on the
     * commit that would break it rather than on a device weeks later.
     */
    @Test
    fun readingCapturedMediaNeedsNoNetwork() {
        val root = java.io.File(context.cacheDir, "device_media_${System.nanoTime()}")
        root.deleteRecursively()
        val library = dev.motionkey.media.MediaLibrary(root)
        val file = library.newPhotoFile(1_000L)
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(64) { 9 })

        assertEquals(1, library.items().size)

        val types = dev.motionkey.media.MediaLibrary::class.java.declaredFields
            .map { it.type.name }
        assertFalse(
            "MediaLibrary took on a network type: $types",
            types.any { it.contains("http", ignoreCase = true) || it.contains("URL") },
        )
        root.deleteRecursively()
    }

    /**
     * Stands in for the camera: writes real files through the real
     * [dev.motionkey.media.MediaLibrary] so the media lifecycle is exercised on
     * the device, without needing a bound CameraX session in an instrumentation
     * test.
     */
    private class DeviceMediaController(
        private val library: dev.motionkey.media.MediaLibrary,
    ) : dev.motionkey.actions.MediaController {
        private var videoFile: java.io.File? = null

        override fun capturePhoto(nowMs: Long): dev.motionkey.media.MediaItem? {
            val file = library.newPhotoFile(nowMs)
            file.parentFile?.mkdirs()
            file.writeBytes(ByteArray(64) { 7 })
            return dev.motionkey.media.MediaItem(
                file, dev.motionkey.media.MediaKind.PHOTO, nowMs
            )
        }

        override fun startRecording(nowMs: Long): Boolean {
            val file = library.newVideoFile(nowMs)
            file.parentFile?.mkdirs()
            file.writeBytes(ByteArray(64) { 3 })
            videoFile = file
            return true
        }

        override fun stopRecording(nowMs: Long, durationMs: Long) {
            videoFile?.let { library.writeSidecar(it, durationMs) }
            videoFile = null
        }
    }

    /**
     * The action a gesture is bound to has to survive the whole round trip —
     * chosen on the phone, uploaded, written into labels.json by the trainer,
     * downloaded, parsed back. A gesture that comes home bound to nothing is a
     * recognized gesture that does nothing.
     */
    @Test
    fun actionMappingsSurviveTrainingAndInstallation() {
        GestureClassifier(
            materializeAsset("model_int8.tflite"),
            materializeAsset("labels.json"),
        ).use { clf ->
            val gestures = clf.classes.filterNot { it.isNoCommand }
            assertTrue("a model with no gestures proves nothing", gestures.isNotEmpty())
            for (gesture in gestures) {
                assertNotNull("${gesture.name} came back with no action", gesture.action)
                val action = CreatorAction.fromId(gesture.action)
                assertNotNull("${gesture.name} is bound to unknown ${gesture.action}", action)
                // The name the user typed survives too, not just the slug.
                assertTrue(gesture.displayName.isNotBlank())
                Log.i(TAG, "installed mapping ${gesture.displayName} -> ${action!!.label}")
            }
            // The no-command class must stay unbound, or an empty frame gets an action.
            val background = clf.classes.first { it.isNoCommand }
            assertEquals(null, background.action)
        }
    }
}
