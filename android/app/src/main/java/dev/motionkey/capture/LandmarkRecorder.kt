package dev.motionkey.capture

import dev.motionkey.inference.LandmarkFormat
import java.io.File
import java.util.Locale

/**
 * Records landmark frames into the CSV the trainer reads:
 * `t,present,x0,y0,z0,...,x20,y20,z20`, t in seconds from the first frame.
 *
 * Frames where no hand was detected are written as a zero row with
 * `present=0` rather than skipped — the gap itself is signal for the background
 * class, and the trainer resamples onto a uniform grid anyway.
 *
 * Frames arrive on the camera analysis thread while start/stop come from the
 * UI, so the methods are synchronized. No Android dependencies, so
 * `LandmarkRecorderTest` can check the format against the trainer's on the JVM.
 */
class LandmarkRecorder : ClipRecorder {

    private var rows: StringBuilder? = null
    private var startMs = 0L
    private var lastMs = 0L
    private var lastWristX = 0f
    private var lastWristY = 0f
    private var hadWrist = false
    private var minWristX = Float.MAX_VALUE
    private var maxWristX = -Float.MAX_VALUE
    private var minWristY = Float.MAX_VALUE
    private var maxWristY = -Float.MAX_VALUE
    private var stepTotal = 0f
    private var steps = 0

    @Volatile
    private var count = 0

    @Volatile
    private var present = 0

    @Volatile
    private var fullyVisible = 0

    override val isRecording: Boolean get() = rows != null

    /** Frames captured in the current (or just-finished) recording. */
    val frameCount: Int get() = count

    /** How many of those frames actually had a hand in them. */
    val presentFrames: Int get() = present

    @Synchronized
    override fun start() {
        check(rows == null) { "already recording" }
        rows = StringBuilder(LandmarkFormat.CSV_HEADER).append('\n')
        startMs = 0L
        lastMs = 0L
        count = 0
        present = 0
        fullyVisible = 0
        hadWrist = false
        minWristX = Float.MAX_VALUE
        maxWristX = -Float.MAX_VALUE
        minWristY = Float.MAX_VALUE
        maxWristY = -Float.MAX_VALUE
        stepTotal = 0f
        steps = 0
    }

    /**
     * Appends one frame. Ignored when not recording.
     *
     * [aspect] is the frame's width/height, needed to tell "a hand was detected"
     * from "the whole hand was in shot" — the two produce very different training
     * data, and only the clip's own capture knows which it got.
     */
    @Synchronized
    fun onFrame(frame: FloatArray, aspect: Float, timestampMs: Long) {
        val sink = rows ?: return
        require(frame.size >= LandmarkFormat.CHANNELS) { "frame too small: ${frame.size}" }
        if (count == 0) startMs = timestampMs
        lastMs = timestampMs
        sink.append(format((timestampMs - startMs) / 1000.0))
        for (c in 0 until LandmarkFormat.CHANNELS) {
            sink.append(',').append(format(frame[c].toDouble()))
        }
        sink.append('\n')
        count++
        if (LandmarkFormat.isPresent(frame)) {
            present++
            if (LandmarkFormat.isFullyVisible(frame, aspect)) fullyVisible++
            trackWrist(frame)
        } else {
            // A gap breaks the motion chain: the jump from before the gap to after
            // it is not movement the user made.
            hadWrist = false
        }
    }

    private fun trackWrist(frame: FloatArray) {
        val c = LandmarkFormat.channel(LandmarkFormat.WRIST, 0)
        val x = frame[c]
        val y = frame[c + 1]
        if (x < minWristX) minWristX = x
        if (x > maxWristX) maxWristX = x
        if (y < minWristY) minWristY = y
        if (y > maxWristY) maxWristY = y
        if (hadWrist) {
            val dx = x - lastWristX
            val dy = y - lastWristY
            stepTotal += kotlin.math.sqrt(dx * dx + dy * dy)
            steps++
        }
        lastWristX = x
        lastWristY = y
        hadWrist = true
    }

    /**
     * What the clip just captured contained — the input to [ClipCheck], and the
     * only place these numbers are measured, so the verdict cannot disagree with
     * the file that was written.
     */
    @Synchronized
    override fun stats(): ClipStats {
        if (count == 0) return ClipStats.EMPTY
        val travel = if (present == 0) {
            0f
        } else {
            maxOf(maxWristX - minWristX, maxWristY - minWristY)
        }
        return ClipStats(
            frames = count,
            framesWithHand = present,
            fullyVisibleFrames = fullyVisible,
            wristTravel = travel,
            meanWristStep = if (steps == 0) 0f else stepTotal / steps,
            durationMs = lastMs - startMs,
        )
    }

    /** Stops recording and writes the demo to [outFile]. Returns the frame count. */
    @Synchronized
    override fun stop(outFile: File): Int {
        val data = rows ?: error("not recording")
        rows = null
        outFile.parentFile?.mkdirs()
        outFile.writeText(data.toString())
        return count
    }

    /** Throws away an in-progress recording. */
    @Synchronized
    override fun discard() {
        rows = null
        count = 0
        present = 0
        fullyVisible = 0
    }

    private fun format(value: Double): String = String.format(Locale.US, "%.6f", value)
}
