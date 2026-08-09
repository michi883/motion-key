package dev.motionkey.capture

import dev.motionkey.inference.LandmarkFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Live framing guidance: the advice shown before and during a clip. */
class FramingCheckTest {

    private val aspect = 0.75f

    /** A hand of [span] (in frame-height units) centred on ([cx], [cy]). */
    private fun hand(span: Float, cx: Float = 0.35f, cy: Float = 0.5f): FloatArray {
        val f = FloatArray(LandmarkFormat.CHANNELS)
        f[LandmarkFormat.PRESENT_CHANNEL] = 1f
        for (l in 0 until LandmarkFormat.NUM_LANDMARKS) {
            val t = l / (LandmarkFormat.NUM_LANDMARKS - 1f)
            val c = LandmarkFormat.channel(l, 0)
            f[c] = cx - span / 2f + span * t
            f[c + 1] = cy - span / 2f + span * t
        }
        return f
    }

    private val empty = FloatArray(LandmarkFormat.CHANNELS)

    @Test
    fun `a well-framed hand is ready`() {
        val advice = FramingCheck.evaluate(hand(span = 0.3f), aspect, luma = 0.5f)
        assertEquals(FramingAdvice.READY, advice)
        assertTrue(advice.ready)
    }

    @Test
    fun `no hand asks the user to hold one up`() {
        val advice = FramingCheck.evaluate(empty, aspect, luma = 0.5f)
        assertEquals(FramingAdvice.NO_HAND, advice)
        assertFalse(advice.ready)
    }

    @Test
    fun `a dark room is blamed on the room, not the user`() {
        // Without this the user is told "no hand detected" and moves closer and
        // closer to a camera that cannot see anything at all.
        assertEquals(
            FramingAdvice.TOO_DARK,
            FramingCheck.evaluate(empty, aspect, luma = 0.05f),
        )
    }

    @Test
    fun `an unknown brightness skips the darkness check`() {
        assertEquals(
            FramingAdvice.NO_HAND,
            FramingCheck.evaluate(empty, aspect, luma = -1f),
        )
    }

    @Test
    fun `a hand off the edge is asked back into frame`() {
        val advice = FramingCheck.evaluate(hand(span = 0.3f, cx = 0.05f), aspect, luma = 0.5f)
        assertEquals(FramingAdvice.PARTIAL, advice)
    }

    @Test
    fun `a tiny hand is asked to come closer`() {
        assertEquals(
            FramingAdvice.TOO_FAR,
            FramingCheck.evaluate(hand(span = 0.04f), aspect, luma = 0.5f),
        )
    }

    @Test
    fun `a hand filling the frame is asked to move back`() {
        // Big but still inside the margins: centred, 0.9 of frame height.
        val big = hand(span = 0.9f, cx = 0.37f, cy = 0.5f)
        // Keep every landmark inside the frame so PARTIAL does not win first.
        for (l in 0 until LandmarkFormat.NUM_LANDMARKS) {
            val c = LandmarkFormat.channel(l, 0)
            big[c] = big[c].coerceIn(0.05f, aspect - 0.05f)
            big[c + 1] = big[c + 1].coerceIn(0.05f, 0.95f)
        }
        assertEquals(
            FramingAdvice.TOO_CLOSE,
            FramingCheck.evaluate(big, aspect, luma = 0.5f),
        )
    }

    @Test
    fun `everyday clips treat an empty frame as ready`() {
        val advice = FramingCheck.evaluate(empty, aspect, luma = 0.5f, allowNoHand = true)
        assertEquals(FramingAdvice.READY_NO_HAND, advice)
        assertTrue(advice.ready)
    }

    @Test
    fun `everyday clips still report a dark room`() {
        assertEquals(
            FramingAdvice.TOO_DARK,
            FramingCheck.evaluate(empty, aspect, luma = 0.02f, allowNoHand = true),
        )
    }

    @Test
    fun `hand span measures the larger side of the hand`() {
        assertEquals(0.3f, FramingCheck.handSpan(hand(span = 0.3f)), 1e-5f)
        assertEquals(0f, FramingCheck.handSpan(empty), 0f)
    }

    @Test
    fun `every advice value carries a message and only ready ones are ready`() {
        for (advice in FramingAdvice.entries) {
            assertTrue("${advice.name} has no message", advice.message.isNotBlank())
        }
        assertEquals(
            listOf(FramingAdvice.READY, FramingAdvice.READY_NO_HAND),
            FramingAdvice.entries.filter { it.ready },
        )
    }
}
