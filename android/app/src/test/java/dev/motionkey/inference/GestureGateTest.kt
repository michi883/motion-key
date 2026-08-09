package dev.motionkey.inference

import dev.motionkey.inference.GestureGate.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * False triggers are the failure mode that ruins a live demo, so the gate's
 * behaviour is pinned in detail — including the reason it gives for every
 * non-trigger, which the UI shows verbatim.
 */
class GestureGateTest {

    private fun gate() = GestureGate(
        confidenceThreshold = 0.85f,
        consecutiveHits = 2,
        cooldownMs = 1500L,
        backgroundIndex = 0,
    )

    private fun assertFires(decision: Decision) =
        assertTrue("expected Fire, got $decision", decision is Decision.Fire)

    private fun assertDoesNotFire(decision: Decision) =
        assertTrue("expected no Fire, got $decision", decision !is Decision.Fire)

    @Test
    fun `fires only after enough consecutive confident hits`() {
        val gate = gate()
        val first = gate.offer(1, 0.99f, 0L)
        assertTrue("got $first", first is Decision.Confirming)
        assertEquals(1, (first as Decision.Confirming).streak)
        assertEquals(2, first.needed)
        assertFires(gate.offer(1, 0.99f, 300L))
    }

    @Test
    fun `never fires on the no-command class`() {
        val gate = gate()
        repeat(10) { i ->
            assertEquals(Decision.Idle, gate.offer(0, 1.0f, i * 300L))
        }
    }

    @Test
    fun `a prediction below the threshold is reported as low confidence`() {
        val gate = gate()
        val decision = gate.offer(1, 0.84f, 0L)
        assertTrue("got $decision", decision is Decision.LowConfidence)
        assertEquals(0.84f, (decision as Decision.LowConfidence).confidence, 1e-6f)
        assertEquals(0.85f, decision.threshold, 1e-6f)
        assertDoesNotFire(gate.offer(1, 0.84f, 300L))
        assertEquals(0, gate.streak)
    }

    @Test
    fun `a low-confidence window breaks the streak`() {
        val gate = gate()
        assertDoesNotFire(gate.offer(1, 0.99f, 0L))
        assertDoesNotFire(gate.offer(1, 0.10f, 300L)) // hand left the frame
        assertDoesNotFire(gate.offer(1, 0.99f, 600L)) // streak restarts at 1
        assertFires(gate.offer(1, 0.99f, 900L))
    }

    @Test
    fun `switching gesture restarts the streak`() {
        val gate = gate()
        assertDoesNotFire(gate.offer(1, 0.99f, 0L))
        assertDoesNotFire(gate.offer(2, 0.99f, 300L))
        assertFires(gate.offer(2, 0.99f, 600L))
    }

    /**
     * The overlapping-window guarantee: inference windows share most of their
     * frames, so one performance of a gesture produces a run of confident
     * windows. Exactly one of them may fire.
     */
    @Test
    fun `a held gesture fires once and then reports that it is being held`() {
        val gate = gate()
        gate.offer(1, 0.99f, 0L)
        assertFires(gate.offer(1, 0.99f, 300L))

        // Ten seconds of still holding the pose — well past the cooldown.
        for (t in 600L..10_000L step 300L) {
            val decision = gate.offer(1, 0.99f, t)
            assertTrue("fired again at $t: $decision", decision is Decision.Holding)
        }
        assertEquals(1, gate.latched)
    }

    @Test
    fun `releasing the gesture re-arms it`() {
        val gate = gate()
        gate.offer(1, 0.99f, 0L)
        assertFires(gate.offer(1, 0.99f, 300L))

        // Hand down.
        assertEquals(Decision.Idle, gate.offer(0, 0.99f, 600L))
        assertEquals(GestureGate.NO_LABEL, gate.latched)

        // Perform it again, after the cooldown.
        assertDoesNotFire(gate.offer(1, 0.99f, 2_000L))
        assertFires(gate.offer(1, 0.99f, 2_300L))
    }

    @Test
    fun `a different gesture inside the cooldown is held back and explains why`() {
        val gate = gate()
        gate.offer(1, 0.99f, 0L)
        assertFires(gate.offer(1, 0.99f, 300L))

        gate.offer(0, 0.99f, 400L) // release
        gate.offer(2, 0.99f, 500L) // a different gesture, still inside the cooldown
        val decision = gate.offer(2, 0.99f, 800L)
        assertTrue("got $decision", decision is Decision.Cooldown)
        assertEquals(2, (decision as Decision.Cooldown).label)
        assertEquals(1500L - (800L - 300L), decision.remainingMs)

        // Once the cooldown is over it goes through.
        assertFires(gate.offer(2, 0.99f, 1_900L))
    }

    @Test
    fun `fires on the very first gesture of a session`() {
        // A device booted seconds ago still has elapsedRealtime near zero.
        val gate = gate()
        gate.offer(3, 0.9f, 0L)
        assertFires(gate.offer(3, 0.9f, 1L))
    }

    @Test
    fun `reset clears the streak, the latch and the cooldown`() {
        val gate = gate()
        gate.offer(1, 0.99f, 0L)
        assertFires(gate.offer(1, 0.99f, 100L))
        gate.reset()
        assertEquals(0, gate.streak)
        assertEquals(GestureGate.NO_LABEL, gate.latched)
        gate.offer(1, 0.99f, 200L)
        assertFires(gate.offer(1, 0.99f, 300L))
    }

    @Test
    fun `a single hit is enough when configured that way`() {
        val gate = GestureGate(consecutiveHits = 1, cooldownMs = 0L)
        assertFires(gate.offer(2, 0.9f, 0L))
        // Still held: no repeat.
        assertTrue(gate.offer(2, 0.9f, 1L) is Decision.Holding)
    }
}
