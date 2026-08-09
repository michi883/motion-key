package dev.motionkey.capture

import java.io.File

/**
 * The recording side of a guided session, as [CaptureDriver] needs it.
 *
 * A seam, not an abstraction for its own sake: the driver's job is timing and
 * bookkeeping — count in, capture, judge, advance — and proving that it deletes a
 * rejected clip, keeps an accepted one, and never leaves a half-written file
 * behind should not require a camera. `LandmarkRecorder` is the real one;
 * `CaptureDriverTest` supplies a fake that returns whatever clip statistics the
 * case under test needs.
 */
interface ClipRecorder {

    val isRecording: Boolean

    fun start()

    /** Stops and writes the clip to [outFile]. Returns the frame count. */
    fun stop(outFile: File): Int

    /** Throws away an in-progress recording without writing anything. */
    fun discard()

    /** What the clip just captured contained. */
    fun stats(): ClipStats
}
