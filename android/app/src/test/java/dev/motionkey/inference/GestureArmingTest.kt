package dev.motionkey.inference

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The neutral-state guard, on its own.
 *
 * `GesturePipelineTest` proves the behaviour end to end through real recorded
 * landmarks; this pins the rule itself, including the cases that are awkward to
 * stage with a camera — a run of neutral windows broken in the middle, a caller
 * that keeps feeding an already-armed guard, and the absence of any way to arm
 * without serving the sequence.
 */
class GestureArmingTest {

    @Test
    fun `a fresh guard is disarmed`() {
        val arming = GestureArming()
        assertFalse(arming.isArmed)
        assertEquals(0, arming.neutral)
        assertEquals(0f, arming.progress, 1e-6f)
    }

    @Test
    fun `it takes consecutive neutral windows, not just neutral ones`() {
        // A hand drifting in and out of a gesture is exactly the case where
        // firing would be wrong, so a single non-neutral window sends the count
        // back to zero rather than decrementing it.
        val arming = GestureArming(neutralWindows = 3)

        assertFalse(arming.observe(true))
        assertFalse(arming.observe(true))
        assertFalse("a gesture appeared mid-sequence", arming.observe(false))
        assertEquals(0, arming.neutral)

        assertFalse(arming.observe(true))
        assertFalse(arming.observe(true))
        assertTrue(arming.observe(true))
    }

    @Test
    fun `the default is two windows`() {
        val arming = GestureArming()
        assertEquals(2, arming.neutralWindows)
        assertFalse(arming.observe(true))
        assertTrue(arming.observe(true))
    }

    @Test
    fun `progress climbs and then stays at one`() {
        val arming = GestureArming(neutralWindows = 4)
        arming.observe(true)
        assertEquals(0.25f, arming.progress, 1e-6f)
        arming.observe(true)
        assertEquals(0.5f, arming.progress, 1e-6f)
        repeat(2) { arming.observe(true) }
        assertEquals(1f, arming.progress, 1e-6f)
        // Still 1 after further observations of any kind.
        arming.observe(false)
        assertEquals(1f, arming.progress, 1e-6f)
    }

    @Test
    fun `once armed it stays armed until it is explicitly disarmed`() {
        // Within a session, a gesture appearing is the point — it must not send
        // the user back through the sequence every time they raise a hand.
        val arming = GestureArming()
        arming.observe(true)
        arming.observe(true)
        assertTrue(arming.isArmed)

        repeat(20) { assertTrue(arming.observe(false)) }
        assertTrue(arming.isArmed)
    }

    @Test
    fun `disarming requires the whole sequence again`() {
        // Every interruption calls this: coming back from the media viewer, from
        // a permission dialog, from the background. Half a sequence carried
        // across an interruption is how a held gesture fires on return.
        val arming = GestureArming()
        arming.observe(true)
        arming.observe(true)

        arming.disarm()

        assertFalse(arming.isArmed)
        assertEquals(0, arming.neutral)
        assertFalse("one window is not enough after a disarm", arming.observe(true))
        assertTrue(arming.observe(true))
    }

    @Test
    fun `there is no way to arm without observing neutral windows`() {
        // Deliberate: a "force armed" escape hatch is how this guarantee would
        // erode, one convenient caller at a time. The only public path to
        // isArmed == true is through observe(true).
        val setters = GestureArming::class.java.methods
            .filter { it.name.startsWith("set") || it.name.contains("force", ignoreCase = true) }
        assertTrue("GestureArming grew a way to skip the sequence: $setters", setters.isEmpty())
    }
}
