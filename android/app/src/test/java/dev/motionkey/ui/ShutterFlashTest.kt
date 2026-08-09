package dev.motionkey.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The white sheet over the camera, and the sequence that used to leave it there.
 *
 * Tapping *Start gesture control* covered the live preview with a translucent
 * white layer that stayed until the user navigated away and came back. It was
 * the shutter flash: started for a photo count left over from the previous
 * session, then cancelled mid-`delay` by the studio reset before the line that
 * turns it off could run. See [ShutterFlash] for the full account.
 *
 * These drive the same event sequences the recognition screen produces —
 * composition seeds the state, each photo-count change starts an effect, and
 * every effect settles whether it finished or was cancelled — and assert the one
 * property that matters: **the camera is never left covered.**
 */
class ShutterFlashTest {

    /**
     * Entering gesture control, exactly as the screen does it.
     *
     * [counts] is the sequence of photo counts the screen observes. Every change
     * starts an effect; [settleImmediately] models the effect for the previous
     * count being cancelled and running its `finally` *after* the next effect has
     * already started, which is the real interleaving — cancellation is not
     * synchronous.
     */
    private fun enterAndObserve(
        entryCount: Int,
        counts: List<Int>,
        settleImmediately: Boolean = false,
    ): ShutterFlash {
        var flash = ShutterFlash.entering(entryCount)
        var previous = entryCount
        for (count in counts) {
            flash = flash.onCount(count)
            // The effect for the count before this one is cancelled and settles.
            if (settleImmediately) flash = flash.settled(previous)
            previous = count
        }
        return flash
    }

    @Test
    fun `opening gesture control with a previous session's photos does not flash`() {
        // The snapshot still holds two captures from the last session (or from a
        // Test action on the setup screen) when the screen first composes.
        val flash = ShutterFlash.entering(2)
        assertFalse("entering a screen is not taking a photo", flash.firing)
        // And the effect that runs on that same count must not start one either.
        assertFalse(flash.onCount(2).firing)
    }

    @Test
    fun `the session reset cannot strand a flash over the camera`() {
        // The exact reported bug: enter with a stale count, the effect starts a
        // flash, then CreatorStudio.reset drops the count to zero and cancels it
        // inside its delay. The cancelled effect settles late, after the new one.
        var flash = ShutterFlash(seen = 0, firing = false)
        flash = flash.onCount(2)
        assertTrue("the pre-fix behaviour: a stale count started a wash", flash.firing)

        // The reset arrives. The re-keyed effect sees a decrease…
        flash = flash.onCount(0)
        assertFalse("a reset to zero must clear the wash, not leave it on", flash.firing)

        // …and the cancelled effect's `finally` lands afterwards. It may only
        // clear, never restore.
        flash = flash.settled(2)
        assertFalse(flash.firing)
    }

    @Test
    fun `gesture control reaching ready leaves nothing over the camera`() {
        // The whole entry, in the order the screen produces it: a previous
        // session captured two photos, the user taps Start, the studio resets,
        // and the pipeline arms through its neutral windows while the count
        // stays at zero.
        val ready = enterAndObserve(
            entryCount = 2,
            counts = listOf(2, 0, 0, 0),
            settleImmediately = true,
        )
        assertFalse(
            "no full-screen wash may remain once gesture control is ready",
            ready.firing,
        )
    }

    @Test
    fun `a photo captured during the session flashes`() {
        // The fix must not cost the feature: the flash is the only evidence of a
        // capture a creator three metres away can perceive.
        val flash = ShutterFlash.entering(0).onCount(1)
        assertTrue("a real capture must still flash", flash.firing)
    }

    @Test
    fun `a flash ends when its own timer elapses`() {
        val flash = ShutterFlash.entering(0).onCount(1)
        assertFalse(flash.settled(1).firing)
    }

    @Test
    fun `a cancelled flash cannot cut short the one that replaced it`() {
        // Two captures inside the flash window. The first effect is cancelled and
        // settles after the second has started; settling is keyed on the count it
        // belongs to, so the second flash survives.
        var flash = ShutterFlash.entering(0).onCount(1)
        flash = flash.onCount(2)
        assertTrue(flash.firing)
        flash = flash.settled(1)
        assertTrue("the older flash must not clear the newer one", flash.firing)
        flash = flash.settled(2)
        assertFalse(flash.firing)
    }

    @Test
    fun `settling can only ever clear the wash`() {
        // The property the whole type rests on: no path through settled() turns
        // the camera-covering wash on, so "off" is what every sequence converges
        // to once the counts stop moving.
        for (seen in 0..3) {
            for (count in 0..3) {
                val settled = ShutterFlash(seen = seen, firing = false).settled(count)
                assertFalse("settled($count) turned the wash on from $seen", settled.firing)
            }
        }
    }

    @Test
    fun `deleting captures does not flash`() {
        // Media can delete a photo while gesture control is running, which sends
        // the count down. A count that falls is not a capture.
        val flash = ShutterFlash.entering(3).onCount(2)
        assertFalse(flash.firing)
    }

    @Test
    fun `re-entering after a session that flashed starts clean`() {
        // Leaving disposes the state; coming back seeds a fresh one from whatever
        // the snapshot holds. Neither may be firing.
        val duringSession = ShutterFlash.entering(0).onCount(1)
        assertTrue(duringSession.firing)
        assertFalse("a re-entry starts with the camera uncovered", ShutterFlash.entering(1).firing)
    }
}
