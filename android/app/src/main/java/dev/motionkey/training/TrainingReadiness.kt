package dev.motionkey.training

import dev.motionkey.actions.CreatorAction
import dev.motionkey.gestures.GestureRegistry
import dev.motionkey.gestures.GestureSlot

/**
 * How much data each class needs before training may run.
 *
 * Mirrors `MIN_DEMOS_PER_GESTURE` / `MIN_NO_COMMAND_DEMOS` in
 * `trainer/motionkey_trainer/data.py`, the same way the gesture name rules are
 * mirrored — checked in the app for inline feedback, in the server because it
 * outlives any client, and in the trainer because it is the last place a bad
 * dataset can be stopped. `TrainingReadinessTest` pins the numbers.
 *
 * The no-command minimum is the one that matters most. Without those clips the
 * model has no way to represent "nothing is happening" and scores an empty
 * frame as a real gesture at ~1.0 confidence — a false trigger every second.
 */
object TrainingRequirements {
    const val MIN_DEMOS_PER_GESTURE = 4
    const val MIN_NO_COMMAND_DEMOS = 3

    /**
     * What we ask the user for, as opposed to what training refuses to run
     * without. The minimum produces a model; these counts produce one that holds
     * up in a room the user has not rehearsed in. Advisory everywhere — nothing
     * is ever blocked on them — and mirrored in `data.py` so the readiness report
     * the server returns quotes the same numbers as the phone.
     */
    const val RECOMMENDED_DEMOS_PER_GESTURE = 8
    const val RECOMMENDED_NO_COMMAND_DEMOS = 6

    fun requiredFor(name: String): Int =
        if (name == GestureRegistry.BACKGROUND_NAME) MIN_NO_COMMAND_DEMOS else MIN_DEMOS_PER_GESTURE

    fun recommendedFor(name: String): Int =
        if (name == GestureRegistry.BACKGROUND_NAME) {
            RECOMMENDED_NO_COMMAND_DEMOS
        } else {
            RECOMMENDED_DEMOS_PER_GESTURE
        }
}

/** One class's progress towards being trainable. */
data class ClassReadiness(
    val name: String,
    val displayName: String,
    val action: CreatorAction?,
    val demos: Int,
    val isNoCommand: Boolean,
) {
    val required: Int = TrainingRequirements.requiredFor(name)
    val recommended: Int = TrainingRequirements.recommendedFor(name)
    val ready: Boolean get() = demos >= required
    val missing: Int get() = (required - demos).coerceAtLeast(0)

    /** How many more to reach the recommended count; 0 once there. */
    val toRecommended: Int get() = (recommended - demos).coerceAtLeast(0)

    /** 0..1, for the per-class progress bar. */
    val progress: Float get() = (demos.toFloat() / required).coerceIn(0f, 1f)

    /** 0..1 against the recommended count, for the secondary bar. */
    val recommendedProgress: Float get() = (demos.toFloat() / recommended).coerceIn(0f, 1f)

    /**
     * The **one** count a card shows.
     *
     * It read "5 recorded · 4 minimum · 8 recommended" once — three numbers, two
     * of them constants, on a card meant to be scanned. Then it read "5 of 8
     * examples" always, which keeps quoting a target at someone who has already
     * passed it. Now the target disappears once it is met, so a finished gesture
     * says "8 examples" and a half-finished one says how far it has to go.
     *
     * The minimum is not in here at all. It blocks training and it belongs in
     * [statusLabel], which only speaks when it is not met.
     */
    val exampleLine: String
        get() = when {
            demos == 0 -> "No examples yet"
            demos >= recommended -> "$demos examples"
            else -> "$demos of $recommended examples"
        }

    /** Two words for the card's corner: whether this class is holding training up. */
    val statusLabel: String get() = if (ready) "Ready" else "$missing more needed"
}

/**
 * Whether the user's data can be trained, and if not, exactly what is missing —
 * per class, in the words the UI shows.
 *
 * Pure Kotlin so `TrainingReadinessTest` covers it without a device.
 */
data class DatasetReadiness(
    val classes: List<ClassReadiness>,
    val problems: List<String>,
) {
    val ready: Boolean get() = problems.isEmpty()

    val gestures: List<ClassReadiness> get() = classes.filterNot { it.isNoCommand }

    val noCommand: ClassReadiness? get() = classes.firstOrNull { it.isNoCommand }

    /** Total recordings that will be uploaded. */
    val totalDemos: Int get() = classes.sumOf { it.demos }

    /** True once every class is at or past its recommended count — advisory only. */
    val allRecommended: Boolean get() = classes.all { it.toRecommended == 0 }

    /** Classes that can train but would benefit from more examples. */
    val thin: List<ClassReadiness> get() = classes.filter { it.ready && it.toRecommended > 0 }

    companion object {

        /**
         * Builds the report from the user's slots and a demo counter.
         *
         * The no-command class is always included even when it has no clips at
         * all — a class the user has never heard of cannot be reported as
         * missing if it is not on the list.
         */
        fun of(slots: List<GestureSlot>, demoCount: (String) -> Int): DatasetReadiness {
            val classes = buildList {
                add(
                    ClassReadiness(
                        name = GestureRegistry.BACKGROUND_NAME,
                        displayName = GestureRegistry.BACKGROUND_DISPLAY_NAME,
                        action = null,
                        demos = demoCount(GestureRegistry.BACKGROUND_NAME),
                        isNoCommand = true,
                    )
                )
                for (slot in slots) {
                    add(
                        ClassReadiness(
                            name = slot.name,
                            displayName = slot.displayName,
                            action = slot.action,
                            demos = demoCount(slot.name),
                            isNoCommand = false,
                        )
                    )
                }
            }

            val problems = buildList {
                if (slots.isEmpty()) {
                    add("Create at least one gesture.")
                }
                if (slots.size > GestureRegistry.MAX_SLOTS) {
                    add("This version supports ${GestureRegistry.MAX_SLOTS} gestures.")
                }
                // One clause: which class, how many more. The long form quoted
                // the count, the minimum and the shortfall in the same breath,
                // and this string is what the model card shows when it has to
                // fit on one line.
                for (c in classes) {
                    if (!c.ready) add("“${c.displayName}” needs ${c.missing} more examples.")
                }
            }
            return DatasetReadiness(classes, problems)
        }
    }
}
