package dev.motionkey.actions

/**
 * What MotionKey can *do*. Gestures are invented by the user; actions are the
 * fixed vocabulary of things the app knows how to trigger, so the user picks
 * one per gesture slot.
 *
 * [id] is what the app stores locally against a gesture slot. Every other layer
 * treats it as an opaque string, which is why adding an action here needs no
 * change to the trainer or the server.
 *
 * **Every action in this list is complete on its own.** Three tests decide
 * membership, and all three have to pass:
 *
 *  1. it produces a result the user can open — a photo you can view, a video you
 *     can play, a script line that moves — rather than a sentence claiming it
 *     happened, because that sentence is written by the same code that would
 *     write it if nothing had happened;
 *  2. it needs no other action to have been performed first; and
 *  3. it cannot be understood only by explaining a second concept.
 *
 * Three actions were removed for failing one of those rather than being fixed:
 *  - *Previous teleprompter line* — the mirror of an action that already
 *    demonstrates the teleprompter, so it doubled the vocabulary the user has to
 *    remember while proving nothing new. Two gestures out of three spent on one
 *    feature is a worse demo than one.
 *  - *Restart the current take* — its whole effect was resetting counters that
 *    the user had just watched climb. On camera it is indistinguishable from the
 *    app forgetting what it had done, which is the opposite of proof.
 *  - *Mark a highlight* — the only action that failed (2) and (3). It meant
 *    nothing unless a recording was already rolling, so it could be performed
 *    correctly and still do nothing; and understanding it needed four further
 *    ideas (a timestamp, its attachment to a take, its survival on disk, and a
 *    player that can navigate to it) before the user got to the point. With three
 *    gestures to spend, one of them buying a feature you cannot see without
 *    performing a different gesture first is the wrong trade.
 *
 * `CreatorStudioTest` asserts every remaining entry moves a different piece of
 * state, and `MediaLibraryTest` that the two capture actions leave a real file.
 */
enum class CreatorAction(
    val id: String,
    val label: String,
    /**
     * The same action in as few words as it can be said, for the places where it
     * sits beside a gesture name rather than on a line of its own.
     */
    val shortLabel: String,
    /**
     * One glyph, used everywhere this action appears — the picker tile, the
     * gesture card, the shortcut list.
     *
     * The icon is never on its own: it always sits next to the label, so it is a
     * way of recognizing a row you have already read rather than something to
     * decode. Gestures themselves get no icon, because MotionKey has no built-in
     * gesture vocabulary to draw.
     */
    val icon: String,
    /** One line on the picker: what the user will actually see happen. */
    val evidence: String,
) {
    TAKE_PHOTO(
        id = "TAKE_PHOTO",
        label = "Take a photo",
        shortLabel = "Take a photo",
        icon = "📷",
        evidence = "Captures a real photo you can open, share or delete.",
    ),
    TOGGLE_RECORDING(
        id = "TOGGLE_RECORDING",
        label = "Start or stop video recording",
        shortLabel = "Start or stop video",
        icon = "🎥",
        evidence = "Records a real video. Performing it again saves a file you can play back.",
    ),
    TELEPROMPTER_NEXT(
        id = "TELEPROMPTER_NEXT",
        label = "Next teleprompter line",
        shortLabel = "Next teleprompter line",
        icon = "📜",
        evidence = "Advances the script on screen by exactly one line.",
    ),
    ;

    companion object {
        const val UNMAPPED_ID = "UNMAPPED"

        /**
         * Looks up an action id, tolerating a slot or a model that names an
         * action this build no longer has.
         *
         * Returns null for the retired ids, which is the same path an unknown id
         * has always taken: the gesture reports that its action is gone and the
         * user re-points it. Nothing crashes and — the only outcome that would
         * really matter — nothing silently fires a *different* action.
         */
        fun fromId(id: String?): CreatorAction? = entries.firstOrNull { it.id == id }

        fun labelFor(id: String?): String = fromId(id)?.label ?: UNAVAILABLE

        /** Ids this build used to offer, kept only to explain a stale mapping. */
        val RETIRED_IDS = mapOf(
            "TELEPROMPTER_PREV" to "Previous teleprompter line",
            "RESTART_TAKE" to "Restart the current take",
            "MARK_HIGHLIGHT" to "Mark a highlight",
        )

        /**
         * What a gesture bound to a vanished action says, everywhere it is said.
         *
         * The one sentence the user needs: not "no action mapped (MARK_HIGHLIGHT)",
         * which reads as data loss and names an internal id, and not silence,
         * which reads as the app being broken.
         */
        const val UNAVAILABLE = "This action is no longer available."

        /** The one thing to do about it, worded the same on every surface. */
        const val CHOOSE_NEW = "Choose a new action"

        /** True when [id] names an action MotionKey deliberately dropped. */
        fun isRetired(id: String?): Boolean = id in RETIRED_IDS

        /**
         * What to tell the user about an action id this build cannot perform.
         *
         * Leads with [UNAVAILABLE] whether or not the id is one we recognize —
         * from the user's side an action that was removed and an action that
         * never existed are the same situation, and both are fixed the same way.
         * Where we can name what went, we do, so it reads as a removal rather
         * than as the app having lost their setting.
         */
        fun unavailableNote(id: String?): String = RETIRED_IDS[id]
            ?.let { "$UNAVAILABLE “$it” was removed. $CHOOSE_NEW." }
            ?: "$UNAVAILABLE $CHOOSE_NEW for this gesture."
    }
}
