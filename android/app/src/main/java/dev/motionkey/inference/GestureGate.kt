package dev.motionkey.inference

/**
 * Decides when a stream of per-sequence predictions becomes a real trigger, and
 * — just as importantly — says why it did not.
 *
 * False triggers are the failure mode that kills a live demo, so three guards
 * stack: the winning class must not be the no-command class, it must clear
 * [confidenceThreshold], and it must win [consecutiveHits] sequences in a row.
 *
 * After firing, the gesture is *latched*: inference windows overlap (a new one
 * every stride, each sharing most of its frames with the last), so one
 * performance of a gesture produces several confident windows in a row. Without
 * the latch that is several triggers. The latch clears when a window comes back
 * that is not that gesture — the user lowering their hand, or simply stopping —
 * which is what makes one performance equal exactly one action. [cooldownMs] is
 * a floor on top of that, covering a user who releases and re-performs faster
 * than the app can plausibly act on.
 *
 * Every call returns a [Decision] rather than a bare Boolean, because "confident
 * prediction, no action, no explanation" is the state that makes the app feel
 * broken. The UI renders these directly.
 *
 * Pure logic, no Android dependencies — see `GestureGateTest`.
 */
class GestureGate(
    val confidenceThreshold: Float = DEFAULT_CONFIDENCE,
    val consecutiveHits: Int = DEFAULT_HITS,
    val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    val backgroundIndex: Int = 0,
    /**
     * Where "the user tried a gesture and missed" starts, as opposed to "the user
     * is just moving".
     *
     * Below this the window is treated as ordinary movement and the screen stays
     * neutral. Above it — but below [confidenceThreshold] — the model was close
     * enough that the user almost certainly meant something, and telling them it
     * did not land is useful. Without the split, scratching your face was
     * answered with "Not sure yet", which reads as a failure to fix.
     */
    val attemptConfidence: Float = DEFAULT_ATTEMPT_CONFIDENCE,
    /**
     * How many consecutive near-miss windows on the *same* class it takes before
     * the user is told a gesture was not recognized.
     *
     * One window is not an attempt. Windows overlap and arrive every ~333 ms, so
     * ordinary movement clips [attemptConfidence] on a single window regularly —
     * and answering that with "Gesture not recognized" is the app telling someone
     * who scratched their face that they got it wrong. A real attempt holds a
     * shape long enough to span more than one window; a stray movement does not.
     */
    val attemptHits: Int = DEFAULT_ATTEMPT_HITS,
) {

    /** What the gate did with one prediction, and why. */
    sealed interface Decision {

        /** The class this decision is about, or [NO_LABEL] when there is none. */
        val label: Int

        /** Fire the action, exactly once. */
        data class Fire(override val label: Int, val confidence: Float) : Decision

        /** The no-command class won: the user is not asking for anything. */
        data object Idle : Decision {
            override val label: Int get() = NO_LABEL
        }

        /**
         * A gesture is winning, but not clearly enough to act on.
         *
         * [deliberate] separates "you tried something and it did not land" from
         * "you moved and nothing was meant by it". Only the first is worth
         * telling the user about; the second is what ordinary movement looks
         * like, and answering it with a failure message makes the app feel like
         * it is criticising the user for existing.
         */
        data class LowConfidence(
            override val label: Int,
            val confidence: Float,
            val threshold: Float,
            val deliberate: Boolean,
        ) : Decision

        /** Confident, still collecting the streak that proves it was not a blip. */
        data class Confirming(
            override val label: Int,
            val streak: Int,
            val needed: Int,
        ) : Decision

        /** Confirmed, but too soon after the last trigger. */
        data class Cooldown(override val label: Int, val remainingMs: Long) : Decision

        /** Already fired for this performance; waiting for the user to stop holding it. */
        data class Holding(override val label: Int) : Decision
    }

    private var lastLabel = NO_LABEL
    private var hitCount = 0
    private var latchedLabel = NO_LABEL
    private var lastTriggerMs = Long.MIN_VALUE / 2

    /** Consecutive near-miss windows on [nearMissLabel]. */
    private var nearMissCount = 0
    private var nearMissLabel = NO_LABEL

    /** Streak of consecutive confident hits for the current candidate. */
    val streak: Int get() = hitCount

    /** The gesture that fired and is still being held, or [NO_LABEL]. */
    val latched: Int get() = latchedLabel

    /**
     * Feeds one prediction. Returns [Decision.Fire] exactly on the windows where
     * the gesture should fire, and otherwise the reason it did not.
     */
    fun offer(label: Int, confidence: Float, nowMs: Long): Decision {
        val isCandidate = label != backgroundIndex && confidence >= confidenceThreshold
        if (!isCandidate) {
            hitCount = 0
            lastLabel = NO_LABEL
            // Anything that is not a confident gesture counts as the user
            // releasing: the latched gesture is over and may fire again.
            latchedLabel = NO_LABEL
            if (label == backgroundIndex) {
                // The no-command class winning is the clearest evidence there is
                // that nothing was being attempted.
                nearMissCount = 0
                nearMissLabel = NO_LABEL
                return Decision.Idle
            }
            val near = confidence >= attemptConfidence
            if (near && label == nearMissLabel) {
                nearMissCount++
            } else if (near) {
                nearMissLabel = label
                nearMissCount = 1
            } else {
                nearMissCount = 0
                nearMissLabel = NO_LABEL
            }
            return Decision.LowConfidence(
                label = label,
                confidence = confidence,
                threshold = confidenceThreshold,
                // Sustained, not merely close: one window over the line is what
                // ordinary movement looks like.
                deliberate = near && nearMissCount >= attemptHits,
            )
        }
        // A confident window ends any near miss that was building.
        nearMissCount = 0
        nearMissLabel = NO_LABEL

        // Still holding the gesture that just fired — one performance, one action.
        if (label == latchedLabel) return Decision.Holding(label)
        // A different gesture releases the latch and starts its own streak.
        latchedLabel = NO_LABEL

        hitCount = if (label == lastLabel) hitCount + 1 else 1
        lastLabel = label
        if (hitCount < consecutiveHits) {
            return Decision.Confirming(label, hitCount, consecutiveHits)
        }

        val sinceTrigger = nowMs - lastTriggerMs
        if (sinceTrigger < cooldownMs) {
            return Decision.Cooldown(label, cooldownMs - sinceTrigger)
        }

        lastTriggerMs = nowMs
        latchedLabel = label
        hitCount = 0
        lastLabel = NO_LABEL
        return Decision.Fire(label, confidence)
    }

    fun reset() {
        lastLabel = NO_LABEL
        hitCount = 0
        latchedLabel = NO_LABEL
        lastTriggerMs = Long.MIN_VALUE / 2
        nearMissCount = 0
        nearMissLabel = NO_LABEL
    }

    companion object {
        const val DEFAULT_CONFIDENCE = 0.85f
        const val DEFAULT_HITS = 2
        const val DEFAULT_COOLDOWN_MS = 1500L

        /**
         * Where "the user tried and missed" starts.
         *
         * Raised from 0.60 after watching real sessions: at 0.60 a four-class
         * model clears the line often enough on ordinary movement that "Gesture
         * not recognized" was the most common thing on the screen. Paired with
         * [DEFAULT_ATTEMPT_HITS], the message now needs the model to be close
         * *and* to stay close. It only ever changes wording, never whether
         * anything fires.
         */
        const val DEFAULT_ATTEMPT_CONFIDENCE = 0.70f

        /** Two overlapping windows — about two thirds of a second of the same near miss. */
        const val DEFAULT_ATTEMPT_HITS = 2

        const val NO_LABEL = -1
    }
}
