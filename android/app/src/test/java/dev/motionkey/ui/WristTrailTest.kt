package dev.motionkey.ui

import dev.motionkey.inference.LandmarkFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The motion trail behind the overlay: bounded, chronological, broken by a lost hand. */
class WristTrailTest {

    private fun frame(x: Float, y: Float, present: Boolean = true): FloatArray {
        val f = FloatArray(LandmarkFormat.CHANNELS)
        if (!present) return f
        f[LandmarkFormat.PRESENT_CHANNEL] = 1f
        val wrist = LandmarkFormat.channel(LandmarkFormat.WRIST, 0)
        f[wrist] = x
        f[wrist + 1] = y
        return f
    }

    @Test
    fun `points come back oldest first`() {
        val trail = WristTrail(capacity = 4)
        for (i in 1..3) trail.push(frame(i * 0.1f, i * 0.2f))

        assertEquals(3, trail.size)
        val points = trail.toFloatArray()
        assertEquals(6, points.size)
        assertEquals(0.1f, points[0], 1e-6f)
        assertEquals(0.2f, points[1], 1e-6f)
        assertEquals(0.3f, points[4], 1e-6f)
        assertEquals(0.6f, points[5], 1e-6f)
    }

    @Test
    fun `the trail is bounded and keeps the most recent points`() {
        val trail = WristTrail(capacity = 3)
        for (i in 1..10) trail.push(frame(i * 0.1f, 0f))

        assertEquals(3, trail.size)
        val points = trail.toFloatArray()
        assertEquals(0.8f, points[0], 1e-5f)
        assertEquals(1.0f, points[4], 1e-5f)
    }

    @Test
    fun `losing the hand breaks the trail rather than drawing a jump`() {
        val trail = WristTrail(capacity = 8)
        for (i in 1..5) trail.push(frame(i * 0.1f, 0f))
        assertEquals(5, trail.size)

        trail.push(frame(0f, 0f, present = false))
        assertEquals(0, trail.size)
        assertTrue(trail.toFloatArray().isEmpty())

        trail.push(frame(0.9f, 0.9f))
        assertEquals(1, trail.size)
    }

    @Test
    fun `snapshotInto reuses a caller-owned buffer`() {
        val trail = WristTrail(capacity = 4)
        for (i in 1..4) trail.push(frame(i.toFloat(), 0f))

        val out = FloatArray(8)
        assertEquals(4, trail.snapshotInto(out))
        assertEquals(1f, out[0], 1e-6f)
        assertEquals(4f, out[6], 1e-6f)
    }
}
