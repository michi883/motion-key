package dev.motionkey.training

import dev.motionkey.actions.CreatorAction
import dev.motionkey.gestures.GestureRegistry
import dev.motionkey.gestures.GestureSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Training readiness, mirrored from `trainer/motionkey_trainer/data.py`.
 *
 * The rule these enforce: a user must never be able to start a training run that
 * cannot produce a usable model. The no-command minimum is the load-bearing one
 * — a model trained without those clips scores an empty frame as a real gesture
 * at ~1.0 confidence and fires continuously.
 */
class TrainingReadinessTest {

    // Arbitrary names: nothing in MotionKey has a gesture vocabulary.
    private fun slot(name: String, action: CreatorAction = CreatorAction.TOGGLE_RECORDING) =
        GestureSlot(name, name.replace("_", " "), action)

    private fun readiness(slots: List<GestureSlot>, counts: Map<String, Int>) =
        DatasetReadiness.of(slots) { counts[it] ?: 0 }

    @Test
    fun `the minimums match the trainer`() {
        // Changing either of these means changing data.py in the same commit.
        assertEquals(4, TrainingRequirements.MIN_DEMOS_PER_GESTURE)
        assertEquals(3, TrainingRequirements.MIN_NO_COMMAND_DEMOS)
        assertEquals(
            TrainingRequirements.MIN_NO_COMMAND_DEMOS,
            TrainingRequirements.requiredFor(GestureRegistry.BACKGROUND_NAME),
        )
        assertEquals(
            TrainingRequirements.MIN_DEMOS_PER_GESTURE,
            TrainingRequirements.requiredFor("quokka_flick"),
        )
    }

    @Test
    fun `a complete dataset is ready`() {
        val report = readiness(
            listOf(slot("quokka_flick")),
            mapOf(
                "quokka_flick" to TrainingRequirements.MIN_DEMOS_PER_GESTURE,
                GestureRegistry.BACKGROUND_NAME to TrainingRequirements.MIN_NO_COMMAND_DEMOS,
            ),
        )
        assertTrue(report.problems.toString(), report.ready)
        assertTrue(report.classes.all { it.ready })
    }

    @Test
    fun `the no-command class is always listed, even with no clips at all`() {
        val report = readiness(listOf(slot("quokka_flick")), mapOf("quokka_flick" to 10))

        val noCommand = report.noCommand
        assertTrue("the no-command class was not reported", noCommand != null)
        assertEquals(0, noCommand!!.demos)
        assertFalse(noCommand.ready)
        assertTrue(noCommand.isNoCommand)
        assertFalse(report.ready)
        // It is listed first, so it is the first thing a user sees.
        assertEquals(GestureRegistry.BACKGROUND_NAME, report.classes.first().name)
    }

    @Test
    fun `an incomplete class is named with its exact shortfall`() {
        val report = readiness(
            listOf(slot("quokka_flick")),
            mapOf(
                "quokka_flick" to 1,
                GestureRegistry.BACKGROUND_NAME to TrainingRequirements.MIN_NO_COMMAND_DEMOS,
            ),
        )
        assertFalse(report.ready)
        val problem = report.problems.single()
        // One clause: which gesture, how many more. This string is what the
        // model card shows when it has to fit on one line, so it cannot also
        // quote the count and the minimum it is measured against.
        assertTrue(problem, problem.contains("quokka flick"))
        assertTrue(problem, problem.contains("needs 3 more examples"))
        assertTrue(problem, problem.length < 60)
        assertEquals(3, report.gestures.single().missing)
    }

    @Test
    fun `with no gestures at all the user is told to create one`() {
        val report = readiness(emptyList(), emptyMap())
        assertFalse(report.ready)
        assertTrue(report.problems.any { it.contains("Create at least one gesture") })
    }

    @Test
    fun `progress is clamped for the per-class bar`() {
        val report = readiness(
            listOf(slot("quokka_flick")),
            mapOf("quokka_flick" to 99, GestureRegistry.BACKGROUND_NAME to 99),
        )
        assertTrue(report.classes.all { it.progress == 1f })
        assertTrue(report.classes.all { it.missing == 0 })
        assertEquals(198, report.totalDemos)
    }

    @Test
    fun `the recommended counts match the trainer`() {
        // Advisory, unlike the minimums — but they are what the app asks for, so
        // they are mirrored in data.py too and must not drift.
        assertEquals(8, TrainingRequirements.RECOMMENDED_DEMOS_PER_GESTURE)
        assertEquals(6, TrainingRequirements.RECOMMENDED_NO_COMMAND_DEMOS)
        assertEquals(
            TrainingRequirements.RECOMMENDED_NO_COMMAND_DEMOS,
            TrainingRequirements.recommendedFor(GestureRegistry.BACKGROUND_NAME),
        )
        assertEquals(
            TrainingRequirements.RECOMMENDED_DEMOS_PER_GESTURE,
            TrainingRequirements.recommendedFor("quokka_flick"),
        )
        // A recommendation below the minimum would be nonsense.
        assertTrue(
            TrainingRequirements.RECOMMENDED_DEMOS_PER_GESTURE >
                TrainingRequirements.MIN_DEMOS_PER_GESTURE
        )
        assertTrue(
            TrainingRequirements.RECOMMENDED_NO_COMMAND_DEMOS >
                TrainingRequirements.MIN_NO_COMMAND_DEMOS
        )
    }

    @Test
    fun `each class shows one progress line, against the recommended count`() {
        // "5 recorded · 4 minimum · 8 recommended" was three numbers on a card
        // meant to be scanned, two of them constants. The minimum still blocks
        // training; it is reported when it is not met, not on every card.
        val readiness = DatasetReadiness.of(listOf(slot("wiggle"))) {
            if (it == GestureRegistry.BACKGROUND_NAME) 3 else 5
        }
        val gesture = readiness.gestures.single()
        assertEquals("5 of 8 examples", gesture.exampleLine)
        assertEquals("Ready", gesture.statusLabel)

        val short = DatasetReadiness.of(listOf(slot("wiggle"))) { 1 }.gestures.single()
        assertEquals("1 of 8 examples", short.exampleLine)
        assertEquals("3 more needed", short.statusLabel)
    }

    @Test
    fun `the target stops being quoted once it has been passed`() {
        // "8 of 8 examples" keeps a target on screen for someone who has already
        // met it, and "12 of 8" is arithmetic. A finished gesture simply says how
        // many it has.
        val done = readiness(listOf(slot("a_name")), mapOf("a_name" to 8))
        assertEquals("8 examples", done.gestures.single().exampleLine)

        val past = readiness(listOf(slot("a_name")), mapOf("a_name" to 12))
        assertEquals("12 examples", past.gestures.single().exampleLine)

        val none = readiness(listOf(slot("a_name")), mapOf("a_name" to 0))
        assertEquals("No examples yet", none.gestures.single().exampleLine)
    }

    @Test
    fun `a card never quotes the minimum, and never names either threshold`() {
        // The rule the whole readiness copy turns on: one count measured against
        // one target, plus a readiness statement that only speaks when it has
        // something to say. The minimum blocks training and is never a target on
        // screen — it used to appear alongside the recommended count and the
        // recorded count, three numbers on a card meant to be scanned.
        for (demos in 0..10) {
            val c = readiness(listOf(slot("a_name")), mapOf("a_name" to demos))
                .gestures.single()
            val card = c.exampleLine + " · " + c.statusLabel
            assertFalse("“$card” quotes the minimum as a target", card.contains("of ${c.required}"))
            assertFalse("“$card” says minimum", card.contains("minimum", ignoreCase = true))
            assertFalse("“$card” says recommended", card.contains("recommended", ignoreCase = true))
            // And the target itself disappears once it has been met.
            if (c.demos >= c.recommended) {
                assertFalse("“$card” still quotes a target", card.contains("of ${c.recommended}"))
            }
        }
    }

    @Test
    fun `a trainable but thin dataset is ready, and says where to add examples`() {
        val report = readiness(
            listOf(slot("quokka_flick")),
            mapOf(
                "quokka_flick" to TrainingRequirements.MIN_DEMOS_PER_GESTURE,
                GestureRegistry.BACKGROUND_NAME to TrainingRequirements.MIN_NO_COMMAND_DEMOS,
            ),
        )
        // The minimum is a gate on training; the recommendation never is.
        assertTrue(report.ready)
        assertFalse(report.allRecommended)
        assertEquals(2, report.thin.size)
        assertEquals(4, report.gestures.single().toRecommended)
        assertEquals(3, report.noCommand?.toRecommended)
    }

    @Test
    fun `a full dataset has nothing left to recommend`() {
        val report = readiness(
            listOf(slot("quokka_flick")),
            mapOf("quokka_flick" to 8, GestureRegistry.BACKGROUND_NAME to 6),
        )
        assertTrue(report.allRecommended)
        assertTrue(report.thin.isEmpty())
        assertTrue(report.classes.all { it.recommendedProgress == 1f })
    }

    @Test
    fun `the system class is presented as everyday movements`() {
        // The internal name stays internal; what the user reads is the behaviour
        // being taught. "No command" described the model's output, not their task.
        val report = readiness(listOf(slot("quokka_flick")), emptyMap())
        assertEquals("Everyday movements", report.noCommand?.displayName)
        assertEquals(GestureRegistry.BACKGROUND_NAME, report.noCommand?.name)
        assertTrue(report.problems.any { it.contains("Everyday movements") })
    }

    @Test
    fun `every gesture keeps the action the user bound to it`() {
        val report = readiness(
            listOf(
                slot("quokka_flick", CreatorAction.TAKE_PHOTO),
                slot("banana_twist", CreatorAction.TELEPROMPTER_NEXT),
            ),
            mapOf("quokka_flick" to 4, "banana_twist" to 4, GestureRegistry.BACKGROUND_NAME to 3),
        )
        assertEquals(
            listOf(CreatorAction.TAKE_PHOTO, CreatorAction.TELEPROMPTER_NEXT),
            report.gestures.map { it.action },
        )
        // The system class fires nothing, by construction.
        assertEquals(null, report.noCommand?.action)
    }
}
