package dev.motionkey.inference

import dev.motionkey.actions.ActionOutcome

/**
 * One classifier verdict: the winning output index and its score.
 *
 * [scores] is the whole distribution, when the classifier can cheaply supply it.
 * It exists for [RecognitionTrace] — a window that lost 0.52 to 0.48 and one
 * that lost 0.95 to 0.02 are the same "did not fire" without it, and they have
 * nothing in common otherwise. Nullable because a test fake has no distribution
 * to give, and **borrowed, not owned**: [GestureClassifier] hands out its reusable
 * buffer to keep the hot path allocation-free, so read it before the next
 * [SequenceClassifier.classify] or copy what you need. The pipeline reads it
 * synchronously, on the same call.
 *
 * Equality is the data class default, which for [scores] means reference
 * identity. Nothing compares Predictions; if anything ever does, compare the
 * index and confidence.
 */
data class Prediction(
    val index: Int,
    val confidence: Float,
    val scores: FloatArray? = null,
)

/** Classifies one raw landmark sequence. Injected so the pipeline needs no LiteRT. */
fun interface SequenceClassifier {
    fun classify(rawSequence: FloatArray): Prediction
}

/**
 * Performs the action a recognized gesture is bound to. Injected so the pipeline
 * needs no Context.
 *
 * Takes a [GestureBinding], not a [GestureClass]: what fires is the user's
 * *current* choice, resolved fresh on every trigger, not what the model was
 * trained alongside.
 */
fun interface ActionSink {
    fun perform(binding: GestureBinding): ActionOutcome
}

/**
 * One beat of a photo countdown — a short buzz, a short tone, or nothing.
 *
 * Separate from [ActionSink] rather than a second method on it, so the pipeline
 * can still be handed a lambda and every existing caller keeps working. Its own
 * seam also makes the honest statement about what it is: feedback, with no
 * outcome and nothing that depends on it. Failures are swallowed at the call
 * site — a missing vibrator must not cost the user their photo.
 */
fun interface CountdownSink {
    fun tick(binding: GestureBinding, secondsLeft: Int)
}

/**
 * Everything the recognition screen shows, and everything a test asserts.
 *
 * [recognitions] counts gestures the gate accepted; [triggers] counts actions
 * that actually ran. They differ exactly when a gesture is bound to an action
 * this build cannot perform — which is precisely the case that used to look
 * like "nothing happened".
 */
data class RecognitionState(
    val running: Boolean = false,
    val phase: RecognitionPhase = RecognitionPhase.STOPPED,
    val status: RecognitionStatus = RecognitionStatus.Stopped,
    /**
     * True once the neutral arming sequence has completed. **Nothing can fire
     * while this is false** — see [GestureArming].
     */
    val armed: Boolean = false,
    /** 0..1 through the arming sequence, for the "Getting ready" indicator. */
    val armProgress: Float = 0f,
    val handPresent: Boolean = false,
    val handFullyVisible: Boolean = false,
    /** 0..1 while the sequence window fills. */
    val collectProgress: Float = 0f,
    /** 0..1 streak towards the confirmation threshold. */
    val confirmProgress: Float = 0f,
    /** Diagnostics only — never the primary UI signal. */
    val topGesture: String? = null,
    val confidence: Float = 0f,
    val lastGesture: String? = null,
    val lastAction: String? = null,
    val lastTriggerAtMs: Long = 0L,
    val recognitions: Int = 0,
    val triggers: Int = 0,
    val pipelineP50Ms: Double = 0.0,
    val pipelineP95Ms: Double = 0.0,
)

/**
 * The recognition → action chain, with every Android dependency injected.
 *
 * Frames in, [RecognitionState] out, actions performed through [actions] as a
 * side effect. Owns the sliding window, the gate, the counters and the timing;
 * knows nothing about LiteRT, Context, vibrators or Compose. That is what lets
 * `GesturePipelineTest` replay real recorded landmark CSVs through the exact
 * production logic and assert that one performance of a gesture produces
 * exactly one action.
 *
 * Ordering rule, learned the hard way: **the trigger is recorded before the
 * action is performed.** The counter and the state used to be updated after
 * dispatch, so when dispatch threw (a missing VIBRATE permission), the throw
 * unwound past them and was swallowed upstream as a dropped camera frame. The
 * gate had consumed the trigger, the user saw a confident prediction, and the
 * counter sat at zero forever. Bookkeeping first, side effects second, and
 * [actions] failures are caught and surfaced rather than propagated.
 *
 * Entry rule, learned the same way: **a pipeline starts disarmed.** Constructing
 * one, or calling [arm], throws away every scrap of accumulated state and
 * requires [GestureArming]'s neutral sequence before a single action can run.
 * That is what makes "opening gesture control can never fire an action by
 * itself" a property of this class rather than a hope about how the UI calls it.
 */
class GesturePipeline(
    val metadata: ModelMetadata,
    private val classifier: SequenceClassifier,
    private val actions: ActionSink,
    private val gate: GestureGate = GestureGate(backgroundIndex = ModelMetadata.NO_COMMAND_INDEX),
    /** How long a fired result stays on screen before the UI returns to idle. */
    val resultHoldMs: Long = DEFAULT_RESULT_HOLD_MS,
    /** The neutral-state guard every session has to clear before anything fires. */
    private val arming: GestureArming = GestureArming(),
    /**
     * The user's current gesture → action mapping, read **on every trigger**.
     *
     * A function rather than a value because the mapping can change while
     * recognition is running: the user edits a gesture, comes back, and the next
     * performance must fire the new action. Capturing it once at construction
     * would reintroduce exactly the staleness that moving the mapping out of
     * `labels.json` was meant to remove.
     */
    private val bindings: () -> GestureBindings = { GestureBindings.EMPTY },
    /** Per-count feedback while a photo counts in. Defaults to silence. */
    private val counter: CountdownSink = CountdownSink { _, _ -> },
    /**
     * Where per-window evidence goes. A no-op by default, and identity-compared
     * before any trace is built, so an untraced session allocates nothing extra.
     */
    private val trace: TraceSink = TraceSink.NONE,
    /**
     * The class each replayed window is known to belong to, for a labelled
     * evaluation run. Null in a live session — there is no ground truth there.
     */
    private val expectedClass: String? = null,
) {

    private val tracing = trace !== TraceSink.NONE

    private val buffer =
        SequenceBuffer(metadata.sequenceFrames, metadata.channels, 1000L / metadata.fps)
    private val rawSequence = FloatArray(metadata.sequenceFrames * metadata.channels)
    private val latency = LatencyTracker()
    private var framesSinceInference = 0
    private var firedUntilMs = Long.MIN_VALUE

    /** Inference windows classified since [arm], and the trace's window number. */
    private var windowsClassified = 0L

    /**
     * What the last dispatch did, so the trace can report it.
     *
     * Set by [perform] and read by the trace emitted at the end of the same
     * window, which is the only reason it is a field rather than a return value:
     * dispatch happens several frames deep inside [apply].
     */
    private var lastOutcome: String? = null

    /** The action the traced window resolved to, alongside [lastOutcome]. */
    private var lastActionId: String? = null

    /**
     * Consecutive grid slots filled with a hand-absent frame.
     *
     * Counted in slots rather than camera frames because that is the unit the
     * window is made of: once this reaches [ModelMetadata.sequenceFrames], every
     * row the classifier is about to look at is empty. See [windowIsEmpty].
     */
    private var absentSlots = 0

    /**
     * When the current "not recognized" message stops being news.
     *
     * A missed attempt is worth one beat of feedback and no more. Left sticky it
     * outlives the attempt it describes and becomes a verdict on whatever the
     * user does next — which is how a screen ends up telling someone reaching for
     * a coffee that their gesture was not recognized.
     */
    private var notRecognizedUntilMs = Long.MIN_VALUE

    /**
     * Whether anything has fired since [reset].
     *
     * Only changes the resting state's wording — "Ready" before the first
     * trigger, "Ready for next gesture" after one — which is what closes the
     * acknowledgement loop: recognized → lower your hand → ready again.
     */
    private var firedAny = false

    /**
     * When the "Gesture control ready" acknowledgement stops being news.
     *
     * Arming completing is the one moment the user is waiting for, so it gets a
     * beat of its own rather than dropping straight into the resting state — a
     * screen that goes from "Getting ready" to "Ready" with no marker in between
     * leaves them unsure whether it finished or gave up.
     */
    private var armedUntilMs = Long.MIN_VALUE

    /**
     * A capture that has been decided on and is waiting out its count.
     *
     * While this is non-null the pipeline is closed for business: [onFrame]
     * returns before a frame reaches the window, so the gate is never offered
     * anything and no second action can be manufactured. That is the same shape
     * as the arming guard, and for the same reason — "actions are disabled" has
     * to be a property of this class, not a convention the callers keep.
     */
    private var countdown: Countdown? = null

    private data class Countdown(
        val binding: GestureBinding,
        val endsAtMs: Long,
        /** The count last announced, so each number ticks exactly once. */
        val announced: Int,
    )

    var state = disarmedState()
        private set

    /** True once the neutral sequence has completed and actions may fire. */
    val isArmed: Boolean get() = arming.isArmed

    /** Total end-to-end samples recorded, for the benchmark line. */
    val latencySamples: Long get() = latency.count

    fun latencyPercentile(p: Double): Double = latency.percentile(p)

    /**
     * Throws away everything and requires the neutral sequence again.
     *
     * Every field that could carry a half-finished gesture across a screen
     * transition is cleared here — the landmark window, the gate's streak, its
     * latch, its cooldown, its near-miss run, the result holds, and the arming
     * state itself. Call this on entering gesture control and after any
     * interruption; there is no cheaper "soft" variant on purpose, because a
     * partial reset is what a stale window survives.
     */
    fun arm() {
        buffer.reset()
        gate.reset()
        arming.disarm()
        latency.reset()
        framesSinceInference = 0
        windowsClassified = 0L
        lastOutcome = null
        lastActionId = null
        // A fresh window starts empty, so it counts as empty until a hand
        // arrives — which is also what stops a stale window firing on the first
        // classification after a re-arm.
        absentSlots = BIG_SLOT_COUNT
        firedUntilMs = Long.MIN_VALUE
        notRecognizedUntilMs = Long.MIN_VALUE
        armedUntilMs = Long.MIN_VALUE
        firedAny = false
        // A countdown does not survive leaving the screen. Its whole premise is
        // that the user is standing in front of the camera getting ready; a
        // photo that lands after they have walked away is not the one they asked
        // for.
        countdown = null
        state = disarmedState()
    }

    /** [arm] under its older name — a reset and a re-arm are the same thing now. */
    fun reset() = arm()

    private fun disarmedState() = RecognitionState(
        running = true,
        phase = RecognitionPhase.ARMING,
        status = RecognitionStatus.Arming(handPresent = false, progress = 0f),
        armed = false,
        armProgress = 0f,
    )

    /**
     * The resting state, worded for whether anything has fired yet — or the
     * arming acknowledgement while it is still worth showing.
     */
    private fun ready(nowMs: Long): RecognitionStatus =
        if (nowMs < armedUntilMs) {
            RecognitionStatus.Armed
        } else {
            RecognitionStatus.Ready(afterTrigger = firedAny)
        }

    /**
     * Hand in frame, nothing being asked for. The state ordinary movement lands
     * in, and deliberately the least eventful thing on the screen.
     *
     * Reaching it also cancels any outstanding "not recognized": the model has
     * since looked at a window and found nothing gesture-shaped, which is the
     * clearest possible evidence that the earlier near-miss is over.
     */
    private fun watching(nowMs: Long): RecognitionStatus {
        notRecognizedUntilMs = Long.MIN_VALUE
        return RecognitionStatus.Watching
    }

    /**
     * Feeds one landmark frame and returns the new state.
     *
     * [timestampMs] places the frame on the model's fixed-rate grid; [nowMs] is
     * wall-ish time for the gate's cooldown (the two are separate so tests can
     * drive them independently). [detectLatencyMs] is what camera + MediaPipe
     * cost, so the reported pipeline latency is genuinely end to end.
     */
    fun onFrame(
        frame: FloatArray,
        aspect: Float,
        timestampMs: Long,
        nowMs: Long,
        detectLatencyMs: Double = 0.0,
    ): RecognitionState {
        val present = LandmarkFormat.isPresent(frame)
        val fullyVisible = present && LandmarkFormat.isFullyVisible(frame, aspect)

        // A countdown owns the pipeline for as long as it runs. The frame is not
        // even collected: the window it would join is thrown away at the end
        // anyway, and a gate that is never offered anything cannot produce a
        // second Fire while the first one is still being counted in.
        countdown?.let { return tick(it, present, fullyVisible, nowMs) }

        val pushed = buffer.add(frame, timestampMs)
        if (pushed > 0) {
            framesSinceInference += pushed
            absentSlots = if (present) 0 else (absentSlots + pushed).coerceAtMost(BIG_SLOT_COUNT)
        }
        val ready = buffer.isFull && framesSinceInference >= metadata.strideFrames

        if (!ready) {
            return presenceOnly(present, fullyVisible, nowMs)
        }
        framesSinceInference = 0

        val startNanos = System.nanoTime()
        buffer.snapshotInto(rawSequence)
        val prediction = try {
            classifier.classify(rawSequence)
        } catch (e: Exception) {
            return fail("classifier failed: ${e.message ?: e::class.java.simpleName}")
        }
        val windowMs = detectLatencyMs + (System.nanoTime() - startNanos) / 1e6
        latency.add(windowMs)
        // Built here, while the classifier's reusable score buffer still holds
        // this window's distribution. Skipped entirely when nothing is listening.
        val scored = if (tracing) topClasses(prediction) else emptyList()
        windowsClassified++

        val gestureClass = metadata.classAt(prediction.index)
            ?: return fail(
                "model produced class ${prediction.index}, but labels.json describes " +
                    "${metadata.classes.size} classes — the model and its metadata do not match."
            )

        // Nothing may fire until the camera has watched the user do nothing.
        //
        // This is checked *before* the gate is offered anything, not after: the
        // gate is where a Fire decision is manufactured, and the only way to be
        // certain one cannot escape during arming is for the gate never to see
        // the window at all. It is also kept clear throughout, so the streak the
        // user's held gesture would otherwise have built up is not waiting to
        // fire the instant arming completes.
        if (!arming.isArmed) {
            gate.reset()
            val armedNow = arming.observe(isNeutral(present, prediction.index))
            if (armedNow) armedUntilMs = nowMs + ARMED_HOLD_MS
            // Traced too. "Nothing fired" during arming and "nothing fired"
            // after it look identical in a log that only records the gate, and
            // an arming sequence that never completes is a real failure mode.
            emitTrace(
                scored = scored,
                decision = RecognitionTrace.Decisions.ARMING,
                reason = RecognitionTrace.Reasons.NOT_ARMED,
                armed = false,
                fullyVisible = fullyVisible,
                nowMs = nowMs,
                latencyMs = windowMs,
                actionId = null,
                outcome = null,
            )
            return armingState(present, fullyVisible, nowMs)
        }

        // A window with no hand anywhere in it cannot be a gesture, whatever the
        // classifier makes of it. Substituting the no-command class releases the
        // latch and reports Idle rather than letting an over-confident model fire
        // at an empty frame.
        //
        // **Whole window, not the current frame.** Keying this on `present` alone
        // looks equivalent and is not: plenty of gestures end with the hand
        // leaving the shot, so the frame that arrives when the window is finally
        // classified is often empty while the window itself is the gesture. That
        // version threw away the tail of every such performance, and one of the
        // bundled model's own gestures stopped firing entirely.
        val empty = windowIsEmpty()
        val decision = if (empty) {
            gate.offer(gate.backgroundIndex, 1f, nowMs)
        } else {
            gate.offer(prediction.index, prediction.confidence, nowMs)
        }
        lastOutcome = null
        lastActionId = null
        val next = apply(decision, gestureClass, present, fullyVisible, nowMs)
        emitTrace(
            scored = scored,
            decision = tokenFor(decision),
            reason = reasonFor(decision, empty),
            armed = true,
            fullyVisible = fullyVisible,
            nowMs = nowMs,
            latencyMs = windowMs,
            actionId = lastActionId,
            outcome = lastOutcome,
            emptyWindow = empty,
        )
        return next
    }

    /** The classifier's distribution as a ranked, named top-N. */
    private fun topClasses(prediction: Prediction): List<RecognitionTrace.ScoredClass> {
        val scores = prediction.scores
            // A classifier that gives no distribution still gets its winner
            // recorded — the top-1 is the part every consumer needs.
            ?: return listOf(
                RecognitionTrace.ScoredClass(
                    prediction.index,
                    metadata.wireNameOf(prediction.index),
                    prediction.confidence,
                )
            )
        return scores.indices
            .sortedByDescending { scores[it] }
            .take(RecognitionTrace.TOP_N)
            .map {
                RecognitionTrace.ScoredClass(it, metadata.wireNameOf(it), scores[it])
            }
    }

    /** How many frames of the window the classifier just looked at had a hand in them. */
    private fun handFramesInWindow(): Int {
        var n = 0
        for (f in 0 until metadata.sequenceFrames) {
            if (rawSequence[f * metadata.channels + LandmarkFormat.PRESENT_CHANNEL] >= 0.5f) n++
        }
        return n
    }

    private fun tokenFor(decision: GestureGate.Decision): String = when (decision) {
        is GestureGate.Decision.Fire -> RecognitionTrace.Decisions.FIRE
        is GestureGate.Decision.Confirming -> RecognitionTrace.Decisions.CONFIRMING
        is GestureGate.Decision.Cooldown -> RecognitionTrace.Decisions.COOLDOWN
        is GestureGate.Decision.Holding -> RecognitionTrace.Decisions.HOLDING
        is GestureGate.Decision.LowConfidence -> RecognitionTrace.Decisions.LOW_CONFIDENCE
        GestureGate.Decision.Idle -> RecognitionTrace.Decisions.IDLE
    }

    private fun reasonFor(decision: GestureGate.Decision, empty: Boolean): String = when (decision) {
        is GestureGate.Decision.Fire -> ""
        is GestureGate.Decision.Confirming -> RecognitionTrace.Reasons.AWAITING_STREAK
        is GestureGate.Decision.Cooldown -> RecognitionTrace.Reasons.IN_COOLDOWN
        is GestureGate.Decision.Holding -> RecognitionTrace.Reasons.STILL_HELD
        is GestureGate.Decision.LowConfidence -> RecognitionTrace.Reasons.BELOW_THRESHOLD
        GestureGate.Decision.Idle ->
            if (empty) RecognitionTrace.Reasons.EMPTY_WINDOW
            else RecognitionTrace.Reasons.NO_COMMAND_CLASS
    }

    private fun emitTrace(
        scored: List<RecognitionTrace.ScoredClass>,
        decision: String,
        reason: String,
        armed: Boolean,
        fullyVisible: Boolean,
        nowMs: Long,
        latencyMs: Double,
        actionId: String?,
        outcome: String?,
        emptyWindow: Boolean = false,
    ) {
        if (!tracing) return
        trace.onWindow(
            RecognitionTrace(
                window = windowsClassified - 1,
                timestampMs = nowMs,
                armed = armed,
                top = scored,
                decision = decision,
                reason = reason,
                handFrames = handFramesInWindow(),
                windowFrames = metadata.sequenceFrames,
                emptyWindow = emptyWindow,
                fullyVisible = fullyVisible,
                latencyMs = latencyMs,
                actionId = actionId,
                outcome = outcome,
                expected = expectedClass,
            )
        )
    }

    /**
     * One frame of a running countdown: announce the number if it has changed,
     * and capture the moment it runs out.
     *
     * Driven by camera frames rather than a timer because the pipeline has no
     * clock of its own and needs none — frames arrive 15-20 times a second, which
     * is finer than a countdown displayed in whole seconds, and it keeps the
     * whole sequence replayable on the JVM.
     */
    private fun tick(
        active: Countdown,
        present: Boolean,
        fullyVisible: Boolean,
        nowMs: Long,
    ): RecognitionState {
        val remainingMs = active.endsAtMs - nowMs
        if (remainingMs <= 0L) return capture(active, present, fullyVisible, nowMs)

        // Whole seconds, rounded up, so the first frame reads "3" and the number
        // shown is always the number of seconds still to wait.
        val secondsLeft = ((remainingMs + 999L) / 1000L).toInt().coerceAtLeast(1)
        if (secondsLeft != active.announced) {
            countdown = active.copy(announced = secondsLeft)
            // Feedback is never allowed to cost the capture.
            runCatching { counter.tick(active.binding, secondsLeft) }
        }
        state = state.copy(
            phase = RecognitionPhase.COUNTDOWN,
            status = RecognitionStatus.CountingDown(active.binding.displayName, secondsLeft),
            handPresent = present,
            handFullyVisible = fullyVisible,
            collectProgress = 0f,
            confirmProgress = 0f,
        )
        return state
    }

    /**
     * The end of a countdown: take the photo, then require the neutral sequence
     * again before anything else can fire.
     *
     * The re-arm is the point. The user has just been counted in with their hand
     * down and their attention on the lens; the gesture that started this is long
     * over, but the *next* window is whatever they do while looking at the result.
     * Going straight back to armed would let a shrug fire the shortcut again.
     */
    private fun capture(
        active: Countdown,
        present: Boolean,
        fullyVisible: Boolean,
        nowMs: Long,
    ): RecognitionState {
        countdown = null
        firedUntilMs = nowMs + resultHoldMs
        state = perform(
            active.binding,
            state.copy(
                phase = RecognitionPhase.FIRED,
                handPresent = present,
                handFullyVisible = fullyVisible,
            ),
            nowMs,
        )
        rearm()
        return state
    }

    /**
     * Requires the neutral sequence again **without erasing what just happened**.
     *
     * [arm] replaces the whole state, which is right on entry and wrong here: the
     * result the user is reading, the counters and the latency samples all have
     * to survive a mid-session re-arm. Everything that could carry a
     * half-collected gesture across it is still cleared.
     */
    private fun rearm() {
        buffer.reset()
        gate.reset()
        arming.disarm()
        framesSinceInference = 0
        absentSlots = BIG_SLOT_COUNT
        notRecognizedUntilMs = Long.MIN_VALUE
        armedUntilMs = Long.MIN_VALUE
    }

    /**
     * True when no hand has been seen for a whole sequence's worth of grid slots
     * — so every frame the classifier just looked at was empty.
     */
    private fun windowIsEmpty(): Boolean = absentSlots >= metadata.sequenceFrames

    /**
     * Whether this window is evidence that the user is not asking for anything.
     *
     * Hand out of frame counts regardless of what the classifier says: an empty
     * window is the clearest neutral there is, and depending on the model to
     * recognize it would make arming only as reliable as the model's handling of
     * a case it may have few examples of.
     */
    private fun isNeutral(present: Boolean, index: Int): Boolean =
        !present || index == gate.backgroundIndex

    /** The state while gesture control is starting up and nothing can fire. */
    private fun armingState(
        present: Boolean,
        fullyVisible: Boolean,
        nowMs: Long,
    ): RecognitionState {
        // A result that is still worth reading outranks the arming message.
        //
        // Only reachable through the mid-session re-arm a countdown capture
        // triggers: without this the photo's own "Photo 1 captured" would be
        // replaced by "Lower your hand" on the very next camera frame, about
        // fifty milliseconds after the shutter.
        val holding = nowMs < firedUntilMs
        state = state.copy(
            running = true,
            phase = if (holding) RecognitionPhase.FIRED else RecognitionPhase.ARMING,
            status = if (holding) {
                state.status
            } else {
                RecognitionStatus.Arming(present, arming.progress)
            },
            armed = false,
            armProgress = arming.progress,
            handPresent = present,
            handFullyVisible = fullyVisible,
            collectProgress = buffer.fillRatio,
        ).let {
            // Arming completing on this very window: say so immediately rather
            // than a third of a second later on the next frame.
            if (arming.isArmed) {
                it.copy(
                    phase = if (holding) RecognitionPhase.FIRED else RecognitionPhase.WAITING,
                    status = if (holding) state.status else ready(nowMs),
                    armed = true,
                    armProgress = 1f,
                )
            } else {
                it
            }
        }
        return state
    }

    /**
     * Between inference windows: only hand presence and the fill progress
     * change, so the last classified verdict has to survive.
     *
     * Precedence matters here. A verdict from a full window is the freshest real
     * information and outranks the frame-level hints; "hand partly out of frame"
     * is offered as the *explanation* for a window that failed to recognize
     * anything, not as a replacement for one that did. An error is sticky until
     * the next successful classification clears it, so a fault cannot be papered
     * over by the next ordinary frame — which is how failures used to disappear.
     */
    private fun presenceOnly(
        present: Boolean,
        fullyVisible: Boolean,
        nowMs: Long,
    ): RecognitionState {
        // An error outranks arming, and has to be checked first.
        //
        // A model whose class table does not match it, or a classifier that
        // throws, fails on the very first window — which is *during* arming. If
        // the arming branch below ran first, every frame in between would
        // overwrite the error with "Getting ready", and a broken model would show
        // up as a screen that starts up forever rather than one that says what is
        // wrong. The error is sticky until a window classifies successfully.
        if (state.phase == RecognitionPhase.ERROR) {
            state = state.copy(
                handPresent = present,
                handFullyVisible = fullyVisible,
                collectProgress = buffer.fillRatio,
            )
            return state
        }

        // Still starting up: the only thing worth saying is what is being waited
        // for. Tracking progress and near-miss verdicts are about a session that
        // has not begun.
        if (!arming.isArmed) return armingState(present, fullyVisible, nowMs)

        val collecting = buffer.fillRatio
        val status: RecognitionStatus
        val phase: RecognitionPhase
        when {
            nowMs < firedUntilMs -> {
                status = state.status
                phase = RecognitionPhase.FIRED
            }

            state.phase == RecognitionPhase.ERROR -> {
                status = state.status
                phase = RecognitionPhase.ERROR
            }

            !present -> {
                status = ready(nowMs)
                phase = RecognitionPhase.WAITING
            }

            collecting < 1f -> {
                status = when {
                    !fullyVisible -> RecognitionStatus.MoveIntoFrame
                    // A hand that has only just arrived has not started a gesture
                    // yet, and saying "Tracking gesture" at it announces one that
                    // is not happening. Neutral until there is enough movement to
                    // be tracking anything.
                    collecting < HAND_DETECTED_RATIO -> RecognitionStatus.HandDetected
                    else -> RecognitionStatus.Tracking(collecting)
                }
                phase = RecognitionPhase.TRACKING
            }

            // A missed attempt that has had its beat on screen decays to the
            // resting state rather than persisting into everything after it.
            state.status is RecognitionStatus.NotRecognized && nowMs >= notRecognizedUntilMs -> {
                status = watching(nowMs)
                phase = RecognitionPhase.TRACKING
            }

            isVerdict(state.status) -> {
                status = state.status
                phase = state.phase.takeIf { it != RecognitionPhase.WAITING }
                    ?: RecognitionPhase.TRACKING
            }

            !fullyVisible -> {
                status = RecognitionStatus.MoveIntoFrame
                phase = RecognitionPhase.TRACKING
            }

            else -> {
                status = state.status
                phase = RecognitionPhase.TRACKING
            }
        }
        state = state.copy(
            phase = phase,
            status = status,
            handPresent = present,
            handFullyVisible = fullyVisible,
            collectProgress = collecting,
        )
        return state
    }

    /** True when the status came from classifying a full window, not from a frame-level hint. */
    private fun isVerdict(status: RecognitionStatus): Boolean = when (status) {
        is RecognitionStatus.Confirming,
        is RecognitionStatus.Cooldown,
        is RecognitionStatus.Holding,
        is RecognitionStatus.Fired,
        is RecognitionStatus.NotRecognized,
        is RecognitionStatus.Watching,
        is RecognitionStatus.HandDetected,
        is RecognitionStatus.NoActionMapping,
        is RecognitionStatus.ActionUnavailable,
        is RecognitionStatus.ActionFailed,
        -> true

        else -> false
    }

    /** Turns one gate decision into the next state, performing the action on [GestureGate.Decision.Fire]. */
    private fun apply(
        decision: GestureGate.Decision,
        gestureClass: GestureClass,
        present: Boolean,
        fullyVisible: Boolean,
        nowMs: Long,
    ): RecognitionState {
        // Resolved here, per trigger, so an action the user changed a moment ago
        // is the one that fires — and the name on screen is the one they last
        // typed, not the one the model was trained under.
        val binding = bindings().resolve(gestureClass)
        val name = binding.displayName
        lastActionId = binding.actionId
        var next = state.copy(
            running = true,
            handPresent = present,
            handFullyVisible = fullyVisible,
            collectProgress = 1f,
            topGesture = name,
            confidence = confidenceOf(decision),
            confirmProgress = 0f,
            pipelineP50Ms = latency.percentile(0.50),
            pipelineP95Ms = latency.percentile(0.95),
        )

        when (decision) {
            is GestureGate.Decision.Fire -> {
                // Bookkeeping first. Whatever the action does — or waits to do —
                // the recognition is recorded and cannot be lost to a failure
                // further down.
                firedAny = true
                next = next.copy(
                    recognitions = next.recognitions + 1,
                    lastGesture = name,
                    lastTriggerAtMs = nowMs,
                )
                next = if (binding.countsDown) {
                    // Recognized, and deliberately not acted on yet. The gesture
                    // is the shutter button, and a shutter pressed with your hand
                    // in shot photographs your hand.
                    countdown = Countdown(
                        binding = binding,
                        endsAtMs = nowMs + COUNTDOWN_MS,
                        // Nothing announced yet, so the first frame ticks "3".
                        announced = 0,
                    )
                    // Recognized and accepted; the action itself lands three
                    // seconds later, on a frame the trace does not cover.
                    lastOutcome = RecognitionTrace.Outcomes.COUNTING_DOWN
                    next.copy(
                        phase = RecognitionPhase.COUNTDOWN,
                        status = RecognitionStatus.CountingDown(name, COUNTDOWN_SECONDS),
                    )
                } else {
                    firedUntilMs = nowMs + resultHoldMs
                    perform(binding, next.copy(phase = RecognitionPhase.FIRED), nowMs)
                }
            }

            is GestureGate.Decision.Confirming -> next = next.copy(
                phase = RecognitionPhase.RECOGNIZED,
                confirmProgress = decision.streak.toFloat() / decision.needed,
                status = RecognitionStatus.Confirming(name, decision.streak, decision.needed),
            )

            is GestureGate.Decision.Cooldown -> next = next.copy(
                phase = RecognitionPhase.RECOGNIZED,
                status = RecognitionStatus.Cooldown(name, decision.remainingMs),
            )

            is GestureGate.Decision.Holding -> next = next.copy(
                phase = RecognitionPhase.RECOGNIZED,
                status = RecognitionStatus.Holding(name),
            )

            // A near miss is worth reporting; ordinary movement is not. Anything
            // the model was not close on reads exactly like the no-command class,
            // because to the user it is the same thing: they moved, and nothing
            // was meant by it.
            is GestureGate.Decision.LowConfidence -> next = next.copy(
                phase = RecognitionPhase.TRACKING,
                status = if (!present) {
                    ready(nowMs)
                } else if (decision.deliberate) {
                    // Held for a beat and then allowed to decay back to neutral,
                    // so a missed attempt does not sit on screen accusing the
                    // user through everything they do next.
                    notRecognizedUntilMs = nowMs + NOT_RECOGNIZED_HOLD_MS
                    RecognitionStatus.NotRecognized(decision.confidence, decision.threshold)
                } else {
                    watching(nowMs)
                },
            )

            GestureGate.Decision.Idle -> next = next.copy(
                phase = if (present) RecognitionPhase.TRACKING else RecognitionPhase.WAITING,
                status = if (!present) {
                    ready(nowMs)
                } else if (!fullyVisible) {
                    RecognitionStatus.MoveIntoFrame
                } else {
                    watching(nowMs)
                },
            )
        }

        // A fired result outranks whatever the next window concludes, until it
        // has been on screen long enough to read.
        if (nowMs < firedUntilMs && decision !is GestureGate.Decision.Fire) {
            next = next.copy(phase = RecognitionPhase.FIRED, status = state.status)
        } else if (!present && decision !is GestureGate.Decision.Fire) {
            // With no hand in frame there is nothing for the user to act on,
            // whatever the classifier makes of the trailing window. Without this
            // the display flaps between the gate's verdict on stride frames and
            // "no hand" on every frame in between — unreadable, and it happens
            // for real when a model is over-confident about an empty window.
            next = next.copy(phase = RecognitionPhase.WAITING, status = ready(nowMs))
        }
        state = next
        return state
    }

    /**
     * Runs the bound action and folds its outcome into [next].
     *
     * Shared by the immediate path and the end of a countdown, so a capture that
     * waited three seconds is reported exactly like one that did not — same
     * counter, same wording, same four outcomes. [nowMs] is unused by the sink
     * and present so the two call sites read alike.
     */
    private fun perform(
        binding: GestureBinding,
        next: RecognitionState,
        @Suppress("UNUSED_PARAMETER") nowMs: Long,
    ): RecognitionState {
        val name = binding.displayName
        val outcome = try {
            actions.perform(binding)
        } catch (e: Exception) {
            ActionOutcome.Failed(binding.actionId, e.message ?: e::class.java.simpleName)
        }
        lastActionId = binding.actionId
        lastOutcome = when (outcome) {
            is ActionOutcome.Performed -> RecognitionTrace.Outcomes.PERFORMED
            is ActionOutcome.Unavailable -> RecognitionTrace.Outcomes.UNAVAILABLE
            is ActionOutcome.NoMapping -> RecognitionTrace.Outcomes.NO_MAPPING
            is ActionOutcome.Failed -> RecognitionTrace.Outcomes.FAILED
        }
        return when (outcome) {
            is ActionOutcome.Performed -> next.copy(
                triggers = next.triggers + 1,
                lastAction = outcome.label,
                // outcome.label is what the action *did*, not what it was called
                // — see ActionDispatcher.
                status = RecognitionStatus.Fired(name, outcome.label, next.triggers + 1),
            )

            // Recognized correctly, nothing to act on. The gesture is reported as
            // understood, because it was.
            is ActionOutcome.Unavailable -> next.copy(
                lastAction = outcome.label,
                status = RecognitionStatus.ActionUnavailable(name, outcome.reason),
            )

            is ActionOutcome.NoMapping -> next.copy(
                lastAction = outcome.label,
                status = RecognitionStatus.NoActionMapping(name, outcome.actionId),
            )

            is ActionOutcome.Failed -> next.copy(
                lastAction = outcome.label,
                status = RecognitionStatus.ActionFailed(name, outcome.reason),
            )
        }
    }

    private fun confidenceOf(decision: GestureGate.Decision): Float = when (decision) {
        is GestureGate.Decision.Fire -> decision.confidence
        is GestureGate.Decision.LowConfidence -> decision.confidence
        else -> state.confidence
    }

    private fun fail(message: String): RecognitionState {
        state = state.copy(
            phase = RecognitionPhase.ERROR,
            status = RecognitionStatus.PipelineError(message),
        )
        return state
    }

    companion object {
        const val DEFAULT_RESULT_HOLD_MS = 2200L

        /**
         * How long a photo counts in for.
         *
         * Three seconds is what it takes to drop your arm, look at the lens and
         * stop looking like someone operating a phone. Shorter and the photo
         * still catches the gesture; longer and the user starts wondering
         * whether it worked.
         */
        const val COUNTDOWN_SECONDS = 3
        const val COUNTDOWN_MS = COUNTDOWN_SECONDS * 1000L

        /**
         * How long "Gesture not recognized" stays up before decaying to the
         * resting state. Long enough to read from across a room, short enough
         * that it is gone before the user has finished their next movement.
         */
        const val NOT_RECOGNIZED_HOLD_MS = 1800L

        /**
         * How long "Gesture control ready" stays up after arming completes.
         *
         * One beat, so the transition out of "Getting ready" is something the
         * user sees happen rather than something they infer from the screen
         * having changed while they were looking at their hand.
         */
        const val ARMED_HOLD_MS = 1600L

        /**
         * Below this much of the window collected, a hand in frame is reported as
         * simply present rather than as a gesture being tracked.
         */
        const val HAND_DETECTED_RATIO = 0.2f

        /** A clamp for the hand-absent slot counter — anything past a window is the same. */
        private const val BIG_SLOT_COUNT = 1_000
    }
}
