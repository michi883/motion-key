package dev.motionkey.training

import dev.motionkey.actions.CreatorAction
import dev.motionkey.gestures.GestureRegistry
import dev.motionkey.gestures.GestureSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One model state, in one place, with one thing to do about it.
 *
 * Model state used to be spread over a freshness card, a build timeline, a stale
 * banner and a button label, all deriving it separately. This suite pins the six
 * states the interface is allowed to show and which action follows from each.
 */
class ModelStatusTest {

    private val slot = GestureSlot("a_name", "A name", CreatorAction.TOGGLE_RECORDING)

    private fun readiness(gestureDemos: Int, everydayDemos: Int = 6) =
        DatasetReadiness.of(listOf(slot)) {
            if (it == GestureRegistry.BACKGROUND_NAME) everydayDemos else gestureDemos
        }

    private fun report(
        freshness: ModelFreshness,
        gestureDemos: Int = 8,
        build: BuildState = BuildState(),
    ) = ModelStatusReport.of(freshness, readiness(gestureDemos), build)

    @Test
    fun `nothing recorded reads as not trained and asks for examples`() {
        val report = report(ModelFreshness.NONE, gestureDemos = 0)
        assertEquals(ModelStatus.NOT_TRAINED, report.status)
        assertEquals(ModelAction.RECORD, report.action)
        // The detail is the first concrete thing missing, not a generic nudge.
        assertTrue(report.detail.contains("A name"))
    }

    @Test
    fun `enough examples and no model reads as ready to build`() {
        val report = report(ModelFreshness.NONE)
        assertEquals(ModelStatus.READY_TO_BUILD, report.status)
        assertEquals(ModelAction.BUILD, report.action)
        assertNull(report.warning)
    }

    @Test
    fun `a running build outranks everything else`() {
        val build = BuildState(running = true)
        val report = ModelStatusReport.of(ModelFreshness.OUTDATED, readiness(8), build)
        assertEquals(ModelStatus.BUILDING, report.status)
        assertTrue(report.busy)
        // Nothing to press while it runs.
        assertNull(report.action)
    }

    @Test
    fun `a failed build is reported with the stage that failed`() {
        val build = BuildState(
            stages = mapOf(BuildStage.TRAIN to StageState.Failed("no everyday examples"))
        )
        val report = ModelStatusReport.of(ModelFreshness.NONE, readiness(8), build)
        assertEquals(ModelStatus.FAILED, report.status)
        assertEquals(ModelAction.RETRY, report.action)
        assertTrue(report.detail.contains(BuildStage.TRAIN.title))
        assertTrue(report.detail.contains("no everyday examples"))
    }

    @Test
    fun `a current model is ready, and the next step is to use it`() {
        val report = report(ModelFreshness.CURRENT)
        assertEquals(ModelStatus.READY, report.status)
        // The whole point of finishing a build is trying it. Anything else here
        // is the user hunting for their own way back to recognition.
        assertEquals(ModelAction.USE, report.action)
        assertNull(report.warning)
        assertTrue(!report.stale)
    }

    @Test
    fun `changing the dataset marks the model outdated with one rebuild action`() {
        val report = report(ModelFreshness.OUTDATED)
        assertEquals(ModelStatus.OUTDATED, report.status)
        assertEquals(ModelAction.REBUILD, report.action)
        assertTrue(report.stale)
        assertNotNull(report.warning)
    }

    @Test
    fun `an outdated model with a thin dataset asks for examples, not a rebuild`() {
        // Offering "Rebuild" for a dataset that cannot train is a button that
        // fails on purpose.
        val report = report(ModelFreshness.OUTDATED, gestureDemos = 1)
        assertEquals(ModelStatus.OUTDATED, report.status)
        assertEquals(ModelAction.RECORD, report.action)
    }

    @Test
    fun `the bundled sample model never passes for the user's own`() {
        // It is installed and recognition will run it, so the Use screen has to
        // say whose it is — but the status is still "you have not built one".
        val report = report(ModelFreshness.BUNDLED)
        assertEquals(ModelStatus.READY_TO_BUILD, report.status)
        assertTrue(report.stale)
        assertTrue(report.warning!!.contains("sample model"))
    }

    @Test
    fun `every status has words and every state is reachable`() {
        val states = listOf(
            report(ModelFreshness.NONE, gestureDemos = 0),
            report(ModelFreshness.NONE),
            ModelStatusReport.of(ModelFreshness.NONE, readiness(8), BuildState(running = true)),
            report(ModelFreshness.CURRENT),
            report(ModelFreshness.OUTDATED),
            ModelStatusReport.of(
                ModelFreshness.NONE,
                readiness(8),
                BuildState(stages = mapOf(BuildStage.UPLOAD to StageState.Failed("no server"))),
            ),
        )
        assertEquals(ModelStatus.entries.toSet(), states.map { it.status }.toSet())
        for (report in states) {
            assertTrue(report.headline.isNotBlank())
            assertTrue(report.detail.isNotBlank())
        }
    }

    // ----------------------------------------------------------------- //
    // What the build screen's button does
    // ----------------------------------------------------------------- //

    @Test
    fun `a finished build does not disable building for the rest of the session`() {
        // The regression. `BuildState.complete` stays true until the process
        // dies, so a screen that chose its button from it offered "Open gesture
        // control" forever — and nothing on it called build. Recording new
        // examples and tapping "Rebuild model" landed the user on a screen that
        // could not rebuild, with no error and nothing to press.
        val finished = BuildState(
            stages = BuildStage.entries.associateWith { StageState.Done("ok") },
            installedSummary = "installed",
        )

        // Same finished build, dataset since changed: the button must build.
        val outdated = report(ModelFreshness.OUTDATED, build = finished)
        assertEquals(BuildPrompt.REBUILD, BuildPrompt.of(finished, outdated))
        assertTrue(BuildPrompt.of(finished, outdated).builds)

        // Same finished build, model still current: using it is the right
        // default, and "Build again" is what keeps it from being a dead end.
        val current = report(ModelFreshness.CURRENT, build = finished)
        assertEquals(BuildPrompt.USE, BuildPrompt.of(finished, current))
        assertFalse(BuildPrompt.USE.builds)
    }

    @Test
    fun `the prompt answers about the installed model, in the right order`() {
        val idle = BuildState()
        val running = BuildState(running = true)
        val failed = BuildState(
            stages = mapOf(BuildStage.TRAIN to StageState.Failed("server said no"))
        )

        // A running build outranks everything — it is about to change the answer.
        assertEquals(
            BuildPrompt.WAITING,
            BuildPrompt.of(running, report(ModelFreshness.CURRENT, build = running)),
        )
        assertFalse(BuildPrompt.WAITING.builds)

        // Then a failure the user has to act on.
        assertEquals(
            BuildPrompt.RETRY,
            BuildPrompt.of(failed, report(ModelFreshness.CURRENT, build = failed)),
        )

        // Then how the installed model relates to the dataset.
        assertEquals(
            BuildPrompt.BUILD,
            BuildPrompt.of(idle, report(ModelFreshness.NONE, build = idle)),
        )
        assertEquals(
            BuildPrompt.REBUILD,
            BuildPrompt.of(idle, report(ModelFreshness.OUTDATED, build = idle)),
        )
        assertEquals(
            BuildPrompt.USE,
            BuildPrompt.of(idle, report(ModelFreshness.CURRENT, build = idle)),
        )
    }

    @Test
    fun `every prompt says what tapping it does`() {
        for (prompt in BuildPrompt.entries) {
            assertTrue("${prompt.name} has no label", prompt.label.isNotBlank())
        }
        // Exactly one prompt is not a build, and it is the one that opens
        // gesture control.
        assertEquals(
            listOf(BuildPrompt.WAITING, BuildPrompt.USE),
            BuildPrompt.entries.filterNot { it.builds },
        )
    }
}
