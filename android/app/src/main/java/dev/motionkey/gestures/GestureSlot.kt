package dev.motionkey.gestures

import dev.motionkey.actions.CreatorAction

/**
 * One gesture the user invented: the machine-safe name it is stored and trained
 * under, what they call it, the action it fires, and how it announces itself.
 *
 * ## [name] never changes
 *
 * It is derived from the *first* display name by [GestureRegistry.slugify] and is
 * then frozen for the life of the slot. It is the class name the recordings sit
 * under on disk, the class name the trainer trains, and the key `labels.json`
 * comes back with. The user never sees it.
 *
 * It used to be re-derived on every rename, which dragged the recordings to a new
 * directory ([dev.motionkey.capture.DemoLibrary.rename]) and changed the class
 * name the model was trained with — so renaming a gesture invalidated the
 * classifier. Freezing it makes a rename what the user thinks it is: a different
 * word for the same thing.
 *
 * Everything else on this type is **presentation metadata**: it lives only on the
 * phone, is resolved at recognition time, and changing any of it takes effect on
 * the next gesture with nothing to rebuild.
 *
 * ## [action] is nullable, and that is the point
 *
 * A slot saved by an older build can name an action this one no longer offers.
 * That used to be quietly rewritten to "Take a photo" on load, which is the worst
 * available outcome: the user's gesture went on firing, but a *different*
 * shortcut, and nothing on any screen said so. Now the action is null, the slot
 * remembers the id it was given ([storedActionId]) so it can name what went, and
 * every surface asks for a new one.
 */
data class GestureSlot(
    val name: String,
    val displayName: String,
    /** Null when the stored action id is one this build no longer offers. */
    val action: CreatorAction?,
    /**
     * The action id as written on disk, kept verbatim across a load and a save.
     *
     * For a healthy slot this is just `action.id`. For a broken one it is the
     * retired id, which is what lets the card say *which* action was removed —
     * and what stops a save from quietly replacing the user's setting with a
     * guess before they have chosen a replacement.
     */
    val storedActionId: String? = action?.id,
    /** Vibrate when this gesture fires. */
    val haptics: Boolean = true,
    /** Play the confirmation tone when this gesture fires. */
    val sound: Boolean = true,
    /**
     * Count 3 · 2 · 1 before this gesture's photo, instead of capturing at once.
     *
     * Only meaningful for [CreatorAction.TAKE_PHOTO], and on by default. The
     * gesture *is* the shutter button, and a shutter button you press with your
     * hand in shot photographs your hand: without the countdown every capture
     * caught the user mid-gesture, arm up, looking at the phone. Three seconds
     * is the difference between proof that the shortcut fired and a photo worth
     * keeping.
     *
     * Presentation metadata like [haptics] and [sound]: it lives only on the
     * phone, is resolved at recognition time, and changing it takes effect on the
     * next gesture with nothing to rebuild.
     */
    val photoCountdown: Boolean = true,
) {

    /** True when this slot fires nothing until the user picks a new action. */
    val needsAction: Boolean get() = action == null

    /** What the gesture card, the shortcut list and the editor all call it. */
    val actionLabel: String get() = action?.label ?: CreatorAction.UNAVAILABLE

    /**
     * The action beside the gesture's own name, in as few words as possible.
     *
     * A broken mapping reads "No action" rather than the full sentence: on a card
     * the sentence is the explanation, and the explanation belongs in the one
     * place that can act on it.
     */
    val actionShortLabel: String get() = action?.shortLabel ?: "No action"

    /** One glyph for the action, or a warning sign when there is not one. */
    val actionIcon: String get() = action?.icon ?: "⚠️"

    /**
     * The confirmation shown after an edit, naming what actually changed.
     *
     * "Saved" tells the user nothing; "“Hand close” now takes a photo" tells them
     * the mapping took — which matters most for the change that *used* to demand
     * a retrain, because the reasonable expectation is still that it did not
     * really take until they rebuild.
     */
    fun changeNote(previous: GestureSlot?): String = when {
        previous == null -> "“$displayName” → $actionLabel"

        previous.needsAction && !needsAction ->
            "“$displayName” now ${verb()} — nothing to rebuild"

        previous.displayName != displayName && previous.action != action ->
            "“${previous.displayName}” is now “$displayName” and ${verb()}"

        previous.displayName != displayName ->
            "“${previous.displayName}” is now called “$displayName”"

        previous.action != action -> "“$displayName” now ${verb()}"

        previous.photoCountdown != photoCountdown -> if (photoCountdown) {
            "“$displayName” counts down before the photo"
        } else {
            "“$displayName” takes the photo immediately"
        }

        previous.haptics != haptics || previous.sound != sound ->
            "Feedback updated for “$displayName”"

        else -> "“$displayName” → $actionLabel"
    }

    /** "takes a photo" — the action as something the gesture *does*. */
    private fun verb(): String = when (action) {
        CreatorAction.TAKE_PHOTO -> "takes a photo"
        CreatorAction.TOGGLE_RECORDING -> "starts or stops video recording"
        CreatorAction.TELEPROMPTER_NEXT -> "advances the teleprompter"
        null -> "has no action"
    }
}

/** Why a proposed gesture name was rejected — each maps to a message in the UI. */
sealed interface NameError {
    data object Empty : NameError
    data object Reserved : NameError
    data object Duplicate : NameError
    data object Unusable : NameError
    data object TooMany : NameError

    fun message(maxSlots: Int): String = when (this) {
        Empty -> "Give the gesture a name."
        Reserved -> "MotionKey uses that name for the everyday-movements class."
        Duplicate -> "You already have a gesture with that name."
        Unusable -> "Use letters, digits, spaces or _ (1-40 characters)."
        TooMany -> "This version supports $maxSlots gestures."
    }
}
