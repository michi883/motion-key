package dev.motionkey.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The structural rules the redesign turns on: three sections you can always reach,
 * six full-screen pages, the camera on screen exactly when the job is about what
 * the camera sees — and **exactly one page that recognizes, which no navigation
 * control can land on**.
 *
 * That last one is the important one. The recognition page used to be a tab-level
 * destination that started classifying the instant it appeared, so *navigating*
 * could fire an action. Now it is reachable only from the Start button on the
 * Control landing page, and these assertions are what stops that being
 * re-plumbed one convenient exception at a time.
 */
class NavigationTest {

    @Test
    fun `there are exactly six pages, each with a name`() {
        assertEquals(6, Screen.entries.size)
        for (screen in Screen.entries) {
            assertTrue("${screen.name} has no title", screen.title.isNotBlank())
        }
        assertEquals(
            listOf(
                "Your gestures",
                "Recording examples",
                "Build model",
                "Gesture control",
                "Gesture control active",
                "Media",
            ),
            Screen.entries.map { it.title },
        )
    }

    @Test
    fun `the three sections are Teach, Control and Media`() {
        assertEquals(
            listOf("Teach", "Control", "Media"),
            NavSection.entries.map { it.label },
        )
        for (section in NavSection.entries) {
            assertTrue("${section.name} has no summary", section.summary.isNotBlank())
        }
    }

    @Test
    fun `every section is reachable and lands somewhere that does not recognize`() {
        // The bar must never be a way to start recognition. Tapping "Control"
        // opens the landing page that describes what will happen; the user still
        // has to ask for it.
        for (section in NavSection.entries) {
            val head = Screen.headOf(section)
            assertEquals("${section.name} must lead into its own section", section, head.section)
            assertFalse(
                "tapping ${section.label} must not start recognizing",
                head.recognizing,
            )
        }
        assertEquals(Screen.GESTURES, Screen.headOf(NavSection.TEACH))
        assertEquals(Screen.CONTROL, Screen.headOf(NavSection.CONTROL))
        assertEquals(Screen.MEDIA, Screen.headOf(NavSection.MEDIA))
    }

    @Test
    fun `media is a destination of its own, reachable without capturing anything first`() {
        // A capture action is not finished when the file is written — it is
        // finished when the user can open the result. That needs somewhere to be,
        // and somewhere reachable *before* the first capture, or an empty library
        // is indistinguishable from a broken one. It used to live in an overflow
        // menu and in a thumbnail that appeared only after a capture.
        assertEquals(NavSection.MEDIA, Screen.MEDIA.section)
        assertTrue("Media must be on the persistent bar", Screen.MEDIA.showsNavBar)
        assertFalse(Screen.MEDIA.cameraVisible)
        assertTrue(Screen.MEDIA.opaque)
        assertFalse("looking at a photo must not hold the model open", Screen.MEDIA.recognizing)
    }

    @Test
    fun `the camera is visible only where it is the job`() {
        // Recording examples and recognising are about what the lens sees. Naming
        // a gesture, watching a model build and reviewing what a gesture will do
        // are not.
        assertEquals(
            setOf(Screen.RECORD, Screen.USE),
            Screen.entries.filter { it.cameraVisible }.toSet(),
        )
        assertFalse(Screen.GESTURES.cameraVisible)
        assertFalse(Screen.BUILD.cameraVisible)
        assertFalse("the landing page is about the mapping, not the lens", Screen.CONTROL.cameraVisible)
    }

    @Test
    fun `screens without the camera draw over it`() {
        // "Hidden" has to mean "covered". The preview is mounted once and never
        // moved: two call sites re-parent the PreviewView and crash, and mounting
        // it only where it shows is worse — CameraX times the capture session out
        // waiting for a surface the unmounted view never provides, and then
        // ImageAnalysis delivers no frames at all for the rest of the run. That
        // shipped once, and every recording came back empty from a camera that was
        // open the whole time.
        for (screen in Screen.entries) {
            assertEquals(
                "${screen.name} must either show the preview or cover it",
                !screen.cameraVisible,
                screen.opaque,
            )
        }
    }

    @Test
    fun `only one page recognizes, and no tab can reach it`() {
        assertEquals(listOf(Screen.USE), Screen.entries.filter { it.recognizing })
        // Recognition follows the page, so nothing off-screen can be gating,
        // firing actions, or holding the model open while a build replaces it.
        assertFalse(
            "the Control tab must open the landing page, not recognition",
            Screen.headOf(NavSection.CONTROL).recognizing,
        )
        assertFalse(Screen.RECORD.recognizing)
        assertFalse(Screen.CONTROL.recognizing)
    }

    @Test
    fun `the landing page and the recognition page are the same section`() {
        // Starting gesture control is a step within Control, not a trip somewhere
        // else — which is what lets Back from recognition return to the page that
        // launched it rather than dropping the user on the gesture list.
        assertEquals(NavSection.CONTROL, Screen.CONTROL.section)
        assertEquals(NavSection.CONTROL, Screen.USE.section)
        assertEquals(Screen.CONTROL, Screen.USE.back)
    }

    @Test
    fun `the camera pages carry no navigation bar`() {
        // A bar over a live preview covers the frame the user is gesturing into,
        // and offers a one-tap exit from a recording session that has state to
        // lose. Both pages carry their own explicit way out.
        assertFalse(Screen.RECORD.showsNavBar)
        assertFalse(Screen.USE.showsNavBar)
        for (screen in Screen.entries.filter { !it.cameraVisible }) {
            assertTrue("${screen.name} should keep the bar", screen.showsNavBar)
        }
    }

    @Test
    fun `back walks out through the section head and then home`() {
        assertNull("back from home leaves the app", Screen.GESTURES.back)
        assertEquals(Screen.GESTURES, Screen.RECORD.back)
        assertEquals(Screen.GESTURES, Screen.BUILD.back)
        assertEquals(Screen.CONTROL, Screen.USE.back)
        assertEquals(Screen.GESTURES, Screen.CONTROL.back)
        assertEquals(Screen.GESTURES, Screen.MEDIA.back)
    }

    @Test
    fun `the app opens on the gesture list`() {
        assertEquals(Screen.GESTURES, Screen.HOME)
        assertFalse("the first screen must not need the camera", Screen.HOME.cameraVisible)
        assertFalse("the first screen must not recognize", Screen.HOME.recognizing)
    }
}
