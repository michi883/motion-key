package dev.motionkey.capture

/**
 * What one recorded clip actually contained, measured while it was being written.
 *
 * [wristTravel] is how far the wrist ranged over the clip and [meanWristStep]
 * its average movement between consecutive frames, both in the same normalized
 * units as the landmarks. Together they separate "the user performed something"
 * from "the tracker locked onto a motionless hand".
 */
data class ClipStats(
    val frames: Int,
    val framesWithHand: Int,
    val fullyVisibleFrames: Int,
    val wristTravel: Float,
    val meanWristStep: Float,
    val durationMs: Long,
) {
    /** Roughly how long a hand was actually in shot. */
    val handMillis: Long
        get() = if (frames == 0) 0L else durationMs * framesWithHand / frames

    val handRatio: Float
        get() = if (frames == 0) 0f else framesWithHand.toFloat() / frames

    /** Of the frames that had a hand, how many had *all* of it. */
    val fullyVisibleRatio: Float
        get() = if (framesWithHand == 0) 0f else fullyVisibleFrames.toFloat() / framesWithHand

    companion object {
        val EMPTY = ClipStats(0, 0, 0, 0f, 0f, 0L)
    }
}

/**
 * The verdict on a finished clip: one headline and, when something went wrong,
 * **one instruction**.
 *
 * The first version reported measurements — "saved 37 frames (30 with a hand)" —
 * which told the user nothing they could act on. The second replaced them with a
 * specific cause in the headline and kept the measurements in the detail: "Retry:
 * hand left the frame" over "A hand was visible in only 43% of the clip. Stay in
 * shot from the countdown until the bar finishes." That is still a percentage and
 * two sentences, read by someone who is standing three metres away preparing to
 * perform the gesture again.
 *
 * So now the headline is always **Try again** and the detail is the single thing
 * to do differently. The percentages are gone rather than relocated: they were
 * only ever a way of justifying the verdict, and the verdict is not in dispute.
 */
sealed interface ClipVerdict {

    val accepted: Boolean

    /** Headline, shown large. */
    val headline: String

    /** What to do differently. Empty when the clip was kept — a saved clip needs no reason. */
    val detail: String

    data object Accepted : ClipVerdict {
        override val accepted = true
        override val headline = "Saved"
        override val detail = ""
    }

    /** Rejected. [detail] is one short instruction, never a measurement. */
    data class Retry(val instruction: String) : ClipVerdict {
        override val accepted = false
        override val headline = HEADLINE
        override val detail = instruction
    }

    companion object {
        /**
         * Every rejection reads the same at the top, because the difference
         * between rejections is the fix, not the fact.
         */
        const val HEADLINE = "Try again"
    }
}

/**
 * Judges a finished clip.
 *
 * Everyday-movement clips are judged far more loosely on purpose: a hand out of
 * frame, a hand resting still, a half-visible hand reaching for something are
 * all *exactly* what that class is supposed to contain. Only a clip with no
 * frames at all is useless there.
 *
 * Pure, so `ClipCheckTest` pins every branch on the JVM.
 */
object ClipCheck {

    /** A clip needs about this much hand in it to be worth training on. */
    const val MIN_HAND_MILLIS = 1000L

    /** At least half the clip should have a hand, or the user was out of shot. */
    const val MIN_HAND_RATIO = 0.5f

    /** Of the frames with a hand, this share must have the *whole* hand. */
    const val MIN_FULLY_VISIBLE_RATIO = 0.5f

    /**
     * Below both of these the wrist did not move at all — which a live hand
     * cannot manage. It means the tracker was stuck or the user did not perform
     * anything, and the clip would teach the model a frozen frame.
     *
     * Deliberately near zero: a user is free to invent a gesture that is a
     * *held pose*, and that must not be rejected. Real held poses still drift by
     * far more than this.
     */
    const val FROZEN_TRAVEL = 0.01f
    const val FROZEN_STEP = 0.0015f

    /** The instructions, one per way a clip can fail. Short enough to read at a glance. */
    const val NO_FRAMES = "The camera sent nothing. Check the preview."
    const val LEFT_FRAME = "Stay in shot for the whole clip."
    const val TOO_BRIEF = "Keep your hand up for longer."
    const val PARTLY_OUT = "Keep your whole hand in frame."
    const val NO_MOVEMENT = "Make the movement more distinct."

    fun judge(stats: ClipStats, everyday: Boolean): ClipVerdict {
        if (stats.frames == 0) return ClipVerdict.Retry(NO_FRAMES)
        if (everyday) return ClipVerdict.Accepted

        if (stats.handRatio < MIN_HAND_RATIO) return ClipVerdict.Retry(LEFT_FRAME)
        if (stats.handMillis < MIN_HAND_MILLIS) return ClipVerdict.Retry(TOO_BRIEF)
        if (stats.fullyVisibleRatio < MIN_FULLY_VISIBLE_RATIO) return ClipVerdict.Retry(PARTLY_OUT)
        if (stats.wristTravel < FROZEN_TRAVEL && stats.meanWristStep < FROZEN_STEP) {
            return ClipVerdict.Retry(NO_MOVEMENT)
        }
        return ClipVerdict.Accepted
    }
}
