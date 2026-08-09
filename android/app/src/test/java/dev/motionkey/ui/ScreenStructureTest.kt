package dev.motionkey.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Structural rules about the screens themselves, checked against their source.
 *
 * These are the two things that made the old interface unusable, and neither is
 * expressible as a value some other test can assert:
 *
 *  1. **No control panel scrolling underneath a live preview.** The camera screens
 *     float their controls over the frame; if either of them grows a scroll
 *     region, we are back to revealing four lines at a time through a letterbox.
 *  2. **No nested scrolling anywhere in the main workflow.** One scroll container
 *     per screen, at most. A list inside a scroll inside a screen is how a page
 *     ends up needing three gestures to move one screenful.
 *
 * A source scan is a blunt instrument, but the alternative is an instrumented UI
 * test for a property that has no runtime representation, and this fails on the
 * commit that breaks it rather than on a device weeks later.
 */
class ScreenStructureTest {

    private val uiDir = File("src/main/java/dev/motionkey/ui")

    /** Every composable that can be a whole destination. */
    private val screens = listOf(
        "GestureListScreen.kt",
        "RecordScreen.kt",
        "BuildScreen.kt",
        "ControlScreen.kt",
        "UseScreen.kt",
        "MediaScreen.kt",
    )

    private fun source(name: String): String {
        val file = File(uiDir, name)
        // Fail loudly rather than passing vacuously if the layout moves.
        assertTrue("cannot find $file — did the ui package move?", file.isFile)
        return file.readText()
    }

    /**
     * Every way a Compose subtree can become independently scrollable.
     *
     * The lazy grids and rows are in here because adding one is the easiest way
     * to reintroduce nested scrolling without tripping a check that only knows
     * about `LazyColumn` — which is exactly how a rule like this quietly stops
     * being enforced.
     */
    private fun scrollRegions(source: String): Int = listOf(
        "verticalScroll", "horizontalScroll",
        "LazyColumn", "LazyRow", "LazyVerticalGrid", "LazyHorizontalGrid",
    ).sumOf { Regex("\\b$it\\(").findAll(source).count() }

    @Test
    fun `every screen has at most one scroll region`() {
        for (screen in screens) {
            val regions = scrollRegions(source(screen))
            assertTrue(
                "$screen has $regions scroll regions — nested scrolling is what made the " +
                    "old control panel unusable",
                regions <= 1,
            )
        }
    }

    @Test
    fun `the camera screens do not scroll at all`() {
        // Recording and recognition put their controls on top of the preview at
        // fixed positions. Anything that scrolls there can be scrolled away at
        // the moment it is needed — and the user is across the room.
        for (screen in listOf("RecordScreen.kt", "UseScreen.kt")) {
            assertEquals(
                "$screen must not scroll: its controls sit over the live preview",
                0,
                scrollRegions(source(screen)),
            )
        }
    }

    @Test
    fun `only one composable places the camera preview`() {
        // Two call sites re-parent the shared PreviewView and crash with "The
        // specified child already has a parent" on the first navigation.
        val placements = uiDir.listFiles().orEmpty()
            .filter { it.extension == "kt" }
            .filter { it.readText().contains("AndroidView(factory = { previewView }") }
        assertEquals(
            "exactly one composable may place the PreviewView, found $placements",
            listOf("CameraPane.kt"),
            placements.map { it.name },
        )
    }

    /**
     * The removed action must not survive as a label anywhere the user can read
     * it.
     *
     * A source scan because the alternative is trusting that every screen was
     * checked by hand. `CreatorAction.RETIRED_IDS` deliberately still *names*
     * "Mark a highlight" so a stale mapping can explain itself — that is the one
     * place it belongs, and it is not in this package.
     */
    @Test
    fun `no screen offers a highlight control or counter`() {
        // String literals only, and only within one line — `highlight` is also
        // the overlay's name for tinting the skeleton, and the comments that
        // record *why* the action went are worth keeping.
        val literal = Regex("\"[^\"\\n]*[Hh]ighlight[^\"\\n]*\"")
        for (file in uiDir.listFiles().orEmpty().filter { it.extension == "kt" }) {
            for ((number, line) in file.readLines().withIndex()) {
                if (line.trimStart().startsWith("*") || line.trimStart().startsWith("//")) continue
                val quoted = literal.find(line)
                assertTrue(
                    "${file.name}:${number + 1} still shows highlight copy: ${quoted?.value}",
                    quoted == null,
                )
            }
        }
    }

    /**
     * The recognition screen never offers a bare "Stop".
     *
     * Two things on that screen can be stopped — gesture control and a video
     * recording — and a creator who taps "Stop" expecting the recording to end
     * and instead loses gesture control has lost the take.
     */
    @Test
    fun `the recognition screen names what it stops`() {
        val source = source("UseScreen.kt")
        val bare = Regex("Text\\(\\s*\"Stop\"").find(source)
        assertTrue("UseScreen.kt has a bare “Stop” button: ${bare?.value}", bare == null)
        assertTrue(
            "the stop control must name gesture control",
            source.contains("Stop gesture control"),
        )
    }

    /**
     * Only the landing page can start recognition.
     *
     * The recognition screen is reachable from exactly one place, and that place
     * is a button the user pressed. A navigation control that set `Screen.USE`
     * would put back the behaviour where *navigating* fires an action.
     */
    @Test
    fun `nothing but the Start button navigates to the recognition screen`() {
        val activity = File(uiDir, "MainActivity.kt")
        assertTrue("cannot find $activity", activity.isFile)
        val assignments = Regex("screen = Screen\\.USE").findAll(activity.readText()).count()
        assertEquals(
            "Screen.USE must be assigned from exactly one place (the Start button)",
            1,
            assignments,
        )
        // And the navigation bar routes through section heads, which can never be
        // the recognition page — NavigationTest pins that side.
        assertTrue(
            uiDir.listFiles().orEmpty()
                .filter { it.extension == "kt" && it.name != "MainActivity.kt" }
                .none { it.readText().contains("Screen.USE") }
        )
    }

    /**
     * Nothing covers the live preview except the shutter, and the shutter says
     * when it is on in a type that can be tested.
     *
     * Tapping *Start gesture control* used to leave a translucent white sheet
     * over the camera until the user navigated away and back — a shutter flash
     * whose "turn it off" line was cancelled before it ran. The wash was the only
     * full-screen background on either camera screen then, and it must stay the
     * only one: a scrim over the two screens whose whole content is the frame is
     * indistinguishable, while it is stuck, from the camera having died.
     *
     * `ShutterFlashTest` covers when the wash is on. This covers that it is still
     * the only thing that can be.
     */
    @Test
    fun `nothing covers the camera screens except the tested shutter wash`() {
        val wash = Regex("fillMaxSize\\(\\)\\s*\\.background\\(")
        // RecordScreen floats its controls over the frame too, and has no
        // business drawing over all of it.
        assertEquals(
            "RecordScreen.kt must not draw a full-screen wash over the preview",
            0,
            wash.findAll(source("RecordScreen.kt")).count(),
        )

        val use = source("UseScreen.kt")
        assertEquals(
            "the shutter is the only full-screen wash the recognition screen may draw",
            1,
            wash.findAll(use).count(),
        )
        // And its visibility has to come from the pure state machine, not from a
        // bare boolean a cancelled coroutine can strand.
        assertTrue(
            "the shutter wash must be driven by ShutterFlash, which pins when it clears",
            use.contains("ShutterFlash.entering(") && use.contains("flash.settled("),
        )
        assertTrue(
            "the flash must clear in a finally, or cancelling it leaves the camera covered",
            Regex("finally\\s*\\{[^}]*flash = flash\\.settled").containsMatchIn(use),
        )
    }

    @Test
    fun `the internal name for the no-command class never reaches the interface`() {
        // "_background" is a wire name. Users are shown the task it teaches.
        for (file in uiDir.listFiles().orEmpty().filter { it.extension == "kt" }) {
            val text = file.readText()
            val quoted = Regex("\"[^\"]*_background[^\"]*\"").find(text)
            assertTrue(
                "${file.name} puts the internal class name in a user-facing string: " +
                    "${quoted?.value}",
                quoted == null,
            )
        }
    }
}
