package dev.motionkey.capture

import dev.motionkey.inference.LandmarkFormat
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The recorder's output is the trainer's input, so the CSV contract is the test.
 * The header here must stay byte-identical to `data.CSV_HEADER` in the trainer.
 */
class LandmarkRecorderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun frame(present: Boolean, seed: Float = 0f): FloatArray {
        val f = FloatArray(LandmarkFormat.CHANNELS)
        if (!present) return f
        f[LandmarkFormat.PRESENT_CHANNEL] = 1f
        for (l in 0 until LandmarkFormat.NUM_LANDMARKS) {
            val c = LandmarkFormat.channel(l, 0)
            f[c] = seed + 0.01f * l
            f[c + 1] = seed + 0.02f * l
            f[c + 2] = 0.001f * l
        }
        return f
    }

    @Test
    fun `header matches the trainer's column contract`() {
        // Mirrors trainer/motionkey_trainer/data.py CSV_HEADER.
        val expected = buildString {
            append("t,present")
            for (i in 0 until 21) append(",x$i,y$i,z$i")
        }
        assertEquals(expected, LandmarkFormat.CSV_HEADER)
        assertEquals(65, LandmarkFormat.CSV_HEADER.split(",").size)
    }

    @Test
    fun `writes a header plus one row per frame`() {
        val recorder = LandmarkRecorder()
        recorder.start()
        recorder.onFrame(frame(true, 0.1f), ASPECT, 1_000L)
        recorder.onFrame(frame(false), ASPECT, 1_066L)
        recorder.onFrame(frame(true, 0.3f), ASPECT, 1_133L)
        val file = File(temp.root, "demo_000.csv")
        assertEquals(3, recorder.stop(file))

        val lines = file.readLines()
        assertEquals(LandmarkFormat.CSV_HEADER, lines[0])
        assertEquals(4, lines.size)
        for (line in lines.drop(1)) {
            assertEquals(LandmarkFormat.CHANNELS + 1, line.split(",").size)
        }
    }

    @Test
    fun `timestamps are seconds from the first frame`() {
        val recorder = LandmarkRecorder()
        recorder.start()
        recorder.onFrame(frame(true), ASPECT, 5_000L)
        recorder.onFrame(frame(true), ASPECT, 5_100L)
        val file = File(temp.root, "demo.csv")
        recorder.stop(file)
        val times = file.readLines().drop(1).map { it.substringBefore(',').toDouble() }
        assertEquals(0.0, times[0], 1e-9)
        assertEquals(0.1, times[1], 1e-9)
    }

    @Test
    fun `records absent frames as zero rows`() {
        val recorder = LandmarkRecorder()
        recorder.start()
        recorder.onFrame(frame(false), ASPECT, 0L)
        val file = File(temp.root, "demo.csv")
        recorder.stop(file)
        val cells = file.readLines()[1].split(",")
        // t + 64 channels, all zero — a dropped detection is signal, not a gap.
        assertTrue(cells.drop(1).all { it.toFloat() == 0f })
    }

    @Test
    fun `counts frames that actually contained a hand`() {
        val recorder = LandmarkRecorder()
        recorder.start()
        recorder.onFrame(frame(true), ASPECT, 0L)
        recorder.onFrame(frame(false), ASPECT, 66L)
        recorder.onFrame(frame(true), ASPECT, 133L)
        assertEquals(3, recorder.frameCount)
        assertEquals(2, recorder.presentFrames)
        recorder.stop(File(temp.root, "demo.csv"))
    }

    @Test
    fun `ignores frames when not recording`() {
        val recorder = LandmarkRecorder()
        assertFalse(recorder.isRecording)
        recorder.onFrame(frame(true), ASPECT, 0L)
        assertEquals(0, recorder.frameCount)
    }

    @Test
    fun `discard throws the recording away`() {
        val recorder = LandmarkRecorder()
        recorder.start()
        recorder.onFrame(frame(true), ASPECT, 0L)
        recorder.discard()
        assertFalse(recorder.isRecording)
        assertEquals(0, recorder.frameCount)
    }

    @Test
    fun `creates the gesture directory on stop`() {
        val recorder = LandmarkRecorder()
        recorder.start()
        recorder.onFrame(frame(true), ASPECT, 0L)
        val file = File(File(temp.root, "demos/whatever_the_user_called_it"), "demo_000.csv")
        recorder.stop(file)
        assertTrue(file.exists())
    }

    // --- clip statistics: the input to ClipCheck's verdict -------------------- //

    @Test
    fun `stats report duration, hand presence and full visibility`() {
        val recorder = LandmarkRecorder()
        recorder.start()
        recorder.onFrame(frame(true, 0.1f), ASPECT, 0L)
        recorder.onFrame(frame(false), ASPECT, 100L)
        recorder.onFrame(frame(true, 0.2f), ASPECT, 200L)
        val stats = recorder.stats()

        assertEquals(3, stats.frames)
        assertEquals(2, stats.framesWithHand)
        assertEquals(2, stats.fullyVisibleFrames)
        assertEquals(200L, stats.durationMs)
        // Two of three frames had a hand over 200 ms.
        assertEquals(133L, stats.handMillis)
        recorder.stop(File(temp.root, "demo.csv"))
    }

    @Test
    fun `a hand running off the edge counts as present but not fully visible`() {
        val recorder = LandmarkRecorder()
        recorder.start()
        // seed 0 puts landmark 0 at x=0, y=0 — outside the visibility margin.
        recorder.onFrame(frame(true, 0f), ASPECT, 0L)
        val stats = recorder.stats()
        assertEquals(1, stats.framesWithHand)
        assertEquals(0, stats.fullyVisibleFrames)
        recorder.stop(File(temp.root, "demo.csv"))
    }

    @Test
    fun `a motionless hand reports no travel`() {
        val recorder = LandmarkRecorder()
        recorder.start()
        repeat(5) { recorder.onFrame(frame(true, 0.2f), ASPECT, it * 100L) }
        val stats = recorder.stats()
        assertEquals(0f, stats.wristTravel, 1e-6f)
        assertEquals(0f, stats.meanWristStep, 1e-6f)
        recorder.stop(File(temp.root, "demo.csv"))
    }

    @Test
    fun `a moving hand reports the wrist's range and mean step`() {
        val recorder = LandmarkRecorder()
        recorder.start()
        // The wrist walks 0.1 → 0.5 in y (seed drives both axes).
        for (i in 0 until 5) recorder.onFrame(frame(true, 0.1f + 0.1f * i), ASPECT, i * 100L)
        val stats = recorder.stats()
        assertTrue("travel was ${stats.wristTravel}", stats.wristTravel > 0.3f)
        assertTrue("step was ${stats.meanWristStep}", stats.meanWristStep > 0.05f)
        recorder.stop(File(temp.root, "demo.csv"))
    }

    @Test
    fun `a gap in detection does not count as wrist movement`() {
        val recorder = LandmarkRecorder()
        recorder.start()
        recorder.onFrame(frame(true, 0.1f), ASPECT, 0L)
        recorder.onFrame(frame(false), ASPECT, 100L)
        // Reappears somewhere else: the jump across the gap is not a movement the
        // user made, so it must not be averaged into the step.
        recorder.onFrame(frame(true, 0.6f), ASPECT, 200L)
        val stats = recorder.stats()
        assertEquals(0f, stats.meanWristStep, 1e-6f)
        // The wrist's *range* still spans both sightings.
        assertTrue(stats.wristTravel > 0.4f)
        recorder.stop(File(temp.root, "demo.csv"))
    }

    private companion object {
        /** A 4:3 frame rotated upright, which is what the analyzer delivers. */
        const val ASPECT = 0.75f
    }
}
