package dev.motionkey.actions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gesture control shows the creator state the user's gestures can actually reach,
 * and nothing else.
 *
 * The bug this prevents: someone whose three gestures all take photos was shown a
 * recording timer, a take number, a highlight tally and a teleprompter, none of
 * which anything they had configured could move. Four rows of interface asserting
 * state that could not change, next to the one row that could.
 */
class CreatorSectionsTest {

    @Test
    fun `a photo-only configuration shows only photos`() {
        val sections = CreatorSections.of(listOf(CreatorAction.TAKE_PHOTO))

        assertTrue(sections.photos)
        assertFalse("a recording timer nothing can start", sections.recording)
        assertFalse("a teleprompter nothing controls", sections.teleprompter)
    }

    @Test
    fun `a recording configuration shows only recording`() {
        val sections = CreatorSections.of(listOf(CreatorAction.TOGGLE_RECORDING))

        assertTrue(sections.recording)
        assertFalse(sections.photos)
        assertFalse(sections.teleprompter)
    }

    @Test
    fun `a teleprompter configuration shows only the script`() {
        val sections = CreatorSections.of(listOf(CreatorAction.TELEPROMPTER_NEXT))

        assertTrue(sections.teleprompter)
        assertFalse(sections.recording)
        assertFalse(sections.photos)
    }

    @Test
    fun `no gestures means no creator surface at all`() {
        assertTrue(CreatorSections.of(emptyList()).isEmpty)
        assertTrue(CreatorSections.NONE.isEmpty)
        assertFalse(CreatorSections.ALL.isEmpty)
    }

    @Test
    fun `a gesture with no usable action contributes no section`() {
        // A slot whose stored action this build removed resolves to null. It must
        // not light anything up: drawing a photo row for a gesture that fires
        // nothing promises exactly what the Control screen is there to warn about.
        assertTrue(CreatorSections.of(listOf(null)).isEmpty)
        assertEquals(
            CreatorSections.of(listOf(CreatorAction.TAKE_PHOTO)),
            CreatorSections.of(listOf(CreatorAction.TAKE_PHOTO, null)),
        )
    }

    @Test
    fun `every action turns on exactly one section`() {
        // Keeps the mapping honest as the catalog changes: a new action that
        // lights up nothing would be invisible while gesture control is running.
        for (action in CreatorAction.entries) {
            val sections = CreatorSections.of(listOf(action))
            val on = listOf(
                sections.photos,
                sections.recording,
                sections.teleprompter,
            ).count { it }
            assertEquals("$action lights up $on sections", 1, on)
        }
    }

    @Test
    fun `there is exactly one section per action and no more`() {
        // The invariant that replaced CreatorSections.warning. A section with no
        // action behind it is a row of state nothing can change; an action with
        // no section is a shortcut whose effect is invisible. Everything on
        // together is exactly the catalog.
        assertEquals(
            CreatorSections.ALL,
            CreatorSections.of(CreatorAction.entries),
        )
    }

    @Test
    fun `duplicate bindings collapse`() {
        // Two gestures can share an action; that is one section, not two.
        val sections = CreatorSections.of(
            listOf(CreatorAction.TAKE_PHOTO, CreatorAction.TAKE_PHOTO)
        )
        assertEquals(CreatorSections.of(listOf(CreatorAction.TAKE_PHOTO)), sections)
    }
}
