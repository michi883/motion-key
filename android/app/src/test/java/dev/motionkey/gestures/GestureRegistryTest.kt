package dev.motionkey.gestures

import dev.motionkey.actions.CreatorAction
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Gesture names come from the user, so this is where "anything you like" is
 * turned into something the pipeline can carry — and where the few rules that
 * do exist (unique, not reserved, at most three) are enforced.
 */
class GestureRegistryTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun registry() = GestureRegistry(File(temp.root, "gestures.json"))

    private fun errorOf(result: Result<*>): NameError? =
        GestureRegistry.errorOf(result.exceptionOrNull()!!)

    @Test
    fun `accepts an arbitrary user-invented name`() {
        val slot = registry().add("Wave hello!", CreatorAction.TOGGLE_RECORDING).getOrThrow()
        assertEquals("wave_hello", slot.name)
        assertEquals("Wave hello!", slot.displayName)
        assertEquals(CreatorAction.TOGGLE_RECORDING, slot.action)
    }

    @Test
    fun `slugify makes machine-safe names the trainer will accept`() {
        assertEquals("wave_hello", GestureRegistry.slugify("Wave hello"))
        assertEquals("rock_on", GestureRegistry.slugify("  Rock  on!!  "))
        assertEquals("peace2", GestureRegistry.slugify("Peace2"))
        assertEquals("a", GestureRegistry.slugify("A"))
        assertEquals("", GestureRegistry.slugify("!!!"))
        // Matches GESTURE_NAME_RE in trainer/motionkey_trainer/data.py.
        val pattern = Regex("^[a-z0-9][a-z0-9_]{0,39}$")
        for (input in listOf("Wave hello", "Thumbs   up", "go-go GO", "über cool 7")) {
            val slug = GestureRegistry.slugify(input)
            assertTrue("$input -> $slug", pattern.matches(slug))
        }
    }

    @Test
    fun `rejects an empty name`() {
        assertEquals(NameError.Empty, errorOf(registry().add("   ", CreatorAction.TELEPROMPTER_NEXT)))
    }

    @Test
    fun `rejects a name that slugifies to nothing`() {
        assertEquals(
            NameError.Unusable,
            errorOf(registry().add("!!!", CreatorAction.TELEPROMPTER_NEXT)),
        )
    }

    @Test
    fun `rejects names reserved for the no-command class`() {
        val reserved = listOf(
            "_background", "background", "No command", "no-command", "no_command", "none",
        )
        for (name in reserved) {
            val registry = registry()
            assertEquals(
                "should have rejected $name",
                NameError.Reserved,
                errorOf(registry.add(name, CreatorAction.TELEPROMPTER_NEXT)),
            )
        }
    }

    @Test
    fun `rejects duplicates, including ones that only collide after slugify`() {
        val registry = registry()
        registry.add("Wave hello", CreatorAction.TOGGLE_RECORDING).getOrThrow()
        assertEquals(
            NameError.Duplicate,
            errorOf(registry.add("wave  HELLO", CreatorAction.TELEPROMPTER_NEXT)),
        )
        assertEquals(1, registry.slots().size)
    }

    @Test
    fun `caps the number of custom gestures`() {
        val registry = registry()
        for (i in 1..GestureRegistry.MAX_SLOTS) {
            registry.add("Gesture $i", CreatorAction.entries[i % CreatorAction.entries.size])
                .getOrThrow()
        }
        assertTrue(registry.isFull())
        assertEquals(
            NameError.TooMany,
            errorOf(registry.add("One more", CreatorAction.TELEPROMPTER_NEXT)),
        )
        assertEquals(GestureRegistry.MAX_SLOTS, registry.slots().size)
    }

    @Test
    fun `the no-command class never occupies a slot`() {
        val registry = registry()
        // Recording no-command clips does not touch the registry at all.
        assertNull(registry.find(GestureRegistry.BACKGROUND_NAME))
        for (i in 1..GestureRegistry.MAX_SLOTS) {
            registry.add("G$i", CreatorAction.TOGGLE_RECORDING).getOrThrow()
        }
        assertEquals(GestureRegistry.MAX_SLOTS, registry.slots().size)
        assertNull(registry.find(GestureRegistry.BACKGROUND_NAME))
    }

    @Test
    fun `update changes the display name but never the stored one`() {
        // The stored name is the class the model trains under and the directory
        // the recordings live in. Freezing it is what makes a rename free: no
        // files move, and the classifier stays valid.
        val registry = registry()
        registry.add("Wave hello", CreatorAction.TOGGLE_RECORDING).getOrThrow()
        val slot = registry
            .update("wave_hello", "Big wave", CreatorAction.TELEPROMPTER_NEXT)
            .getOrThrow()
        assertEquals("wave_hello", slot.name)
        assertEquals("Big wave", slot.displayName)
        assertEquals(CreatorAction.TELEPROMPTER_NEXT, slot.action)
    }

    @Test
    fun `update can change only the action`() {
        val registry = registry()
        registry.add("Wave hello", CreatorAction.TOGGLE_RECORDING).getOrThrow()
        val slot = registry
            .update("wave_hello", "Wave hello", CreatorAction.TELEPROMPTER_NEXT)
            .getOrThrow()
        assertEquals("wave_hello", slot.name)
        assertEquals(CreatorAction.TELEPROMPTER_NEXT, slot.action)
    }

    @Test
    fun `update rejects a name another slot already uses`() {
        val registry = registry()
        registry.add("Wave", CreatorAction.TOGGLE_RECORDING).getOrThrow()
        registry.add("Point", CreatorAction.TELEPROMPTER_NEXT).getOrThrow()
        assertEquals(
            NameError.Duplicate,
            errorOf(registry.update("point", "Wave", CreatorAction.TELEPROMPTER_NEXT)),
        )
    }

    @Test
    fun `remove frees a slot`() {
        val registry = registry()
        for (i in 1..GestureRegistry.MAX_SLOTS) {
            registry.add("G$i", CreatorAction.TOGGLE_RECORDING).getOrThrow()
        }
        assertTrue(registry.remove("g2"))
        assertFalse(registry.isFull())
        registry.add("Replacement", CreatorAction.TELEPROMPTER_NEXT).getOrThrow()
        assertEquals(listOf("g1", "g3", "replacement"), registry.slots().map { it.name }.sorted())
    }

    @Test
    fun `slots survive a restart`() {
        val file = File(temp.root, "gestures.json")
        GestureRegistry(file).apply {
            add("Wave \"hello\"", CreatorAction.TELEPROMPTER_NEXT).getOrThrow()
            add("Fist bump", CreatorAction.TAKE_PHOTO).getOrThrow()
        }
        val reloaded = GestureRegistry(file).slots()
        assertEquals(2, reloaded.size)
        assertEquals("Wave \"hello\"", reloaded[0].displayName) // quotes survive the round trip
        assertEquals("wave_hello", reloaded[0].name)
        assertEquals(CreatorAction.TELEPROMPTER_NEXT, reloaded[0].action)
        assertEquals(CreatorAction.TAKE_PHOTO, reloaded[1].action)
    }

    @Test
    fun `the photo countdown round-trips, and an older registry gets the default`() {
        val file = File(temp.root, "gestures.json")
        GestureRegistry(file).apply {
            add("Counted", CreatorAction.TAKE_PHOTO).getOrThrow()
            add("Instant", CreatorAction.TAKE_PHOTO, photoCountdown = false).getOrThrow()
        }
        val reloaded = GestureRegistry(file).slots()
        assertTrue("the default is to count the user in", reloaded[0].photoCountdown)
        assertFalse(reloaded[1].photoCountdown)

        // A registry written before the setting existed has no such key. Those
        // slots must land on the default rather than on "off", which is why the
        // reader tests for "false" rather than for "true".
        file.writeText(
            """[
              {"name": "older", "display_name": "Older", "action": "TAKE_PHOTO",
               "haptics": "true", "sound": "true"}
            ]"""
        )
        val older = GestureRegistry(file).slots().single()
        assertNull(GestureRegistry(file).loadError)
        assertTrue("a slot from before the setting must count in", older.photoCountdown)
    }

    @Test
    fun `a corrupt registry file does not crash the app`() {
        val file = File(temp.root, "gestures.json")
        file.writeText("{not json at all")
        assertTrue(GestureRegistry(file).slots().isEmpty())
    }

    @Test
    fun `clearing forgets every slot and survives a reload`() {
        // "Reset everything" has to leave a first-launch app behind, including
        // after a restart — a registry file that comes back is the reset failing
        // silently, which is exactly the class of bug this file has had before.
        val file = temp.newFile("gestures.json")
        val registry = GestureRegistry(file)
        registry.add("One", CreatorAction.TOGGLE_RECORDING)
        registry.add("Two", CreatorAction.TELEPROMPTER_NEXT)
        assertEquals(2, registry.slots().size)

        registry.clear()

        assertEquals(emptyList<GestureSlot>(), registry.slots())
        assertNull(registry.loadError)
        assertEquals(emptyList<GestureSlot>(), GestureRegistry(file).slots())
    }
}
