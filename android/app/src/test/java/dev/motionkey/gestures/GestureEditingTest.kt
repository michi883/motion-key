package dev.motionkey.gestures

import dev.motionkey.actions.CreatorAction
import dev.motionkey.capture.DemoLibrary
import dev.motionkey.training.DatasetFingerprint
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * What each of the three gesture-card actions actually does to the user's data.
 *
 * The card used to offer "Edit", "Delete" and "Clear examples" in a row, equally
 * weighted, and nothing said which of them destroyed what. These are the
 * guarantees the wording promises, checked against the registry, the recordings
 * and the training fingerprint together — because the promise is about all three:
 *
 *  - **Change name or action** keeps every recording *and the trained model*.
 *  - **Re-record examples** keeps the name and the action, and needs a rebuild.
 *  - **Delete gesture** removes all three, and needs a rebuild.
 */
class GestureEditingTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun registry() = GestureRegistry(File(temp.root, "gestures.json"))

    private fun library() = DemoLibrary(File(temp.root, "demos"))

    private fun record(library: DemoLibrary, className: String, count: Int) {
        repeat(count) {
            val clip = library.newClip(className)
            clip.parentFile?.mkdirs()
            clip.writeText("stub\n")
        }
    }

    private fun fingerprint(registry: GestureRegistry, library: DemoLibrary) =
        DatasetFingerprint.of(registry.slots()) { name ->
            library.clips(name).map { it.name }
        }

    @Test
    fun `renaming a gesture keeps its recordings where they are`() {
        val registry = registry()
        val library = library()
        val slot = registry.add("Quokka flick", CreatorAction.TOGGLE_RECORDING).getOrThrow()
        record(library, slot.name, 5)

        val renamed = registry.update(slot.name, "Lasso spin", slot.action!!).getOrThrow()

        assertEquals("Lasso spin", renamed.displayName)
        // The stored name is frozen at creation. Nothing moved on disk, which is
        // what makes a rename free: no directory shuffle to get wrong, and no
        // change to the class name the model was trained under.
        assertEquals("quokka_flick", renamed.name)
        assertEquals(5, library.count("quokka_flick"))
        assertEquals(listOf("quokka_flick"), library.classesWithClips())
    }

    @Test
    fun `renaming a gesture does not invalidate the trained model`() {
        val registry = registry()
        val library = library()
        val slot = registry.add("Quokka flick", CreatorAction.TOGGLE_RECORDING).getOrThrow()
        record(library, slot.name, 5)
        val before = fingerprint(registry, library)

        registry.update(slot.name, "Lasso spin", slot.action!!).getOrThrow()

        assertEquals(before, fingerprint(registry, library))
    }

    @Test
    fun `repointing the action keeps the name, the recordings and the model`() {
        val registry = registry()
        val library = library()
        val slot = registry.add("Quokka flick", CreatorAction.TOGGLE_RECORDING).getOrThrow()
        record(library, slot.name, 4)
        val before = fingerprint(registry, library)

        val updated = registry.update(slot.name, slot.displayName, CreatorAction.TAKE_PHOTO)
            .getOrThrow()

        assertEquals(CreatorAction.TAKE_PHOTO, updated.action)
        assertEquals("Quokka flick", updated.displayName)
        assertEquals(4, library.count(slot.name))
        // The whole point: this is a lookup-table edit, not a training input.
        assertEquals(before, fingerprint(registry, library))
    }

    @Test
    fun `changing feedback preferences does not invalidate the model`() {
        val registry = registry()
        val library = library()
        val slot = registry.add("Quokka flick", CreatorAction.TAKE_PHOTO).getOrThrow()
        record(library, slot.name, 4)
        val before = fingerprint(registry, library)

        val quiet = registry
            .update(slot.name, slot.displayName, slot.action!!, haptics = false, sound = false)
            .getOrThrow()

        assertFalse(quiet.haptics)
        assertFalse(quiet.sound)
        assertEquals(before, fingerprint(registry, library))
    }

    @Test
    fun `changes survive a restart of the app`() {
        val file = File(temp.root, "gestures.json")
        GestureRegistry(file).also {
            val slot = it.add("Quokka flick", CreatorAction.TOGGLE_RECORDING).getOrThrow()
            it.update(slot.name, "Palm push", CreatorAction.TELEPROMPTER_NEXT, sound = false)
        }

        val reloaded = GestureRegistry(file).slots().single()

        assertEquals("Palm push", reloaded.displayName)
        assertEquals(CreatorAction.TELEPROMPTER_NEXT, reloaded.action)
        assertFalse(reloaded.sound)
        assertTrue(reloaded.haptics)
        // And the class name it trains under is still the original one, so a
        // model built before the rename still matches it.
        assertEquals("quokka_flick", reloaded.name)
    }

    @Test
    fun `re-recording replaces the examples and invalidates the model`() {
        // What the Activity does on a confirmed re-record: drop the class's
        // recordings, leave the slot alone, and open a session at zero. This one
        // *does* need a rebuild — the classifier's inputs actually changed.
        val registry = registry()
        val library = library()
        val slot = registry.add("Quokka flick", CreatorAction.TELEPROMPTER_NEXT).getOrThrow()
        record(library, slot.name, 6)
        val before = fingerprint(registry, library)

        library.deleteAll(slot.name)

        assertEquals(0, library.count(slot.name))
        val kept = registry.slots().single()
        assertEquals("Quokka flick", kept.displayName)
        assertEquals(CreatorAction.TELEPROMPTER_NEXT, kept.action)
        assertFalse(before == fingerprint(registry, library))

        // And recording again starts a fresh set under the same gesture.
        record(library, slot.name, 2)
        assertEquals(2, library.count(slot.name))
    }

    @Test
    fun `deleting a gesture removes it, its examples and its action mapping`() {
        val registry = registry()
        val library = library()
        val slot = registry.add("Quokka flick", CreatorAction.TOGGLE_RECORDING).getOrThrow()
        val other = registry.add("Palm push", CreatorAction.TAKE_PHOTO).getOrThrow()
        record(library, slot.name, 3)
        record(library, other.name, 2)
        val before = fingerprint(registry, library)

        assertTrue(registry.remove(slot.name))
        library.deleteAll(slot.name)

        assertEquals(listOf(other.name), registry.slots().map { it.name })
        assertEquals(0, library.count(slot.name))
        // The gesture next to it is untouched — a delete must not take a
        // neighbour's takes with it.
        assertEquals(2, library.count(other.name))
        assertFalse(registry.slots().any { it.action == CreatorAction.TOGGLE_RECORDING })
        // A class disappeared from the model's output, so this needs a rebuild.
        assertFalse(before == fingerprint(registry, library))
    }

    @Test
    fun `renaming onto another gesture's name is refused and changes nothing`() {
        val registry = registry()
        val library = library()
        val first = registry.add("Quokka flick", CreatorAction.TOGGLE_RECORDING).getOrThrow()
        registry.add("Palm push", CreatorAction.TAKE_PHOTO).getOrThrow()
        record(library, first.name, 3)

        val result = registry.update(first.name, "Palm push", first.action!!)

        assertTrue(result.isFailure)
        assertEquals(NameError.Duplicate, GestureRegistry.errorOf(result.exceptionOrNull()!!))
        assertEquals(3, library.count(first.name))
        assertEquals("Quokka flick", registry.find(first.name)!!.displayName)
    }

    @Test
    fun `reusing a freed-up name is allowed and does not collide on disk`() {
        // Rename "Fist" to "Wave", then create a new "Fist". Both display names
        // are distinct, but they slugify the same — and the old slot still owns
        // `fist`. Refusing here would reject a name that is nowhere on screen.
        val registry = registry()
        val first = registry.add("Fist", CreatorAction.TAKE_PHOTO).getOrThrow()
        registry.update(first.name, "Wave", CreatorAction.TAKE_PHOTO).getOrThrow()

        val second = registry.add("Fist", CreatorAction.TELEPROMPTER_NEXT).getOrThrow()

        assertEquals("fist", first.name)
        assertFalse("the two must not share a directory", second.name == first.name)
        assertEquals(2, registry.slots().size)
    }

    @Test
    fun `the confirmation names what changed`() {
        val registry = registry()
        val slot = registry.add("Quokka flick", CreatorAction.TAKE_PHOTO).getOrThrow()

        val repointed = registry
            .update(slot.name, "Quokka flick", CreatorAction.TELEPROMPTER_NEXT).getOrThrow()
        assertEquals("“Quokka flick” now advances the teleprompter", repointed.changeNote(slot))

        val renamed = registry
            .update(slot.name, "Lasso spin", CreatorAction.TELEPROMPTER_NEXT).getOrThrow()
        assertEquals("“Quokka flick” is now called “Lasso spin”", renamed.changeNote(repointed))
    }
}
