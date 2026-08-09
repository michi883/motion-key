package dev.motionkey.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The verdict on a recorded clip.
 *
 * Every rejection must name the specific thing that went wrong, because the old
 * feedback — "Saved 37 frames (30 with a hand)" — told a user nothing they could
 * act on. And an everyday-movements clip must be judged by different rules, since
 * a hand out of frame is exactly what that class is for.
 */
class ClipCheckTest {

    private fun clip(
        frames: Int = 40,
        withHand: Int = 40,
        fullyVisible: Int = 40,
        travel: Float = 0.2f,
        step: Float = 0.02f,
        durationMs: Long = 2500L,
    ) = ClipStats(frames, withHand, fullyVisible, travel, step, durationMs)

    @Test
    fun `a clean gesture clip is accepted`() {
        assertEquals(ClipVerdict.Accepted, ClipCheck.judge(clip(), everyday = false))
    }

    @Test
    fun `a clip with no frames is rejected whatever the class`() {
        for (everyday in listOf(true, false)) {
            val verdict = ClipCheck.judge(ClipStats.EMPTY, everyday)
            assertFalse(verdict.accepted)
            assertEquals(ClipCheck.NO_FRAMES, verdict.detail)
        }
    }

    @Test
    fun `a hand that leaves the frame is rejected by name`() {
        val verdict = ClipCheck.judge(
            clip(frames = 40, withHand = 12, fullyVisible = 12),
            everyday = false,
        )
        assertFalse(verdict.accepted)
        assertEquals(ClipCheck.LEFT_FRAME, verdict.detail)
        // No measurement. The percentage only ever justified a verdict that is
        // not in dispute, and it was read by someone standing three metres away
        // about to perform the gesture again.
        assertFalse(verdict.detail.contains("%"))
    }

    @Test
    fun `too little hand time is rejected as too few usable frames`() {
        // Over half the frames have a hand, but the clip is far too short.
        val verdict = ClipCheck.judge(
            clip(frames = 10, withHand = 8, fullyVisible = 8, durationMs = 900L),
            everyday = false,
        )
        assertFalse(verdict.accepted)
        assertEquals(ClipCheck.TOO_BRIEF, verdict.detail)
    }

    @Test
    fun `a mostly half-visible hand is rejected as partly outside the frame`() {
        val verdict = ClipCheck.judge(
            clip(frames = 40, withHand = 40, fullyVisible = 10),
            everyday = false,
        )
        assertFalse(verdict.accepted)
        assertEquals(ClipCheck.PARTLY_OUT, verdict.detail)
    }

    @Test
    fun `a frozen clip is rejected as movement not detected`() {
        val verdict = ClipCheck.judge(clip(travel = 0f, step = 0f), everyday = false)
        assertFalse(verdict.accepted)
        assertEquals(ClipCheck.NO_MOVEMENT, verdict.detail)
    }

    @Test
    fun `a held pose is accepted — a static gesture is a legitimate invention`() {
        // A real hand held still still drifts by far more than the frozen bar. The
        // check exists to catch a stuck tracker, not to force motion on the user.
        val verdict = ClipCheck.judge(
            clip(travel = 0.03f, step = 0.004f),
            everyday = false,
        )
        assertEquals(ClipVerdict.Accepted, verdict)
    }

    @Test
    fun `everyday clips accept an empty frame`() {
        val verdict = ClipCheck.judge(
            ClipStats(
                frames = 40,
                framesWithHand = 0,
                fullyVisibleFrames = 0,
                wristTravel = 0f,
                meanWristStep = 0f,
                durationMs = 2500L,
            ),
            everyday = true,
        )
        assertEquals(ClipVerdict.Accepted, verdict)
    }

    @Test
    fun `everyday clips accept a resting, half-visible hand`() {
        val verdict = ClipCheck.judge(
            clip(withHand = 40, fullyVisible = 2, travel = 0f, step = 0f),
            everyday = true,
        )
        assertEquals(ClipVerdict.Accepted, verdict)
    }

    @Test
    fun `derived ratios survive an empty clip without dividing by zero`() {
        val empty = ClipStats.EMPTY
        assertEquals(0f, empty.handRatio, 0f)
        assertEquals(0f, empty.fullyVisibleRatio, 0f)
        assertEquals(0L, empty.handMillis)
    }

    @Test
    fun `every rejection reads the same at the top and differs in the fix`() {
        // The difference between rejections is what to do about them, not the
        // fact of them — so the headline is constant and the instruction is not.
        val rejections = listOf(
            ClipCheck.judge(ClipStats.EMPTY, everyday = false),
            ClipCheck.judge(clip(frames = 40, withHand = 12, fullyVisible = 12), false),
            ClipCheck.judge(clip(frames = 10, withHand = 8, fullyVisible = 8, durationMs = 900L), false),
            ClipCheck.judge(clip(frames = 40, withHand = 40, fullyVisible = 10), false),
            ClipCheck.judge(clip(travel = 0f, step = 0f), false),
        )
        for (verdict in rejections) {
            assertEquals("Try again", verdict.headline)
            assertTrue("“${verdict.detail}” is not one short instruction", verdict.detail.length < 60)
            assertTrue(verdict.detail.endsWith("."))
        }
        assertEquals(rejections.size, rejections.map { it.detail }.distinct().size)
    }

    @Test
    fun `an accepted clip needs no explanation`() {
        assertEquals("Saved", ClipVerdict.Accepted.headline)
        assertEquals("", ClipVerdict.Accepted.detail)
    }
}
