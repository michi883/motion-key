package dev.motionkey.inference

import dev.motionkey.gestures.GestureSlot

/**
 * What the app should *call* a recognized class and what it should *do* about
 * it, as of right now.
 *
 * Separate from [GestureClass] on purpose. A `GestureClass` is a fact about the
 * installed model — output index 2 is the class trained as `hand_close` — and it
 * is frozen the moment the model is. A binding is a fact about the user's
 * current preferences, and they can change it between two gestures.
 */
data class GestureBinding(
    /** The model's class name. The only field the classifier knows about. */
    val className: String,
    val displayName: String,
    val actionId: String?,
    val haptics: Boolean = true,
    val sound: Boolean = true,
    /** Count down before this gesture's photo instead of capturing at once. */
    val photoCountdown: Boolean = true,
    /** True for the system-managed no-command class, which fires nothing. */
    val isNoCommand: Boolean = false,
    /**
     * True when this came from the user's slots rather than from `labels.json`.
     *
     * False means the installed model has a class this phone has no gesture for
     * — the bundled sample model, or a class the user deleted without
     * rebuilding. Worth knowing, because the mapping shown is then a historical
     * record rather than a live setting.
     */
    val fromRegistry: Boolean = false,
) {
    /**
     * True when the pipeline should count the user in rather than fire straight
     * away.
     *
     * Answered here rather than in `GesturePipeline` so the pipeline never has to
     * know which actions exist: it asks the binding whether this trigger is a
     * delayed one and does not care why. Only the photo action counts down —
     * "start recording" is the moment the take begins, and delaying a
     * teleprompter line is delaying a line.
     */
    val countsDown: Boolean
        get() = photoCountdown && actionId == dev.motionkey.actions.CreatorAction.TAKE_PHOTO.id
}

/**
 * Resolves a model class to the action it should fire *now*.
 *
 * ## Why this exists
 *
 * The gesture → action mapping used to be read out of `labels.json`, the file the
 * trainer ships back with the model. That made the mapping a property of the
 * model, with two consequences, both bad:
 *
 *  1. changing which action a gesture fires meant rebuilding a classifier that
 *     has never seen an action id, so a one-word edit cost an upload, a training
 *     run and a download; and
 *  2. until that finished, the app fired the *old* action — so the setting the
 *     user had just changed was a lie for as long as the rebuild took.
 *
 * The classifier's job ends at "output index 2 won". Everything after that —
 * which gesture that is, what it is called, whether it buzzes — is local
 * metadata, owned by `GestureRegistry`, and resolved here on every trigger.
 *
 * `labels.json` is still the fallback, and has to be: a model can carry classes
 * this phone has no slot for (the bundled sample, or a gesture deleted without a
 * rebuild), and showing the trained name is better than showing a raw class name.
 * Registry first, model second, never merged.
 *
 * Pure Kotlin — `GestureBindingsTest` pins the precedence.
 */
class GestureBindings(private val byClassName: Map<String, GestureBinding>) {

    /** How many classes resolve from the user's own slots. */
    val registryCount: Int get() = byClassName.values.count { it.fromRegistry }

    /**
     * The binding for [gestureClass]: the user's slot if they have one, else what
     * the model was trained with.
     *
     * The no-command class never resolves to an action, whatever any slot or
     * `labels.json` claims. It is the class that means "the user is not asking
     * for anything", and letting it acquire an action is how a model fires
     * continuously at an empty frame.
     */
    fun resolve(gestureClass: GestureClass): GestureBinding {
        if (gestureClass.isNoCommand) {
            return GestureBinding(
                className = gestureClass.name,
                displayName = gestureClass.displayName,
                actionId = null,
                isNoCommand = true,
            )
        }
        return byClassName[gestureClass.name] ?: GestureBinding(
            className = gestureClass.name,
            displayName = gestureClass.displayName,
            actionId = gestureClass.action,
            fromRegistry = false,
        )
    }

    /** Every binding, for the diagnostics table. */
    fun all(): List<GestureBinding> = byClassName.values.toList()

    companion object {

        /** Nothing configured — every class falls back to `labels.json`. */
        val EMPTY = GestureBindings(emptyMap())

        /**
         * Reads the user's current slots. This is the live mapping.
         *
         * A slot whose action was removed keeps its stored id, so the trigger
         * resolves to [dev.motionkey.actions.ActionOutcome.NoMapping] and the
         * screen names what is wrong — rather than resolving to some other
         * action, which is the same gesture doing something the user never asked
         * for.
         */
        fun of(slots: List<GestureSlot>): GestureBindings = GestureBindings(
            slots.associate { slot ->
                slot.name to GestureBinding(
                    className = slot.name,
                    displayName = slot.displayName,
                    actionId = slot.action?.id ?: slot.storedActionId,
                    haptics = slot.haptics,
                    sound = slot.sound,
                    photoCountdown = slot.photoCountdown,
                    fromRegistry = true,
                )
            }
        )
    }
}
