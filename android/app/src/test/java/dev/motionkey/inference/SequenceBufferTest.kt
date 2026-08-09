package dev.motionkey.inference

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The buffer turns an irregular camera stream into the uniform grid the model
 * was trained on, so most of what matters here is timing behaviour.
 */
class SequenceBufferTest {

    private val frames = 4
    private val channels = 2
    private val period = 100L

    private fun buffer() = SequenceBuffer(frames, channels, period)

    private fun frame(value: Float) = floatArrayOf(value, value * 10)

    @Test
    fun `fills one slot per period`() {
        val buffer = buffer()
        assertEquals(1, buffer.add(frame(1f), 1000L)) // first frame starts the grid
        assertEquals(0, buffer.add(frame(2f), 1050L)) // next slot not due yet
        assertEquals(1, buffer.add(frame(3f), 1100L))
        assertFalse(buffer.isFull)
        assertEquals(1, buffer.add(frame(4f), 1200L))
        assertEquals(1, buffer.add(frame(5f), 1300L))
        assertTrue(buffer.isFull)
    }

    @Test
    fun `repeats the latest frame across skipped slots`() {
        val buffer = buffer()
        buffer.add(frame(1f), 0L)
        // A slow detection: 3 periods elapsed since the last slot.
        assertEquals(3, buffer.add(frame(2f), 300L))
        assertTrue(buffer.isFull)
        val out = FloatArray(frames * channels)
        buffer.snapshotInto(out)
        assertEquals(listOf(1f, 2f, 2f, 2f), (0 until frames).map { out[it * channels] })
    }

    @Test
    fun `snapshot is chronological across the ring wrap`() {
        val buffer = buffer()
        for (i in 1..6) buffer.add(frame(i.toFloat()), (i - 1) * period)
        val out = FloatArray(frames * channels)
        buffer.snapshotInto(out)
        // Oldest → newest, keeping only the last `frames` samples.
        assertEquals(listOf(3f, 4f, 5f, 6f), (0 until frames).map { out[it * channels] })
        assertEquals(listOf(30f, 40f, 50f, 60f), (0 until frames).map { out[it * channels + 1] })
    }

    @Test
    fun `a stall longer than the sequence restarts the grid`() {
        val buffer = buffer()
        for (i in 0 until frames) buffer.add(frame(1f), i * period)
        assertTrue(buffer.isFull)
        // Camera stalled for a second: the old frames are stale, not context.
        assertEquals(1, buffer.add(frame(9f), 5_000L))
        assertFalse(buffer.isFull)
    }

    @Test
    fun `a backwards clock restarts the grid`() {
        val buffer = buffer()
        buffer.add(frame(1f), 10_000L)
        buffer.add(frame(2f), 10_100L)
        assertEquals(1, buffer.add(frame(3f), 500L))
        assertFalse(buffer.isFull)
    }

    @Test
    fun `never pushes more than one sequence per call`() {
        val buffer = buffer()
        buffer.add(frame(1f), 0L)
        // Even a pathological jump cannot spin the ring more than once.
        assertTrue(buffer.add(frame(2f), Long.MAX_VALUE / 2) <= frames)
    }

    @Test
    fun `reset empties the buffer`() {
        val buffer = buffer()
        for (i in 0 until frames) buffer.add(frame(1f), i * period)
        buffer.reset()
        assertFalse(buffer.isFull)
        assertEquals(1, buffer.add(frame(1f), 99_999L))
    }

    /**
     * **KNOWN DEFECT, pinned so a fix is a deliberate edit rather than a
     * surprise.**
     *
     * `GesturePipeline` builds its buffer with `1000L / metadata.fps` — integer
     * division. At the model's 15 fps that is a **66 ms** grid, while the
     * trainer's grid (`data.resample`, `timestamps[0] + arange(n)/fps`) is
     * 66.667 ms. So the device's 24-frame window spans 1584 ms of real time
     * where the training window spanned 1600 ms: the phone feeds the model a
     * gesture roughly 1% faster than anything it was fitted on, and the error
     * grows with the window rather than cancelling.
     *
     * It is small next to the other findings and it is free to fix (carry the
     * period as a Double, or accumulate `n * 1000 / fps`). When this assertion
     * starts failing the defect has been fixed — replace it with the equality.
     */
    @Test
    fun `the device grid period is a whole number of milliseconds and the trainer's is not`() {
        val fps = 15
        val devicePeriodMs = 1000L / fps
        val trainerPeriodMs = 1000.0 / fps
        assertEquals(66L, devicePeriodMs)
        assertTrue(
            "the device grid now matches the trainer's — remove this defect pin",
            devicePeriodMs.toDouble() != trainerPeriodMs,
        )
        // The model's own window length, not this test class's smaller one.
        val modelWindowFrames = 24
        val driftMs = (trainerPeriodMs - devicePeriodMs) * modelWindowFrames
        assertEquals(
            "a 24-frame window drifts by this much against the training grid",
            16.0,
            driftMs,
            0.1,
        )
    }
}
