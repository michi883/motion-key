package dev.motionkey.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rules that keep the screens thin, checked against their source.
 *
 * Information density is not a value any runtime assertion can reach: a screen
 * does not know how much it is saying, and a Compose test would happily render
 * four paragraphs and report success. But the *sources* know — a paragraph on a
 * screen is a long string literal in a Kotlin file, an explanation that was
 * supposed to move into help is a reference to the constant it used to read
 * from, and a developer setting that leaked back into the workflow is a text
 * field in the wrong file.
 *
 * A source scan is a blunt instrument. It is also the only thing that fails on
 * the commit that reintroduces the wall of text, rather than on a screenshot
 * three weeks later — which is how this app grew the wall the first time.
 */
class InterfaceDensityTest {

    private val uiDir = File("src/main/java/dev/motionkey/ui")

    private fun source(name: String): String {
        val file = File(uiDir, name)
        assertTrue("cannot find $file — did the ui package move?", file.isFile)
        return file.readText()
    }

    /**
     * The source with its comments removed.
     *
     * Every rule here is about what reaches the screen, and the KDoc on these
     * files is largely a record of the copy that *used* to be on it — which is
     * worth keeping and would otherwise trip every ban this suite applies.
     */
    private fun code(name: String): String = source(name)
        .lineSequence()
        .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }
        .joinToString("\n")

    /** Every user-visible string literal in a file, comments and code excluded. */
    private fun literals(source: String): List<String> =
        source.lineSequence()
            .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }
            .flatMap { Regex("\"([^\"\\\\\\n]{2,})\"").findAll(it) }
            .map { it.groupValues[1] }
            // Interpolations are values, not copy: "${item.label}, 5 min ago"
            // is one label, and the full stop inside a filename is not a
            // sentence break.
            .map { Regex("\\$\\{[^}]*\\}").replace(it, "×") }
            // Not copy: identifiers, format specifiers, resource-ish names.
            .filterNot { it.startsWith("http") || it.contains("dev.motionkey") }
            .filter { it.any(Char::isWhitespace) || it.length > 12 }
            .toList()

    /** The pages a user passes through in a normal session. */
    private val workflowScreens = listOf(
        "GestureListScreen.kt",
        "GestureSetupScreen.kt",
        "RecordScreen.kt",
        "BuildScreen.kt",
        "ControlScreen.kt",
        "UseScreen.kt",
        "MediaScreen.kt",
    )

    @Test
    fun `no workflow screen carries a paragraph`() {
        // The screens used to open with two-sentence introductions, carry
        // rationale cards mid-page, and close with advisory notes under the
        // primary button. All of it accurate and all of it read once. Anything
        // that long now belongs to a HelpTopic.
        for (screen in workflowScreens) {
            for (literal in literals(source(screen))) {
                assertTrue(
                    "$screen still says: “$literal” — that belongs in help",
                    literal.length <= MAX_ON_SCREEN_SENTENCE,
                )
            }
        }
    }

    @Test
    fun `no workflow screen strings two sentences together`() {
        // The other shape a paragraph takes: three short sentences in one
        // literal, which slips under a length limit and reads exactly the same.
        // Errors are exempt — resolving one is the case where an explanation is
        // required rather than optional.
        for (screen in workflowScreens) {
            for (literal in literals(source(screen))) {
                val sentences = literal.count { it == '.' }
                assertTrue(
                    "$screen packs $sentences sentences into “$literal”",
                    sentences <= 1,
                )
            }
        }
    }

    @Test
    fun `the accidental-trigger rationale is not on the Teach screen`() {
        // The card names the benefit and carries a `?`. The reason it matters
        // and the four things to record are in HelpTopic.EVERYDAY — the whole
        // point of the card being three lines instead of nine.
        val teach = code("GestureListScreen.kt")
        assertTrue(
            "the everyday card must not print its own examples",
            !teach.contains("EVERYDAY_EXAMPLES"),
        )
        assertTrue(
            "the everyday card must offer help",
            teach.contains("HelpTopic.EVERYDAY"),
        )
    }

    @Test
    fun `the everyday session is titled with the card that opened it`() {
        // Tapping "Prevent accidental triggers" and landing on a screen headed
        // "Everyday movements" reads as having opened the wrong thing.
        // BACKGROUND_DISPLAY_NAME is the *class* name and belongs where a class
        // name is wanted, not on the guided session.
        val activity = code("MainActivity.kt")
        val open = activity.substringAfter("recordEveryday = {").substringBefore("},")
        assertTrue("the session must carry the card's own title", open.contains("EVERYDAY_TITLE"))
        assertTrue(
            "the session must not be titled with the class name",
            !open.contains("BACKGROUND_DISPLAY_NAME"),
        )
    }

    @Test
    fun `gesture setup opens away from the list`() {
        // It used to unfold inside the list, pushing everything below it off
        // screen. The list must not know how to draw it.
        val teach = code("GestureListScreen.kt")
        assertTrue(
            "the gesture list must not embed the setup form",
            !teach.contains("GestureSetupScreen("),
        )
        assertTrue(
            "the list only asks for the editor to be opened",
            teach.contains("openEditor"),
        )
    }

    @Test
    fun `the gesture card carries the mapping, the count and nothing else`() {
        // Name, action, examples, readiness, one button, an overflow. The
        // sentences that used to sit between them — where the installed model
        // stands on this gesture, what a re-record preserves, what a mapping
        // change does not invalidate — are in help and in the confirmations.
        val teach = code("GestureListScreen.kt")
        for (banned in listOf(
            "In your model",
            "Not in your model",
            "Examples changed",
            "Test action",
            "does not require",
            "nothing needs rebuilding",
        )) {
            assertTrue("the gesture card still says “$banned”", !teach.contains(banned))
        }
    }

    @Test
    fun `every main screen offers help`() {
        for (screen in workflowScreens) {
            assertTrue(
                "$screen has no help button",
                source(screen).contains("HelpButton("),
            )
        }
    }

    @Test
    fun `the primary action is pinned outside the scroll region`() {
        // "Visible without scrolling" has one structural signature: the scrolling
        // part is weighted and the action sits outside it. A primary button
        // inside the scroll is a primary button that can be scrolled away, which
        // on a screen operated from across a room is a primary button that does
        // not exist.
        for (screen in listOf("ControlScreen.kt", "BuildScreen.kt", "GestureSetupScreen.kt")) {
            val text = source(screen)
            assertTrue("$screen does not scroll at all", text.contains("verticalScroll"))
            assertTrue(
                "$screen must weight its scroll region so the action can be pinned",
                text.contains(".weight(1f)"),
            )
        }
    }

    @Test
    fun `developer settings are only in Advanced`() {
        // The training server URL was a collapsible card on the build page, so a
        // creator teaching a gesture passed a server address on the way. Removing
        // the model was in the same overflow menu as resetting everything.
        val advanced = "AdvancedScreen.kt"
        for (file in uiDir.listFiles().orEmpty().filter { it.extension == "kt" }) {
            if (file.name == advanced) continue
            assertTrue(
                "${file.name} still edits the server URL",
                !code(file.name).contains("Server URL"),
            )
        }
        assertTrue(source(advanced).contains("Server URL"))
        assertTrue(source(advanced).contains("Remove installed model"))
    }

    @Test
    fun `every animated surface honours reduced motion`() {
        // Pulses, blinks and slides are all decoration on states the words
        // already carry, so a phone that has asked every screen to sit still
        // gets one. A new animation that skips the check is the failure this
        // catches — it looks fine to whoever wrote it.
        for (file in uiDir.listFiles().orEmpty().filter { it.extension == "kt" }) {
            val text = file.readText()
            val animates = text.contains("rememberInfiniteTransition(") ||
                text.contains("AnimatedContent(")
            if (!animates) continue
            assertTrue(
                "${file.name} animates without consulting rememberReducedMotion",
                text.contains("rememberReducedMotion"),
            )
        }
    }

    @Test
    fun `glyph-only controls carry a screen-reader label`() {
        // The redesign added several controls whose whole label is a symbol —
        // `?`, `•••`, `＋`. Each is a real target on a screen someone may be
        // driving entirely by TalkBack.
        val glyphs = listOf("\"•••\"", "\"?\"", "\"＋\"")
        for (file in uiDir.listFiles().orEmpty().filter { it.extension == "kt" }) {
            val text = file.readText()
            if (glyphs.none { text.contains(it) }) continue
            assertTrue(
                "${file.name} has a glyph-only control with no contentDescription",
                text.contains("contentDescription"),
            )
        }
    }

    @Test
    fun `the media screen leads with pictures and has an empty state`() {
        val media = code("MediaScreen.kt")
        assertTrue("no empty state", media.contains("No media yet"))
        assertTrue("the empty state must offer a way on", media.contains("Go to gesture control"))
        // The storage and privacy notes moved into help. They are the claim the
        // whole app rests on and they still need saying — just not in grey type
        // above a photo grid, where they were read by nobody.
        for (banned in listOf("STORAGE_NOTE", "SHARE_NOTE", "SAVED_IN_APP")) {
            assertTrue("MediaScreen.kt still prints $banned", !media.contains(banned))
        }
    }

    @Test
    fun `gesture control clears the previous session before it draws anything`() {
        // The creator surface is one session's evidence, never all of history: a
        // photo count from twenty minutes ago is indistinguishable on screen from
        // one produced a second ago. The reset has to happen before the pipeline
        // starts, or there is a frame with a stale count over a live preview.
        val activity = source("MainActivity.kt")
        val reset = activity.indexOf("engine.studio.reset()")
        val start = activity.indexOf("engine.start()")
        assertTrue("the studio is never reset on entry", reset > 0)
        assertTrue("the studio must be cleared before the pipeline starts", reset < start)
    }

    @Test
    fun `the build screen shows stages, not metrics`() {
        val build = code("BuildScreen.kt")
        assertTrue("the three stages are the screen", build.contains("BuildTimeline("))
        assertTrue("metrics need a way in", build.contains("View details"))
        assertEquals(
            "the readiness table must be behind View details",
            1,
            Regex("ReadinessDetails\\(").findAll(build).count(),
        )
    }

    private companion object {
        /**
         * About a line and a half at the app's body size on a Pixel.
         *
         * Not a style preference: a string longer than this cannot be taken in
         * during the two seconds a screen gets before the user starts acting,
         * which is the whole premise of the redesign.
         */
        const val MAX_ON_SCREEN_SENTENCE = 72
    }
}
