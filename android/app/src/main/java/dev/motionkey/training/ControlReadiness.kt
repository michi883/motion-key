package dev.motionkey.training

import dev.motionkey.gestures.GestureSlot

/**
 * Whether gesture control can be started at all, and — when it cannot — the one
 * thing to do about it.
 *
 * The rule this enforces: **the user is never sent into a camera screen that
 * cannot perform an action.** Entering recognition with no model installed, with
 * a model trained on a different set of examples, with metadata that will not
 * parse, or with every gesture bound to an action this build removed, all end the
 * same way — a live preview, a HUD, a hand, and nothing happening, with no
 * explanation on screen and nothing on that screen able to fix it.
 *
 * So the landing page answers the question before the camera is involved, and
 * offers exactly one button, which goes to the place that can help.
 *
 * Pure Kotlin — `ControlReadinessTest` pins every case.
 */
enum class ControlBlock {
    /** Nothing installed. */
    NO_MODEL,

    /** A model is installed, but the examples moved on after it was trained. */
    MODEL_OUTDATED,

    /** A model is installed and its class table could not be read. */
    MODEL_UNREADABLE,

    /** A build is running; the model is about to be replaced underneath us. */
    BUILDING,

    /** No gestures created yet. */
    NO_GESTURES,

    /** Every gesture is bound to an action this build cannot perform. */
    NO_USABLE_ACTIONS,
}

/** What the landing page's single button does. */
enum class ControlRemedy(val label: String) {
    BUILD("Build model"),
    REBUILD("Rebuild model"),
    REPAIR("Repair mapping"),
    CREATE("Create a gesture"),
    WAIT("Building…"),
}

/**
 * The verdict, with the words that go with it.
 *
 * [canStart] is the only thing the Start button reads. Everything else is what
 * the user is told instead.
 */
data class ControlReadiness(
    val block: ControlBlock?,
    val headline: String,
    val detail: String,
    val remedy: ControlRemedy?,
    /**
     * Gestures whose stored action this build no longer offers.
     *
     * Listed by name so the fix is one tap on a card rather than a hunt: these
     * are not broken gestures, they are gestures pointing at a removed shortcut,
     * and the difference matters to someone deciding whether to re-record.
     */
    val brokenGestures: List<String> = emptyList(),
) {
    val canStart: Boolean get() = block == null

    companion object {

        /**
         * Folds everything that bears on starting gesture control into one answer.
         *
         * Order is by what the user must deal with first: a running build will
         * change the answer in a moment; a missing or stale model makes every
         * gesture meaningless; and only then is it worth talking about mappings.
         *
         * A gesture with a removed action does **not** block on its own — the
         * other two can still work, and the card names the broken one. It blocks
         * only when there is nothing left that could fire.
         */
        fun of(
            model: ModelStatusReport,
            slots: List<GestureSlot>,
            /** Null when the installed model's class table could not be read. */
            metadataReadable: Boolean,
        ): ControlReadiness {
            val broken = slots.filter { it.needsAction }.map { it.displayName }
            return when {
                model.status == ModelStatus.BUILDING -> ControlReadiness(
                    block = ControlBlock.BUILDING,
                    headline = "Building model",
                    detail = "Gesture control opens when it finishes.",
                    remedy = ControlRemedy.WAIT,
                    brokenGestures = broken,
                )

                model.status == ModelStatus.NOT_TRAINED ||
                    model.status == ModelStatus.READY_TO_BUILD ||
                    model.status == ModelStatus.FAILED -> ControlReadiness(
                    block = ControlBlock.NO_MODEL,
                    headline = "No model yet",
                    detail = "Build one from your examples first.",
                    remedy = if (slots.isEmpty()) ControlRemedy.CREATE else ControlRemedy.BUILD,
                    brokenGestures = broken,
                )

                model.status == ModelStatus.OUTDATED -> ControlReadiness(
                    block = ControlBlock.MODEL_OUTDATED,
                    headline = "Gestures changed",
                    detail = "Rebuild before using gesture control.",
                    remedy = ControlRemedy.REBUILD,
                    brokenGestures = broken,
                )

                !metadataReadable -> ControlReadiness(
                    block = ControlBlock.MODEL_UNREADABLE,
                    headline = "Model unreadable",
                    detail = "Building again replaces it.",
                    remedy = ControlRemedy.REBUILD,
                    brokenGestures = broken,
                )

                slots.isEmpty() -> ControlReadiness(
                    block = ControlBlock.NO_GESTURES,
                    headline = "No gestures yet",
                    detail = "Create one and choose what it does.",
                    remedy = ControlRemedy.CREATE,
                )

                broken.size == slots.size -> ControlReadiness(
                    block = ControlBlock.NO_USABLE_ACTIONS,
                    headline = "No gesture has an action",
                    detail = "Choose a new action for each. No rebuild needed.",
                    remedy = ControlRemedy.REPAIR,
                    brokenGestures = broken,
                )

                else -> ControlReadiness(
                    block = null,
                    headline = "Ready",
                    detail = if (broken.isEmpty()) {
                        "Everything runs on this phone."
                    } else {
                        // Startable, but say what will not work before they try it
                        // from across the room.
                        "${broken.joinToString("” and “", "“", "”")} " +
                            (if (broken.size == 1) "has" else "have") + " no action."
                    },
                    remedy = if (broken.isEmpty()) null else ControlRemedy.REPAIR,
                    brokenGestures = broken,
                )
            }
        }
    }
}
