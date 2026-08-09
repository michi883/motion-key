package dev.motionkey.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The overlay's geometry.
 *
 * This exists because the old drawing multiplied landmark coordinates straight by
 * the pane's width and height, which is only correct while the pane happens to be
 * the frame's shape. It was, by accident, and the moment recognition got a
 * full-screen pane the skeleton would have drifted off the hand it was tracking.
 */
class FrameFitTest {

    /** A 4:3 sensor frame rotated upright. */
    private val aspect = 0.75f

    @Test
    fun `a pane of the frame's own shape uses all of it`() {
        val fit = FrameFit.of(paneWidth = 600f, paneHeight = 800f, aspect = aspect)
        assertEquals(800f, fit.scale, 1e-3f)
        assertEquals(0f, fit.offsetX, 1e-3f)
        assertEquals(0f, fit.offsetY, 1e-3f)
        // Corners land on corners.
        assertEquals(0f, fit.x(0f), 1e-3f)
        assertEquals(600f, fit.x(aspect), 1e-3f)
        assertEquals(800f, fit.y(1f), 1e-3f)
    }

    @Test
    fun `a taller pane letterboxes top and bottom, centred`() {
        val fit = FrameFit.of(paneWidth = 600f, paneHeight = 1200f, aspect = aspect)
        assertEquals(800f, fit.scale, 1e-3f)
        assertEquals(0f, fit.offsetX, 1e-3f)
        assertEquals(200f, fit.offsetY, 1e-3f)
        assertEquals(200f, fit.y(0f), 1e-3f)
        assertEquals(1000f, fit.y(1f), 1e-3f)
    }

    @Test
    fun `a wider pane letterboxes left and right, centred`() {
        val fit = FrameFit.of(paneWidth = 1200f, paneHeight = 800f, aspect = aspect)
        assertEquals(800f, fit.scale, 1e-3f)
        assertEquals(300f, fit.offsetX, 1e-3f)
        assertEquals(0f, fit.offsetY, 1e-3f)
        assertEquals(300f, fit.x(0f), 1e-3f)
        assertEquals(900f, fit.x(aspect), 1e-3f)
    }

    @Test
    fun `the frame's centre lands at the pane's centre at any size`() {
        for ((w, h) in listOf(600f to 800f, 1080f to 2280f, 1440f to 600f, 300f to 300f)) {
            val fit = FrameFit.of(w, h, aspect)
            assertEquals("centre x for $w×$h", w / 2f, fit.x(aspect / 2f), 1e-2f)
            assertEquals("centre y for $w×$h", h / 2f, fit.y(0.5f), 1e-2f)
        }
    }

    @Test
    fun `both axes share one scale, so the hand is never skewed`() {
        val fit = FrameFit.of(1080f, 2280f, aspect)
        // One unit of x must be the same number of pixels as one unit of y.
        val xPerUnit = fit.x(1f) - fit.x(0f)
        val yPerUnit = fit.y(1f) - fit.y(0f)
        assertEquals(xPerUnit, yPerUnit, 1e-3f)
    }

    @Test
    fun `the fitted frame never overflows the pane`() {
        for ((w, h) in listOf(1080f to 2280f, 2280f to 1080f, 500f to 500f)) {
            val fit = FrameFit.of(w, h, aspect)
            assertTrue(fit.x(0f) >= -1e-3f)
            assertTrue(fit.x(aspect) <= w + 1e-3f)
            assertTrue(fit.y(0f) >= -1e-3f)
            assertTrue(fit.y(1f) <= h + 1e-3f)
        }
    }

    @Test
    fun `a degenerate pane collapses instead of dividing by zero`() {
        for (fit in listOf(
            FrameFit.of(0f, 800f, aspect),
            FrameFit.of(600f, 0f, aspect),
            FrameFit.of(600f, 800f, 0f),
        )) {
            assertEquals(FrameFit(0f, 0f, 0f), fit)
            assertEquals(0f, fit.x(0.5f), 0f)
        }
    }
}
