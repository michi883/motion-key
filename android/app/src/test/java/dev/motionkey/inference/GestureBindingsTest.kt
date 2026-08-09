package dev.motionkey.inference

import dev.motionkey.actions.CreatorAction
import dev.motionkey.gestures.GestureSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What fires when a class wins, and where that answer comes from.
 *
 * This is the type that closed the "changing an action means retraining" hole.
 * The mapping used to be read out of the model's `labels.json`, which made it a
 * property of the classifier: changing it needed a rebuild, and until the rebuild
 * finished the app fired the *old* action. Now the user's slots are consulted
 * first and the model is only a fallback.
 */
class GestureBindingsTest {

    private fun classOf(index: Int, name: String, display: String, action: String?) =
        GestureClass(index = index, name = name, displayName = display, action = action)

    private val background = classOf(0, "_background", "Everyday movements", null)

    @Test
    fun `the user's slot wins over what the model was trained with`() {
        // The model was trained when this gesture took a photo. The user has
        // since re-pointed it. The next gesture must mark a highlight.
        val trained = classOf(1, "quokka_flick", "Quokka flick", CreatorAction.TAKE_PHOTO.id)
        val bindings = GestureBindings.of(
            listOf(GestureSlot("quokka_flick", "Quokka flick", CreatorAction.TELEPROMPTER_NEXT))
        )

        val resolved = bindings.resolve(trained)

        assertEquals(CreatorAction.TELEPROMPTER_NEXT.id, resolved.actionId)
        assertTrue(resolved.fromRegistry)
    }

    @Test
    fun `a renamed gesture shows the new name immediately`() {
        val trained = classOf(1, "quokka_flick", "Quokka flick", CreatorAction.TAKE_PHOTO.id)
        val bindings = GestureBindings.of(
            listOf(GestureSlot("quokka_flick", "Lasso spin", CreatorAction.TAKE_PHOTO))
        )

        assertEquals("Lasso spin", bindings.resolve(trained).displayName)
    }

    @Test
    fun `feedback preferences travel with the binding`() {
        val trained = classOf(1, "quokka_flick", "Quokka flick", CreatorAction.TAKE_PHOTO.id)
        val bindings = GestureBindings.of(
            listOf(
                GestureSlot(
                    "quokka_flick",
                    "Quokka flick",
                    CreatorAction.TAKE_PHOTO,
                    haptics = false,
                    sound = false,
                )
            )
        )

        val resolved = bindings.resolve(trained)

        assertFalse(resolved.haptics)
        assertFalse(resolved.sound)
    }

    @Test
    fun `a class with no slot falls back to what the model carries`() {
        // The bundled sample model, or a gesture deleted without a rebuild.
        // Showing the trained name beats showing a raw class name.
        val trained = classOf(1, "sample_wave", "Sample wave", CreatorAction.TAKE_PHOTO.id)

        val resolved = GestureBindings.EMPTY.resolve(trained)

        assertEquals("Sample wave", resolved.displayName)
        assertEquals(CreatorAction.TAKE_PHOTO.id, resolved.actionId)
        assertFalse("not the user's own mapping", resolved.fromRegistry)
    }

    @Test
    fun `the no-command class never acquires an action`() {
        // Whatever any slot or labels.json claims. A background class with an
        // action is how a model fires continuously at an empty frame.
        val bindings = GestureBindings.of(
            listOf(GestureSlot("_background", "Everyday movements", CreatorAction.TAKE_PHOTO))
        )

        val resolved = bindings.resolve(background)

        assertNull(resolved.actionId)
        assertTrue(resolved.isNoCommand)
    }

    @Test
    fun `slots the model does not know about do not interfere`() {
        // A gesture created after the last build. It has no class to win, and
        // resolving another class must not accidentally pick it up.
        val trained = classOf(1, "quokka_flick", "Quokka flick", CreatorAction.TAKE_PHOTO.id)
        val bindings = GestureBindings.of(
            listOf(
                GestureSlot("quokka_flick", "Quokka flick", CreatorAction.TAKE_PHOTO),
                GestureSlot("brand_new", "Brand new", CreatorAction.TELEPROMPTER_NEXT),
            )
        )

        assertEquals(CreatorAction.TAKE_PHOTO.id, bindings.resolve(trained).actionId)
        assertEquals(2, bindings.registryCount)
    }
}
