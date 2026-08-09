package dev.motionkey.training

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Starting over, described before it happens.
 *
 * "Reset" could reasonably mean any of six things here — the gestures, the
 * recordings, the photos and videos the gestures captured, the installed model,
 * the metadata, or the server's copy of the dataset — and afterwards there is no
 * way to check which of them went. So the confirmation lists all six every time,
 * including the ones with nothing to remove, and this suite pins that.
 */
class ResetPlanTest {

    @Test
    fun `resetting everything lists all six kinds, always`() {
        val plan = ResetPlan.everything(
            gestures = 3,
            examples = 21,
            captures = 4,
            modelInstalled = true,
            hasFingerprint = true,
            serverSession = "abc123",
        )
        assertEquals(
            listOf(
                "Custom gestures",
                "Recorded examples",
                "Captured photos and videos",
                "Installed model",
                "Local metadata",
                "Server training session",
            ),
            plan.items.map { it.label },
        )
        assertTrue(plan.items.all { it.present })
        assertFalse(plan.empty)
        assertEquals("Reset everything", plan.confirmLabel)
    }

    @Test
    fun `the counts are the user's own, not a vague warning`() {
        val plan = ResetPlan.everything(
            gestures = 2,
            examples = 17,
            captures = 5,
            modelInstalled = true,
            hasFingerprint = true,
            serverSession = "sess-9",
        )
        val detail = plan.items.joinToString("\n") { it.detail }
        assertTrue(detail.contains("2 gestures"))
        assertTrue(detail.contains("17 recordings"))
        assertTrue(detail.contains("sess-9"))
    }

    @Test
    fun `one of a thing is not called one things`() {
        val plan = ResetPlan.everything(
            gestures = 1,
            examples = 1,
            captures = 1,
            modelInstalled = false,
            hasFingerprint = false,
            serverSession = null,
        )
        val detail = plan.items.joinToString("\n") { it.detail }
        assertTrue(detail.contains("1 gesture and"))
        assertTrue(detail.contains("1 recording,"))
        assertTrue(detail.contains("1 capture "))
    }

    @Test
    fun `kinds with nothing to remove stay on the list, marked absent`() {
        // The list is the same shape every time, so a missing line never has to
        // be noticed to be understood.
        val plan = ResetPlan.everything(
            gestures = 0,
            examples = 0,
            captures = 0,
            modelInstalled = false,
            hasFingerprint = false,
            serverSession = null,
        )
        assertEquals(6, plan.items.size)
        assertTrue(plan.items.none { it.present })
        assertTrue(plan.empty)
        assertTrue(plan.removed.isEmpty())
        for (item in plan.items) {
            assertTrue("${item.label} says nothing", item.detail.isNotBlank())
        }
    }

    @Test
    fun `an installed model always implies metadata to remove`() {
        // A model without a fingerprint is the bundled one — it still has a class
        // table on disk, and leaving that behind is how a reset half-works.
        val plan = ResetPlan.everything(
            gestures = 0,
            examples = 0,
            captures = 0,
            modelInstalled = true,
            hasFingerprint = false,
            serverSession = null,
        )
        assertTrue(plan.items.first { it.label == "Local metadata" }.present)
    }

    @Test
    fun `re-recording says what is replaced and what survives`() {
        // "Re-record" only means anything if the name and the action come
        // through it unchanged — otherwise it is "delete and start again".
        val plan = ResetPlan.reRecord("Quokka flick", "Start or stop recording", 6)
        assertTrue(plan.title.contains("Quokka flick"))
        assertTrue(plan.body.contains("name and the action stay"))
        assertTrue(plan.items.first { it.present }.detail.contains("6 recordings"))
        val kept = plan.items.first { it.label.startsWith("Kept") }
        assertTrue(kept.detail.contains("Start or stop recording"))
        // What survives is listed but is not something being removed.
        assertFalse(kept.present)
        assertFalse(plan.empty)
    }

    @Test
    fun `deleting a gesture names all three things it destroys`() {
        // A "Delete" button sitting next to "Edit" said none of these.
        val plan = ResetPlan.gesture("Quokka flick", "Mark a highlight", 7)
        assertEquals(
            listOf("The gesture", "Recorded examples", "Action mapping"),
            plan.items.map { it.label },
        )
        assertTrue(plan.items.all { it.present })
        assertTrue(plan.items[1].detail.contains("7 recordings"))
        assertTrue(plan.items[2].detail.contains("Mark a highlight"))
        assertEquals("Delete gesture", plan.confirmLabel)
    }

    @Test
    fun `deleting a gesture with no examples still removes the gesture and its mapping`() {
        val plan = ResetPlan.gesture("Quokka flick", "Take a photo", 0)
        assertFalse(plan.empty)
        assertFalse(plan.items.first { it.label == "Recorded examples" }.present)
        assertTrue(plan.items.first { it.label == "Action mapping" }.present)
    }

    @Test
    fun `every plan states what it is and how to confirm it`() {
        for (plan in listOf(
            ResetPlan.everything(1, 1, 1, true, true, "s"),
            ResetPlan.reRecord("x", "Take a photo", 1),
            ResetPlan.gesture("x", "Take a photo", 1),
            ResetPlan.model(true, true),
        )) {
            assertTrue(plan.title.endsWith("?"))
            assertTrue(plan.body.length > 20)
            assertTrue(plan.confirmLabel.isNotBlank())
            assertFalse("the confirm label must not be a bare yes", plan.confirmLabel == "OK")
        }
    }
}
