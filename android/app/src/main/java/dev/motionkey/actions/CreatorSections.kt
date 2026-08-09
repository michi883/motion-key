package dev.motionkey.actions

/**
 * Which parts of the creator surface are worth drawing, given the actions the
 * user's gestures are actually bound to.
 *
 * Gesture control used to render everything at once: a recording timer, a take
 * number, a photo count, a highlight tally and a teleprompter, whether or not a
 * single gesture could reach any of them. Someone whose three gestures all took
 * photos read four rows of state that could never change, and — worse — a stale
 * take duration from a recording they made twenty minutes ago sat next to the
 * photo they had just captured, looking exactly as current as it did.
 *
 * So the surface follows the configuration: a section appears when a gesture can
 * drive it, and the state behind a section that disappears is cleared rather than
 * left to look live ([CreatorStudio.retain]).
 *
 * There is one section per action and no section without an action, which is why
 * there is no longer a "warning" here: the one configuration that could not work
 * was a highlight gesture with nothing to attach a highlight to, and that action
 * is gone. If a future action needs another one to have run first, it does not
 * belong in the catalog.
 *
 * Pure Kotlin — `CreatorSectionsTest` pins every combination.
 */
data class CreatorSections(
    val photos: Boolean = false,
    val recording: Boolean = false,
    val teleprompter: Boolean = false,
) {

    /** True when nothing is configured — the surface is not drawn at all. */
    val isEmpty: Boolean get() = !photos && !recording && !teleprompter

    companion object {

        /** Nothing configured. */
        val NONE = CreatorSections()

        /**
         * Works out the surface from the actions currently bound to gestures the
         * installed model can actually recognize.
         *
         * Bound, not merely defined: an action on a gesture that is not in the
         * model cannot fire, so drawing its section would promise something
         * recognition cannot deliver. A gesture whose action was removed
         * contributes nothing — it is a null in this list, and the Control screen
         * asks the user to re-point it rather than drawing a section for it.
         */
        fun of(actions: Collection<CreatorAction?>): CreatorSections {
            val bound = actions.filterNotNull().toSet()
            return CreatorSections(
                photos = CreatorAction.TAKE_PHOTO in bound,
                recording = CreatorAction.TOGGLE_RECORDING in bound,
                teleprompter = CreatorAction.TELEPROMPTER_NEXT in bound,
            )
        }

        /** Everything on — the benchmark and instrumentation default. */
        val ALL = CreatorSections(photos = true, recording = true, teleprompter = true)
    }
}
