package dev.motionkey.training

import dev.motionkey.actions.CreatorAction
import dev.motionkey.gestures.GestureRegistry
import dev.motionkey.gestures.GestureSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The fingerprint decides when the installed model is out of date, so the test is
 * a list of every change a user can make that must invalidate it — and, just as
 * importantly, the ones that must not.
 *
 * Getting this wrong in either direction is bad: too lazy and recognition keeps
 * running a classifier trained on examples the user has replaced; too eager and
 * the user is sent on a two-minute round trip through upload, training and
 * download to change a word.
 *
 * It used to be too eager, in a specific and expensive way: the digest covered
 * the display name and the action id, so re-pointing a gesture marked the model
 * outdated. The classifier maps a landmark sequence to a class index — it has
 * never seen either field. The tests below marked `// mapping only` are the ones
 * that pin that.
 */
class DatasetFingerprintTest {

    private val slots = listOf(
        GestureSlot("quokka_flick", "Quokka flick", CreatorAction.TOGGLE_RECORDING),
        GestureSlot("lasso_spin", "Lasso spin", CreatorAction.TELEPROMPTER_NEXT),
    )

    private val clips = mapOf(
        GestureRegistry.BACKGROUND_NAME to listOf("demo_1.csv", "demo_2.csv", "demo_3.csv"),
        "quokka_flick" to listOf("demo_10.csv", "demo_11.csv"),
        "lasso_spin" to listOf("demo_20.csv"),
    )

    private fun fingerprint(
        slots: List<GestureSlot> = this.slots,
        clips: Map<String, List<String>> = this.clips,
    ) = DatasetFingerprint.of(slots) { clips[it].orEmpty() }

    // ------------------------------------------------- mapping only: no rebuild

    @Test
    fun `changing a gesture's action does not invalidate the model`() {
        // mapping only. This is the bug: it used to. The user changed which
        // action runs when class 2 wins, and the app asked them to retrain a
        // classifier that has never seen an action id.
        val repointed = listOf(slots[0].copy(action = CreatorAction.TAKE_PHOTO), slots[1])
        assertEquals(fingerprint(), fingerprint(slots = repointed))
    }

    @Test
    fun `renaming a gesture does not invalidate the model`() {
        // mapping only. The stored name is frozen at creation (see GestureSlot),
        // so a rename changes a label the user reads and nothing the trainer does.
        val relabelled = listOf(slots[0].copy(displayName = "Lasso spin deluxe"), slots[1])
        assertEquals(fingerprint(), fingerprint(slots = relabelled))
    }

    @Test
    fun `changing feedback preferences does not invalidate the model`() {
        // mapping only.
        val quiet = listOf(slots[0].copy(haptics = false, sound = false), slots[1])
        assertEquals(fingerprint(), fingerprint(slots = quiet))
    }

    @Test
    fun `no per-class digest moves for a mapping change either`() {
        // The gesture card reads the per-class digest, so if only the whole-
        // dataset digest were fixed the card would still cry stale.
        val repointed = listOf(
            slots[0].copy(displayName = "Renamed", action = CreatorAction.TAKE_PHOTO),
            slots[1],
        )
        val before = fingerprint()
        val after = fingerprint(slots = repointed)
        for (name in before.classes.keys) {
            assertEquals("class $name moved on a mapping change", before.forClass(name), after.forClass(name))
        }
    }

    // ----------------------------------------------- training data: do rebuild

    @Test
    fun `adding a gesture changes it`() {
        val more = slots + GestureSlot("third_thing", "Third thing", CreatorAction.TAKE_PHOTO)
        assertNotEquals(fingerprint(), fingerprint(slots = more))
    }

    @Test
    fun `deleting a gesture changes it`() {
        assertNotEquals(fingerprint(), fingerprint(slots = slots.dropLast(1)))
    }

    @Test
    fun `changing the stored class name changes it`() {
        // Not reachable by renaming any more, but it is the name the trainer
        // trains under, so if it ever moves the model is genuinely stale.
        val renamed = listOf(slots[0].copy(name = "quokka_flick_2"), slots[1])
        assertNotEquals(fingerprint(), fingerprint(slots = renamed))
    }

    @Test
    fun `adding a recording changes it`() {
        val more = clips + ("quokka_flick" to (clips["quokka_flick"]!! + "demo_12.csv"))
        assertNotEquals(fingerprint(), fingerprint(clips = more))
    }

    @Test
    fun `deleting a recording changes it`() {
        val fewer = clips + ("quokka_flick" to clips["quokka_flick"]!!.dropLast(1))
        assertNotEquals(fingerprint(), fingerprint(clips = fewer))
    }

    @Test
    fun `re-recording a gesture changes it`() {
        // Same count, different clips — the case a naive count would miss.
        val replaced = clips + ("quokka_flick" to listOf("demo_90.csv", "demo_91.csv"))
        assertNotEquals(fingerprint(), fingerprint(clips = replaced))
    }

    @Test
    fun `adding an everyday-movements clip changes it`() {
        val more = clips + (
            GestureRegistry.BACKGROUND_NAME to
                (clips[GestureRegistry.BACKGROUND_NAME]!! + "demo_4.csv")
            )
        assertNotEquals(fingerprint(), fingerprint(clips = more))
    }

    @Test
    fun `the everyday class is included even when it has no clips at all`() {
        // Otherwise "no everyday clips" and "some everyday clips" could collide,
        // which is the one dataset difference that breaks recognition outright.
        val without = clips - GestureRegistry.BACKGROUND_NAME
        assertNotEquals(fingerprint(), fingerprint(clips = without))
    }

    @Test
    fun `reordering the gesture slots changes it`() {
        // Slot order is class index order in the trained model, so it matters.
        assertNotEquals(fingerprint(), fingerprint(slots = slots.reversed()))
    }

    // ------------------------------------------------------------- mechanics

    @Test
    fun `the same dataset always produces the same fingerprint`() {
        assertEquals(fingerprint(), fingerprint())
    }

    @Test
    fun `it is a short stable hex digest`() {
        val value = fingerprint().all
        assertEquals(16, value.length)
        assertTrue(value.all { it in "0123456789abcdef" })
    }

    @Test
    fun `every class gets its own digest, so one edit does not stale them all`() {
        // The whole-dataset digest answers "rebuild?"; the per-class ones answer
        // "is *this* gesture in the model?", which is the question a gesture card
        // has to answer without implicating the two the user did not touch.
        val record = fingerprint()
        assertEquals(
            (listOf(GestureRegistry.BACKGROUND_NAME) + slots.map { it.name }).toSet(),
            record.classes.keys,
        )
        val reRecorded = clips + ("quokka_flick" to listOf("demo_77.csv"))
        val after = fingerprint(clips = reRecorded)
        assertNotEquals(record.forClass("quokka_flick"), after.forClass("quokka_flick"))
        assertEquals(record.forClass("lasso_spin"), after.forClass("lasso_spin"))
    }

    @Test
    fun `the record survives a round trip through the file it is stored in`() {
        val record = fingerprint()
        assertEquals(record, DatasetFingerprint.Record.decode(record.encode()))
    }

    @Test
    fun `anything that is not the current format decodes as unrecognizable`() {
        // Includes the v2 records written while display names and actions were
        // still mixed in: a v2 digest and a v3 digest over the same dataset are
        // different numbers, so comparing them would be meaningless. One honest
        // rebuild beats a silent mismatch.
        val old = DatasetFingerprint.Record.decode("fingerprint_v2\nall=0123456789abcdef")!!
        assertEquals(emptyMap<String, String>(), old.classes)
        assertNotEquals(fingerprint().all, old.all)
        assertNull(DatasetFingerprint.Record.decode(null))
        assertNull(DatasetFingerprint.Record.decode("   "))
    }

    @Test
    fun `clip order on disk does not matter`() {
        val shuffled = clips.mapValues { (_, names) -> names.reversed() }
        assertEquals(fingerprint(), fingerprint(clips = shuffled))
    }

    @Test
    fun `an empty dataset still has a fingerprint`() {
        val empty = DatasetFingerprint.of(emptyList()) { emptyList() }
        assertEquals(16, empty.all.length)
        assertNotEquals(fingerprint(), empty)
    }
}

/** How the fingerprint comparison is turned into what the user is told. */
class ModelFreshnessTest {

    private fun record(all: String) = DatasetFingerprint.Record(all, emptyMap())

    @Test
    fun `no model installed means there is nothing to run`() {
        val freshness = ModelFreshness.of(modelInstalled = false, recorded = null, current = record("abc"))
        assertEquals(ModelFreshness.NONE, freshness)
        assertFalse(freshness.usable)
    }

    @Test
    fun `a model with no fingerprint is the bundled sample, not the user's`() {
        // Nothing readable on file — the bundled asset model, or a build from
        // before fingerprints existed.
        for (recorded in listOf(null, "", "   ")) {
            assertEquals(
                ModelFreshness.BUNDLED,
                ModelFreshness.of(
                    modelInstalled = true,
                    recorded = DatasetFingerprint.Record.decode(recorded),
                    current = record("abc"),
                ),
            )
        }
    }

    @Test
    fun `a matching fingerprint is current`() {
        val freshness = ModelFreshness.of(true, recorded = record("abc"), current = record("abc"))
        assertEquals(ModelFreshness.CURRENT, freshness)
        assertTrue(freshness.usable)
        assertFalse(freshness.stale)
    }

    @Test
    fun `a different fingerprint is outdated and says to rebuild`() {
        val freshness = ModelFreshness.of(true, recorded = record("abc"), current = record("def"))
        assertEquals(ModelFreshness.OUTDATED, freshness)
        assertTrue(freshness.usable)
        assertTrue(freshness.stale)
        // Worded for what actually causes it now: examples, not "gestures",
        // which a user reasonably reads as including the name and the action.
        assertEquals("Your examples changed", freshness.headline)
        assertTrue(freshness.detail.contains("Rebuild the model"))
    }

    @Test
    fun `the bundled model is also flagged as needing a build`() {
        assertTrue(ModelFreshness.BUNDLED.stale)
        assertTrue(ModelFreshness.BUNDLED.usable)
    }

    @Test
    fun `every state has something to say`() {
        for (freshness in ModelFreshness.entries) {
            assertTrue(freshness.headline.isNotBlank())
            assertTrue(freshness.detail.isNotBlank())
        }
    }
}
