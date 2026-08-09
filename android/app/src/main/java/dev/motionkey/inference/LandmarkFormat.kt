package dev.motionkey.inference

/**
 * The one definition of a landmark frame, shared by capture, recording, and
 * inference — and mirrored by `trainer/motionkey_trainer/data.py`.
 *
 * A frame is [CHANNELS] floats: a presence flag followed by the 21 MediaPipe
 * hand landmarks as (x, y, z). Coordinates are image-relative (0..1 across the
 * frame) with x already multiplied by the frame aspect ratio, so one unit means
 * the same distance horizontally and vertically. Frames where no hand was
 * detected are all zeros.
 *
 * Keep [CSV_HEADER] byte-identical to `data.CSV_HEADER` on the trainer side:
 * the server hands these files straight to the trainer.
 */
object LandmarkFormat {

    const val NUM_LANDMARKS = 21
    const val NUM_COORDS = 3
    const val PRESENT_CHANNEL = 0
    const val CHANNELS = 1 + NUM_LANDMARKS * NUM_COORDS
    const val WRIST = 0

    /** Channel index of coordinate [coord] (0=x, 1=y, 2=z) of landmark [landmark]. */
    fun channel(landmark: Int, coord: Int): Int = 1 + landmark * NUM_COORDS + coord

    /** True when this frame has a hand in it at all. */
    fun isPresent(frame: FloatArray): Boolean = frame[PRESENT_CHANNEL] >= 0.5f

    /**
     * True when every landmark sits inside the frame.
     *
     * MediaPipe keeps predicting landmarks for a hand running off the edge of
     * the image, extrapolating past 0..1 — so "a hand was detected" and "the
     * whole hand is visible" are different questions, and a half-visible hand
     * produces a landmark set the model was never trained on. Telling the user
     * to move into frame is far more useful than a low-confidence score.
     *
     * [aspect] is the frame's width/height; x channels are pre-multiplied by it
     * (see the class docs), so the x bound is 0..aspect.
     */
    fun isFullyVisible(frame: FloatArray, aspect: Float, margin: Float = 0.02f): Boolean {
        if (!isPresent(frame)) return false
        val maxX = aspect - margin
        for (l in 0 until NUM_LANDMARKS) {
            val c = channel(l, 0)
            if (frame[c] < margin || frame[c] > maxX) return false
            if (frame[c + 1] < margin || frame[c + 1] > 1f - margin) return false
        }
        return true
    }

    val CSV_HEADER: String = buildString {
        append("t,present")
        for (i in 0 until NUM_LANDMARKS) {
            for (axis in listOf("x", "y", "z")) append(",$axis$i")
        }
    }

    /** MediaPipe's hand skeleton, for drawing the overlay. */
    val CONNECTIONS: List<Pair<Int, Int>> = listOf(
        0 to 1, 1 to 2, 2 to 3, 3 to 4, // thumb
        0 to 5, 5 to 6, 6 to 7, 7 to 8, // index
        5 to 9, 9 to 10, 10 to 11, 11 to 12, // middle
        9 to 13, 13 to 14, 14 to 15, 15 to 16, // ring
        13 to 17, 17 to 18, 18 to 19, 19 to 20, // pinky
        0 to 17, // palm
    )
}
