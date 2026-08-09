package dev.motionkey.actions

/**
 * What performing an action produced.
 *
 * Deliberately free of Android imports and kept in its own file: the recognition
 * pipeline reports outcomes through this type, so the whole
 * recognition → gate → binding → action chain can be replayed and asserted in a
 * JVM unit test with no device and no real vibrator.
 *
 * There is no "unknown" case. Every dispatch ends as exactly one of these, which
 * is what lets the UI always say what happened after a gesture was recognized.
 */
sealed interface ActionOutcome {

    /** Short label for the UI. */
    val label: String

    /** True only when an action actually ran — this is what a trigger counts. */
    val performed: Boolean get() = this is Performed

    /** The action ran. [haptic]/[audio] record whether feedback reached the user. */
    data class Performed(
        val actionId: String,
        override val label: String,
        val haptic: Boolean = false,
        val audio: Boolean = false,
    ) : ActionOutcome

    /**
     * The gesture was recognized and the action understood, but there was
     * nothing for it to do: a teleprompter already on its last line, a photo
     * with no camera frame yet, a camera that will not record.
     *
     * Distinct from [Failed] on purpose. Nothing went wrong and nothing is
     * broken — the user performed the gesture correctly and the app knows
     * exactly why it had no effect, so it says which. Answering this with
     * "Action failed" blames the user for the app's state.
     */
    data class Unavailable(val actionId: String?, val reason: String) : ActionOutcome {
        override val label: String get() = reason
    }

    /**
     * The gesture is bound to an action this build has no implementation for —
     * one of the retired ids, or a class with no action at all.
     *
     * Never silently substituted for another action: firing the wrong shortcut
     * from a recognized gesture is worse than firing none, because the user has
     * no way to tell it apart from working correctly.
     */
    data class NoMapping(val actionId: String?) : ActionOutcome {
        override val label: String get() = CreatorAction.unavailableNote(actionId)
    }

    /** The action was found but failed to run. */
    data class Failed(val actionId: String?, val reason: String) : ActionOutcome {
        override val label: String get() = "Action failed: $reason"
    }
}
