package dev.motionkey.capture

import dev.motionkey.inference.LandmarkFormat
import kotlin.math.max

/**
 * What to tell the user *before* the shutter, in the order that fixes their shot
 * fastest.
 *
 * Advice, not a gate: the countdown runs regardless, because a user who is about
 * to perform a gesture is *not* holding their hand up during "get ready", and
 * blocking capture on framing would deadlock exactly the honest case. What it
 * buys is that "move closer" arrives while there is still something to fix,
 * instead of as a rejection three seconds later. [ready] is what the UI colours
 * green.
 */
enum class FramingAdvice(val message: String, val ready: Boolean) {
    TOO_DARK("Lighting is too low", false),
    NO_HAND("No hand detected", false),
    PARTIAL("Keep your whole hand in frame", false),
    TOO_FAR("Move closer", false),
    TOO_CLOSE("Move farther back", false),
    READY("Ready to record", true),

    /** Everyday-movement clips: an empty frame is exactly what we are after. */
    READY_NO_HAND("Ready — an empty frame is fine", true),
    ;

    /**
     * The same advice with the reason attached, for the panel under the camera.
     * [message] is kept short because it is drawn *over* the preview, and a
     * two-line chip covers the thing the user is trying to look at.
     */
    val detail: String
        get() = when (this) {
            TOO_DARK -> "The camera cannot make out a hand this dark. Turn a light on."
            NO_HAND -> "Hold your hand up where the camera can see it."
            PARTIAL -> "Part of your hand is outside the frame — move back or centre it."
            TOO_FAR -> "Your hand is too small in the frame to read. Step closer."
            TOO_CLOSE -> "Your hand fills the frame. Step back a little."
            READY -> "Framing looks good."
            READY_NO_HAND -> "An empty frame is exactly what this class needs."
        }
}

/**
 * Live framing guidance from one landmark frame.
 *
 * Everything here is derived from data the pipeline already has — the landmarks
 * and a cheap frame-brightness estimate — so the guidance costs nothing on top
 * of detection and cannot disagree with what the model will actually see.
 *
 * Pure: no Android imports, covered by `FramingCheckTest`.
 */
object FramingCheck {

    /**
     * Hand span, as a fraction of frame height, that reads as "across the room
     * but usable". Below [MIN_SPAN] the landmarks are mostly quantization noise;
     * above [MAX_SPAN] the hand is close enough that it keeps leaving the frame.
     * Both are deliberately generous — this advises, it does not police.
     */
    const val MIN_SPAN = 0.10f
    const val MAX_SPAN = 0.80f

    /** Mean frame brightness (0..1) below which MediaPipe stops finding hands. */
    const val MIN_LUMA = 0.16f

    /**
     * [luma] is the mean brightness of the frame, or a negative number when the
     * caller has no estimate (then the darkness check is skipped).
     *
     * [allowNoHand] is set for everyday-movement clips, where "no hand in frame"
     * is a valid thing to record rather than a problem to fix.
     */
    fun evaluate(
        frame: FloatArray,
        aspect: Float,
        luma: Float = -1f,
        allowNoHand: Boolean = false,
    ): FramingAdvice {
        val present = LandmarkFormat.isPresent(frame)
        if (!present) {
            // Darkness explains a missing hand; report the cause, not the symptom.
            if (luma in 0f..MIN_LUMA) return FramingAdvice.TOO_DARK
            return if (allowNoHand) FramingAdvice.READY_NO_HAND else FramingAdvice.NO_HAND
        }
        if (!LandmarkFormat.isFullyVisible(frame, aspect)) return FramingAdvice.PARTIAL
        val span = handSpan(frame)
        if (span < MIN_SPAN) return FramingAdvice.TOO_FAR
        if (span > MAX_SPAN) return FramingAdvice.TOO_CLOSE
        return FramingAdvice.READY
    }

    /**
     * The hand's larger bounding-box side, as a fraction of frame height.
     *
     * x is pre-multiplied by the aspect ratio (see [LandmarkFormat]), so both
     * axes are already in the same units and the two sides are comparable.
     */
    fun handSpan(frame: FloatArray): Float {
        if (!LandmarkFormat.isPresent(frame)) return 0f
        var minX = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (l in 0 until LandmarkFormat.NUM_LANDMARKS) {
            val c = LandmarkFormat.channel(l, 0)
            val x = frame[c]
            val y = frame[c + 1]
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        return max(maxX - minX, maxY - minY)
    }
}
