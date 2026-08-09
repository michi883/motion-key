package dev.motionkey.inference

/**
 * One line of evidence per recognition attempt.
 *
 * A recognition attempt is one *inference window* — not one camera frame. The
 * pipeline classifies once per stride (~333 ms), and everything that decides
 * whether an action fires is decided there, so that is the unit worth recording.
 *
 * ## Why this exists
 *
 * Until now a gesture that failed to fire left no evidence behind. The Use
 * screen says *why* in words the user can act on ("Gesture not recognized"), and
 * the Diagnostics panel shows the current confidence, but neither is a record:
 * by the time you have walked back to the phone the state has moved on, and a
 * session of thirty attempts leaves thirty overwritten screens. Tuning the gate
 * against real false-trigger rates — the outstanding milestone — needs the
 * attempts written down, including the ones nobody was watching.
 *
 * The failure this is aimed at is the ambiguous one: a gesture did not fire, and
 * *nothing distinguishes* the classifier having scored it at 0.4 from the gate
 * having held it back on a latch. Those two have opposite fixes. Every field
 * here exists to separate them, which is why [decision] and [reason] are
 * recorded alongside the full [top] distribution rather than instead of it.
 *
 * Pure Kotlin, no Android imports: the same record is produced by the device,
 * by `GesturePipelineTest` on the JVM, and — via [toJson] — by the trainer's
 * `evaluate.py`, which is what makes a Python-vs-Android prediction diff
 * possible at all.
 */
data class RecognitionTrace(
    /** 0-based index of this inference window within the session. */
    val window: Long,
    /** The clock the gate's cooldown runs on, so traces line up with triggers. */
    val timestampMs: Long,
    /** False while [GestureArming]'s neutral sequence is still being waited for. */
    val armed: Boolean,
    /** Scored classes, highest first, truncated to [TOP_N]. */
    val top: List<ScoredClass>,
    /** What the gate did, as a stable token — see [Decisions]. */
    val decision: String,
    /** Why it was not a trigger. Empty when it was. */
    val reason: String,
    /** Frames in the classified window that had a hand in them. */
    val handFrames: Int,
    /** Frames in the window, i.e. the model's sequence length. */
    val windowFrames: Int,
    /** True when the whole window was empty and the no-command class was substituted. */
    val emptyWindow: Boolean,
    /** Whether the *current* frame had every landmark inside the image. */
    val fullyVisible: Boolean,
    /** Camera + MediaPipe + classifier, end to end. */
    val latencyMs: Double,
    /** The action this class currently resolves to, or null when nothing is bound. */
    val actionId: String? = null,
    /** What dispatch did — see [Outcomes]. Null when nothing was dispatched. */
    val outcome: String? = null,
    /**
     * The class this window is *known* to belong to.
     *
     * Only ever set when replaying a labelled evaluation recording. Null in a
     * live session, because live there is no ground truth — which is exactly why
     * a recorded evaluation set is the only way to get a confusion matrix.
     */
    val expected: String? = null,
) {

    /** One class and what the model scored it. */
    data class ScoredClass(val index: Int, val name: String, val confidence: Float)

    val winner: ScoredClass? get() = top.firstOrNull()

    /** How much clearer the winner was than the runner-up — a near tie is worth seeing. */
    val margin: Float
        get() = if (top.size < 2) top.firstOrNull()?.confidence ?: 0f
        else top[0].confidence - top[1].confidence

    /** Null when there is no ground truth to compare against. */
    val correct: Boolean? get() = expected?.let { winner?.name == it }

    /** Share of the window that actually had a hand in it. */
    val handRatio: Float
        get() = if (windowFrames == 0) 0f else handFrames.toFloat() / windowFrames

    /**
     * Whether the *classifier* got this window right but something downstream
     * stopped it, as opposed to the classifier itself being wrong.
     *
     * This is the attribution the whole record exists to make. Null without
     * ground truth.
     */
    val failure: String?
        get() = when {
            expected == null -> null
            decision == Decisions.FIRE && correct == true -> null
            expected == ModelMetadata.NO_COMMAND_NAME ->
                if (decision == Decisions.FIRE) Failures.FALSE_TRIGGER else null
            correct == false -> Failures.CLASSIFIER
            decision == Decisions.FIRE -> null
            else -> Failures.GATE
        }

    /** One human-readable line, for logcat. */
    fun toLogLine(): String = buildString {
        append("w=").append(window)
        append(" armed=").append(if (armed) 1 else 0)
        append(" top=")
        top.joinTo(this, ",") { "${it.name}:${fixed(it.confidence)}" }
        append(" margin=").append(fixed(margin))
        append(" decision=").append(decision)
        if (reason.isNotEmpty()) append(" reason=").append(reason)
        append(" hand=").append(handFrames).append('/').append(windowFrames)
        if (emptyWindow) append(" empty=1")
        if (!fullyVisible) append(" clipped=1")
        append(" lat=").append(fixed(latencyMs.toFloat()))
        actionId?.let { append(" action=").append(it) }
        outcome?.let { append(" outcome=").append(it) }
        expected?.let {
            append(" expected=").append(it)
            append(" correct=").append(if (correct == true) 1 else 0)
        }
        failure?.let { append(" failure=").append(it) }
    }

    /**
     * One JSON object, one line.
     *
     * The schema is shared with `motionkey_trainer.evaluate`, which emits the
     * same keys for the same windows — that is what lets the two be diffed
     * window for window. Keep the two in step; `RecognitionTraceTest` pins the
     * key set.
     */
    fun toJson(): String = buildString {
        append('{')
        append("\"window\":").append(window)
        append(",\"t\":").append(timestampMs)
        append(",\"armed\":").append(armed)
        append(",\"top\":[")
        top.forEachIndexed { i, s ->
            if (i > 0) append(',')
            append("{\"c\":").append(quote(s.name))
            append(",\"i\":").append(s.index)
            append(",\"p\":").append(fixed(s.confidence)).append('}')
        }
        append(']')
        append(",\"decision\":").append(quote(decision))
        append(",\"reason\":").append(quote(reason))
        append(",\"hand_frames\":").append(handFrames)
        append(",\"window_frames\":").append(windowFrames)
        append(",\"empty\":").append(emptyWindow)
        append(",\"fully_visible\":").append(fullyVisible)
        append(",\"latency_ms\":").append(fixed(latencyMs.toFloat()))
        append(",\"action\":").append(actionId?.let { quote(it) } ?: "null")
        append(",\"outcome\":").append(outcome?.let { quote(it) } ?: "null")
        append(",\"expected\":").append(expected?.let { quote(it) } ?: "null")
        append(",\"correct\":").append(correct?.toString() ?: "null")
        append(",\"failure\":").append(failure?.let { quote(it) } ?: "null")
        append('}')
    }

    private fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }

    companion object {
        /** How many classes to record per window. Three is enough to see a near tie. */
        const val TOP_N = 3

        /**
         * Fixed 4dp, locale-independent.
         *
         * Not `String.format`: on a device with a comma decimal separator that
         * writes `0,93`, which is neither valid JSON nor parseable by the Python
         * side — and it would only show up on someone else's phone.
         */
        fun fixed(v: Float): String {
            if (v.isNaN()) return "0.0000"
            if (v.isInfinite()) return if (v > 0) "9999.0000" else "-9999.0000"
            val neg = v < 0
            val scaled = kotlin.math.round(kotlin.math.abs(v).toDouble() * 10_000).toLong()
            val whole = scaled / 10_000
            val frac = scaled % 10_000
            return buildString {
                if (neg && scaled != 0L) append('-')
                append(whole).append('.')
                val f = frac.toString()
                repeat(4 - f.length) { append('0') }
                append(f)
            }
        }
    }

    /** Stable tokens for what the gate did. Never shown to the user. */
    object Decisions {
        const val FIRE = "FIRE"
        const val CONFIRMING = "CONFIRMING"
        const val COOLDOWN = "COOLDOWN"
        const val HOLDING = "HOLDING"
        const val LOW_CONFIDENCE = "LOW_CONFIDENCE"
        const val IDLE = "IDLE"

        /** The gate was never offered this window: arming had not completed. */
        const val ARMING = "ARMING"
    }

    /** Stable tokens for why a window did not fire. */
    object Reasons {
        const val NOT_ARMED = "not_armed"
        const val NO_COMMAND_CLASS = "no_command_class"
        const val EMPTY_WINDOW = "empty_window"
        const val BELOW_THRESHOLD = "below_threshold"
        const val AWAITING_STREAK = "awaiting_streak"
        const val IN_COOLDOWN = "in_cooldown"
        const val STILL_HELD = "still_held"
    }

    /** Stable tokens for what dispatch did. */
    object Outcomes {
        const val PERFORMED = "PERFORMED"
        const val UNAVAILABLE = "UNAVAILABLE"
        const val NO_MAPPING = "NO_MAPPING"
        const val FAILED = "FAILED"

        /** Recognized, but the action is waiting out a photo countdown. */
        const val COUNTING_DOWN = "COUNTING_DOWN"
    }

    /** Stable tokens for where a labelled window went wrong. */
    object Failures {
        /** The model scored the wrong class highest. Fix the model or the data. */
        const val CLASSIFIER = "classifier"

        /** The model was right and the gate still refused. Fix the gate. */
        const val GATE = "gate"

        /** Everyday movement fired an action. The failure that kills a demo. */
        const val FALSE_TRIGGER = "false_trigger"
    }
}

/**
 * Where traces go.
 *
 * Injected, and a no-op by default, so [GesturePipeline] keeps knowing nothing
 * about logging and the hot path pays nothing when no one is listening.
 */
fun interface TraceSink {

    fun onWindow(trace: RecognitionTrace)

    companion object {
        /**
         * The sink that discards everything.
         *
         * Identity-compared by the pipeline so that with no sink installed the
         * per-window top-N list is never even built.
         */
        val NONE = TraceSink { }
    }
}
