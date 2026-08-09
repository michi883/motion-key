package dev.motionkey.inference

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.motionkey.actions.ActionDispatcher
import dev.motionkey.actions.CreatorStudio
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Continuous, fully offline gesture recognition over the landmark stream.
 *
 * Landmark frames arrive from `HandLandmarkAnalyzer` on the CameraX analysis
 * thread; every stride's worth of frames the current sequence is classified on
 * that same thread. Classification is ~1 ms against MediaPipe's ~20-30 ms, so a
 * second thread would only add latency and races — and the UI thread is never
 * touched.
 *
 * All the decision-making lives in [GesturePipeline], which has no Android
 * dependencies and is unit-tested by replaying recorded landmark CSVs. This
 * class is the glue: load the model, own the lock, publish a [StateFlow], and
 * hand real actions to the real dispatcher.
 *
 * Recognition needs no network: [start] loads the model from app-private
 * storage, every dependency is on-device, and airplane mode changes nothing.
 * There is no HTTP client here and no call into [ModelStore] — the only network
 * code in the app runs from the training screen, between takes.
 */
class RecognitionEngine(
    private val context: Context,
    /**
     * The creator surface actions act on. Recognition is only convincing if a
     * gesture visibly *does* something, so the studio is a first-class dependency
     * rather than something the UI fakes afterwards.
     */
    val studio: CreatorStudio = CreatorStudio(),
    /**
     * The user's live gesture → action mapping.
     *
     * Read on every trigger rather than captured at start, so re-pointing a
     * gesture while recognition is running takes effect on the next gesture. The
     * mapping used to come out of the model's `labels.json`, which made it a
     * property of the classifier and meant changing it required retraining one.
     */
    private val bindings: () -> GestureBindings = { GestureBindings.EMPTY },
) : AutoCloseable {

    private val _state = MutableStateFlow(RecognitionState())
    val state: StateFlow<RecognitionState> = _state.asStateFlow()

    /**
     * Guards the classifier and the pipeline: frames arrive on the camera
     * analysis thread while start/stop come from the UI, and closing an
     * interpreter mid-inference would crash. Held for ~1 ms per stride.
     */
    private val lock = Any()

    private var classifier: GestureClassifier? = null
    private var pipeline: GesturePipeline? = null

    /**
     * The last few windows, newest last — what the Diagnostics panel shows and
     * what a bug report can be built from.
     *
     * Bounded, because this is written once per stride for as long as gesture
     * control is running; logcat keeps the full record. Guarded by [lock] like
     * everything else the analysis thread touches.
     */
    private val lastTraces = ArrayDeque<RecognitionTrace>()

    /** A snapshot of the recent recognition windows, oldest first. */
    fun recentTraces(): List<RecognitionTrace> = synchronized(lock) { lastTraces.toList() }

    val isRunning: Boolean get() = synchronized(lock) { classifier != null }

    /** The class table the running model was trained with, for the UI. */
    val classes: List<GestureClass>
        get() = synchronized(lock) { classifier?.classes.orEmpty() }

    /**
     * Loads the installed model and starts gating. Returns an error message, or
     * null on success.
     */
    fun start(): String? = synchronized(lock) {
        if (classifier != null) return@synchronized null
        val store = ModelStore(context)
        if (!store.isModelAvailable() && !store.installBundledModelIfAny()) {
            _state.value = RecognitionState(
                phase = RecognitionPhase.ERROR,
                status = RecognitionStatus.ModelMissing,
            )
            return@synchronized RecognitionStatus.ModelMissing.guidance
        }
        try {
            val clf = GestureClassifier(store.modelFile, store.labelsFile)
            classifier = clf
            pipeline = GesturePipeline(
                metadata = clf.metadata,
                classifier = { raw -> clf.classify(raw) },
                actions = { binding ->
                    ActionDispatcher.dispatch(
                        context = context,
                        gestureName = binding.displayName,
                        actionId = binding.actionId,
                        studio = studio,
                        nowMs = System.currentTimeMillis(),
                        haptics = binding.haptics,
                        sound = binding.sound,
                    )
                },
                bindings = bindings,
                // Per-gesture, exactly like the trigger's own feedback: a
                // gesture with its tone switched off counts in silently too.
                counter = { binding, _ ->
                    ActionDispatcher.tick(
                        context = context,
                        haptics = binding.haptics,
                        sound = binding.sound,
                    )
                },
                // Every inference window, fired or not, on its own logcat line.
                // A session that misbehaves across the room is otherwise gone by
                // the time anyone reads the screen — and "it did not fire" has
                // two opposite causes that only this can tell apart.
                trace = { t ->
                    Log.i(TRACE_TAG, t.toLogLine())
                    lastTraces.add(t)
                    if (lastTraces.size > TRACE_HISTORY) lastTraces.removeFirst()
                },
            )
            // A freshly built pipeline is already disarmed; this is belt and
            // braces for the path where an existing one is being restarted.
            pipeline!!.arm()
            _state.value = pipeline!!.state
            // The *resolved* vocabulary, not the trained one: what the log claims
            // will fire has to be what actually fires.
            val live = bindings()
            val vocabulary = clf.classes.joinToString { c ->
                live.resolve(c).let { "${it.displayName}→${it.actionId ?: "—"}" }
            }
            Log.i(TAG, "recognizing [$vocabulary] at ${clf.fps} fps, ${clf.sequenceFrames} frames")
            null
        } catch (e: Exception) {
            // A model whose labels.json is missing, malformed, of the wrong
            // format version, or out of step with the model's output tensor all
            // land here — and all say what to do about it.
            val message = e.message ?: "Could not load the model (${e::class.java.simpleName})"
            Log.e(TAG, "model load failed", e)
            classifier = null
            pipeline = null
            _state.value = RecognitionState(
                phase = RecognitionPhase.ERROR,
                status = RecognitionStatus.PipelineError(message),
            )
            message
        }
    }

    fun stop() {
        synchronized(lock) {
            classifier?.close()
            classifier = null
            pipeline = null
            // Cleared on stop but deliberately *not* on arm: re-arming happens on
            // every pause, resume and glance at the media viewer, and throwing
            // the record away there would delete the evidence for the session the
            // user is still in the middle of.
            lastTraces.clear()
        }
        _state.value = RecognitionState(phase = RecognitionPhase.STOPPED)
    }

    /**
     * Throws away every scrap of recognition state and requires the neutral
     * arming sequence again.
     *
     * Called on every interruption that could leave a half-collected gesture in
     * the window or a hand in front of the lens that the user did not mean as a
     * command: the app going to the background and coming back, returning from
     * the media viewer or a permission dialog, the screen being re-entered. Cheap
     * — it clears counters and resets a ring buffer — and idempotent, so the
     * right call is always "arm again" rather than reasoning about whether this
     * particular interruption needed it.
     */
    fun arm() {
        val next = synchronized(lock) { pipeline?.also { it.arm() }?.state } ?: return
        _state.value = next
    }

    /** True once the neutral sequence has completed and gestures can fire. */
    val isArmed: Boolean get() = synchronized(lock) { pipeline?.isArmed == true }

    /**
     * Feeds one landmark frame. [detectLatencyMs] is what the camera+MediaPipe
     * stage cost, so the reported pipeline latency is genuinely end to end.
     * Called on the CameraX analysis thread.
     */
    fun onLandmarkFrame(
        frame: FloatArray,
        aspect: Float,
        timestampMs: Long,
        detectLatencyMs: Double,
    ) {
        val next = synchronized(lock) {
            val active = pipeline ?: return
            try {
                active.onFrame(frame, aspect, timestampMs, SystemClock.elapsedRealtime(), detectLatencyMs)
            } catch (e: Exception) {
                // Nothing in the pipeline is supposed to throw. If something
                // does, it must be visible on screen rather than swallowed by
                // the camera loop, which is exactly how the zero-trigger bug
                // stayed invisible.
                Log.e(TAG, "recognition pipeline failed", e)
                RecognitionState(
                    running = true,
                    phase = RecognitionPhase.ERROR,
                    status = RecognitionStatus.PipelineError(
                        e.message ?: e::class.java.simpleName
                    ),
                )
            }
        }
        // Once per actual recognition, not once per frame of the result hold —
        // the Fired status stays on screen for seconds afterwards.
        if (next.recognitions != _state.value.recognitions) {
            Log.i(
                TAG,
                "TRIGGER gesture=${next.lastGesture} action=${next.lastAction} " +
                    "fired=${next.triggers} recognized=${next.recognitions}",
            )
        }
        _state.value = next
        val samples = pipeline?.latencySamples ?: 0L
        if (samples > 0 && samples % LOG_EVERY == 0L) logLatency()
    }

    /**
     * Emits the end-to-end latency line benchmarks/run_device_pipeline.sh
     * scrapes. Keep the format stable.
     */
    fun logLatency() {
        val active = synchronized(lock) { pipeline } ?: return
        val clf = synchronized(lock) { classifier } ?: return
        Log.i(
            BENCHMARK_TAG,
            "pipeline_ms p50=${"%.2f".format(active.latencyPercentile(0.50))} " +
                "p95=${"%.2f".format(active.latencyPercentile(0.95))} " +
                "n=${active.latencySamples} frames=${clf.sequenceFrames} fps=${clf.fps}",
        )
    }

    override fun close() = stop()

    companion object {
        private const val LOG_EVERY = 30L
        private const val TAG = "RecognitionEngine"
        private const val BENCHMARK_TAG = "MotionKeyBenchmark"

        /**
         * Its own tag so a session can be captured with
         * `adb logcat -s MotionKeyTrace:I` and nothing else.
         * `benchmarks/run_device_eval.sh` scrapes it — keep the format stable.
         */
        const val TRACE_TAG = "MotionKeyTrace"

        /** Windows kept in memory. About two minutes of continuous recognition. */
        private const val TRACE_HISTORY = 400
    }
}
