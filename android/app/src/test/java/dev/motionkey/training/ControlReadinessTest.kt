package dev.motionkey.training

import dev.motionkey.actions.CreatorAction
import dev.motionkey.gestures.GestureSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The user is never sent into a camera screen that cannot perform an action.
 *
 * Every one of these states used to end the same way: a live preview, a HUD, a
 * hand, and nothing happening — with no explanation on screen, and nothing on
 * that screen able to fix it. The landing page answers the question before the
 * camera is involved and offers exactly one button, which goes somewhere that can
 * help.
 */
class ControlReadinessTest {

    private fun slot(
        name: String,
        action: CreatorAction? = CreatorAction.TAKE_PHOTO,
        storedActionId: String? = action?.id,
    ) = GestureSlot(
        name = name,
        displayName = name.replaceFirstChar { it.uppercase() },
        action = action,
        storedActionId = storedActionId,
    )

    private fun report(status: ModelStatus) = ModelStatusReport(
        status = status,
        headline = "h",
        detail = "d",
        action = null,
    )

    private val ready = report(ModelStatus.READY)
    private val gestures = listOf(slot("quokka_flick"), slot("lasso_spin"))

    private fun of(
        status: ModelStatus = ModelStatus.READY,
        slots: List<GestureSlot> = gestures,
        metadataReadable: Boolean = true,
    ) = ControlReadiness.of(report(status), slots, metadataReadable)

    @Test
    fun `a trained model with usable gestures can start`() {
        val readiness = of()

        assertTrue(readiness.canStart)
        assertNull(readiness.block)
        assertNull("nothing to fix", readiness.remedy)
        assertTrue(readiness.brokenGestures.isEmpty())
    }

    @Test
    fun `no model means build, not a camera screen`() {
        for (status in listOf(
            ModelStatus.NOT_TRAINED,
            ModelStatus.READY_TO_BUILD,
            ModelStatus.FAILED,
        )) {
            val readiness = of(status = status)
            assertFalse("$status must not start", readiness.canStart)
            assertEquals(ControlBlock.NO_MODEL, readiness.block)
            assertEquals(ControlRemedy.BUILD, readiness.remedy)
        }
    }

    @Test
    fun `an outdated model offers a rebuild rather than misreading gestures`() {
        val readiness = of(status = ModelStatus.OUTDATED)

        assertFalse(readiness.canStart)
        assertEquals(ControlBlock.MODEL_OUTDATED, readiness.block)
        assertEquals(ControlRemedy.REBUILD, readiness.remedy)
        assertTrue(readiness.detail.contains("Rebuild"))
    }

    @Test
    fun `a model whose class table will not parse is named as such`() {
        // Entering with unreadable metadata gives a screen where every gesture
        // resolves to nothing, which looks exactly like a model that is simply
        // bad at recognizing. Naming it is the difference between "rebuild" and
        // "record everything again".
        val readiness = of(metadataReadable = false)

        assertFalse(readiness.canStart)
        assertEquals(ControlBlock.MODEL_UNREADABLE, readiness.block)
        assertEquals(ControlRemedy.REBUILD, readiness.remedy)
    }

    @Test
    fun `a running build waits rather than opening a screen about to change`() {
        val readiness = of(status = ModelStatus.BUILDING)

        assertFalse(readiness.canStart)
        assertEquals(ControlBlock.BUILDING, readiness.block)
        assertEquals(ControlRemedy.WAIT, readiness.remedy)
    }

    @Test
    fun `no gestures at all asks for one to be created`() {
        val readiness = of(slots = emptyList())

        assertFalse(readiness.canStart)
        assertEquals(ControlBlock.NO_GESTURES, readiness.block)
        assertEquals(ControlRemedy.CREATE, readiness.remedy)
    }

    @Test
    fun `with no gestures and no model, creating one comes first`() {
        // Offering "Build model" to someone with nothing to train is a button
        // that leads to another wall.
        val readiness = of(status = ModelStatus.NOT_TRAINED, slots = emptyList())

        assertEquals(ControlRemedy.CREATE, readiness.remedy)
    }

    @Test
    fun `every gesture bound to a removed action blocks and asks for a repair`() {
        val broken = listOf(
            slot("quokka_flick", action = null, storedActionId = "MARK_HIGHLIGHT"),
            slot("lasso_spin", action = null, storedActionId = "RESTART_TAKE"),
        )

        val readiness = of(slots = broken)

        assertFalse(readiness.canStart)
        assertEquals(ControlBlock.NO_USABLE_ACTIONS, readiness.block)
        assertEquals(ControlRemedy.REPAIR, readiness.remedy)
        assertEquals(listOf("Quokka_flick", "Lasso_spin"), readiness.brokenGestures)
        // The fix is local metadata, so it must not read as a training problem.
        assertTrue(readiness.detail.contains("No rebuild needed"))
    }

    @Test
    fun `one broken gesture among working ones does not block, but is named`() {
        // Two working shortcuts are still worth using. What is not acceptable is
        // finding out from three metres away that the third does nothing.
        val mixed = listOf(
            slot("quokka_flick"),
            slot("lasso_spin", action = null, storedActionId = "MARK_HIGHLIGHT"),
        )

        val readiness = of(slots = mixed)

        assertTrue(readiness.canStart)
        assertEquals(listOf("Lasso_spin"), readiness.brokenGestures)
        assertTrue(readiness.detail.contains("Lasso_spin"))
        assertTrue(readiness.detail.contains("no action"))
        assertEquals(ControlRemedy.REPAIR, readiness.remedy)
    }

    @Test
    fun `every block has words and a way out`() {
        // A blocked landing page with no remedy is a dead end, which is the state
        // this type exists to remove.
        val blocked = listOf(
            of(status = ModelStatus.NOT_TRAINED),
            of(status = ModelStatus.OUTDATED),
            of(status = ModelStatus.BUILDING),
            of(metadataReadable = false),
            of(slots = emptyList()),
            of(slots = listOf(slot("x", action = null, storedActionId = "MARK_HIGHLIGHT"))),
        )
        for (readiness in blocked) {
            assertFalse(readiness.canStart)
            assertTrue(readiness.headline.isNotBlank())
            assertTrue(readiness.detail.isNotBlank())
            assertNotNull("${readiness.block} has no way out", readiness.remedy)
        }
    }
}
