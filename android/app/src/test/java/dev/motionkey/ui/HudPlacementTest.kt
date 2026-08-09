package dev.motionkey.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The HUD gets out of the user's way, without flickering while it does.
 *
 * The panel it replaces was opaque and covered a fifth of the frame, so a creator
 * gesturing low could not see the hand the phone was reporting on. A small
 * translucent HUD helps, but only if it also moves when the hand arrives in the
 * band it occupies — and only if it does not oscillate while the wrist hovers on
 * the boundary, which would be worse than being covered.
 */
class HudPlacementTest {

    @Test
    fun `with no hand the HUD sits where the eye expects it`() {
        assertEquals(HudAnchor.BOTTOM, HudPlacement.anchor(HudAnchor.BOTTOM, null))
        // Even after being evicted: nothing to avoid means going home.
        assertEquals(HudAnchor.BOTTOM, HudPlacement.anchor(HudAnchor.TOP, null))
    }

    @Test
    fun `a hand low in frame moves the HUD out of the way`() {
        assertEquals(HudAnchor.TOP, HudPlacement.anchor(HudAnchor.BOTTOM, 0.80f))
        assertEquals(HudAnchor.TOP, HudPlacement.anchor(HudAnchor.BOTTOM, HudPlacement.EVICT))
    }

    @Test
    fun `a hand high in frame lets it come back`() {
        assertEquals(HudAnchor.BOTTOM, HudPlacement.anchor(HudAnchor.TOP, 0.20f))
        assertEquals(HudAnchor.BOTTOM, HudPlacement.anchor(HudAnchor.TOP, HudPlacement.RETURN))
    }

    @Test
    fun `between the thresholds it stays put`() {
        // The hysteresis band. Without it the HUD would jump every frame while a
        // wrist hovers on a single threshold — motion sickness instead of a fix.
        val middle = (HudPlacement.EVICT + HudPlacement.RETURN) / 2f
        assertEquals(HudAnchor.TOP, HudPlacement.anchor(HudAnchor.TOP, middle))
        assertEquals(HudAnchor.BOTTOM, HudPlacement.anchor(HudAnchor.BOTTOM, middle))
    }

    @Test
    fun `the return threshold is above the evict threshold`() {
        // If they were equal there would be no hysteresis at all, and if inverted
        // the HUD would chase the hand rather than avoid it.
        assertEquals(true, HudPlacement.RETURN < HudPlacement.EVICT)
    }

    @Test
    fun `a hand sweeping down and back up moves the HUD exactly twice`() {
        var anchor = HudAnchor.BOTTOM
        val seen = mutableListOf(anchor)
        val sweep = generateSequence(0.10f) { it + 0.05f }.takeWhile { it <= 0.95f }.toList()
        for (y in sweep + sweep.reversed()) {
            anchor = HudPlacement.anchor(anchor, y)
            if (seen.last() != anchor) seen += anchor
        }
        assertEquals(listOf(HudAnchor.BOTTOM, HudAnchor.TOP, HudAnchor.BOTTOM), seen)
    }
}

/** The HUD stays small and fixed — that is the whole reason it replaced a panel. */
class RecognitionHudLayoutTest {

    @Test
    fun `the HUD is a fraction of the panel it replaced`() {
        // The old card was 240dp tall and opaque. Anything close to that covers
        // the frame again and gives up what the change was for.
        assertEquals(true, RecognitionHudLayout.HEIGHT <= 96f)
    }

    @Test
    fun `the two lines fit inside the fixed height`() {
        // If the text needed more than the box, the box would have to grow — and
        // a HUD that grows is the resizing panel again under a new name.
        assertEquals(
            RecognitionHudLayout.HEIGHT - 2 * RecognitionHudLayout.PADDING,
            RecognitionHudLayout.textHeight,
            1e-4f,
        )
        assertEquals(true, RecognitionHudLayout.textHeight >= RecognitionHudLayout.ICON)
    }

    @Test
    fun `the icon fits inside the HUD`() {
        assertEquals(true, RecognitionHudLayout.ICON < RecognitionHudLayout.HEIGHT)
    }
}
