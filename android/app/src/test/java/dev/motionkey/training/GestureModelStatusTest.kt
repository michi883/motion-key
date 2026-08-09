package dev.motionkey.training

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Where one gesture stands relative to the installed model.
 *
 * The whole-dataset freshness cannot answer this: record one new example and
 * every card reads "outdated", including the two the user did not touch. These
 * cases are the ones a gesture card has to distinguish — never built, dropped,
 * re-recorded, or genuinely in there.
 *
 * There is deliberately **no "name or action changed" case**. It existed, it read
 * "The installed model still fires the old action. Rebuild to apply the change",
 * and it was wrong twice over: the installed model does not decide which action
 * fires, and rebuilding a classifier cannot change a lookup table any faster than
 * editing the lookup table.
 */
class GestureModelStatusTest {

    private val trained = listOf(
        TrainedGesture("_background"),
        TrainedGesture("quokka_flick"),
        TrainedGesture("lasso_spin"),
    )

    private fun status(
        name: String = "quokka_flick",
        trained: List<TrainedGesture>? = this.trained,
        recordedDigest: String? = "digest-a",
        currentDigest: String = "digest-a",
    ) = GestureModelStatus.of(name, trained, recordedDigest, currentDigest)

    @Test
    fun `with no model installed nothing is in one`() {
        val result = status(trained = null)
        assertEquals(GestureModelStatus.NOT_BUILT, result)
        assertTrue(result.stale)
    }

    @Test
    fun `a gesture created after the build is not in the model`() {
        assertEquals(GestureModelStatus.MISSING, status(name = "added_later"))
    }

    @Test
    fun `re-recording the examples marks it as trained on a different set`() {
        assertEquals(
            GestureModelStatus.EXAMPLES_CHANGED,
            status(currentDigest = "digest-b"),
        )
    }

    @Test
    fun `a model with no per-class digest cannot claim the examples match`() {
        // The bundled sample model, or one built before per-class digests. Saying
        // "in your model" here would be a guess dressed as a fact.
        assertEquals(GestureModelStatus.EXAMPLES_CHANGED, status(recordedDigest = null))
    }

    @Test
    fun `an untouched gesture is in the model and not stale`() {
        val result = status()
        assertEquals(GestureModelStatus.IN_MODEL, result)
        assertFalse(result.stale)
        assertTrue(result.detail.contains("offline"))
    }

    @Test
    fun `renaming or repointing a gesture leaves the card exactly where it was`() {
        // The regression guard for the change this file documents. The status
        // takes no display name and no action id at all, so there is nothing a
        // mapping edit could move — this asserts the *signature* holds, which is
        // what makes the property structural rather than incidental.
        assertEquals(GestureModelStatus.IN_MODEL, status())
        assertEquals(
            "a mapping edit cannot reach this",
            GestureModelStatus.IN_MODEL,
            GestureModelStatus.of("quokka_flick", trained, "digest-a", "digest-a"),
        )
    }

    @Test
    fun `absent outranks re-recorded`() {
        // A gesture that is not in the model at all should say so, not report on
        // examples that were never trained.
        assertEquals(
            GestureModelStatus.MISSING,
            status(name = "added_later", currentDigest = "other"),
        )
    }

    @Test
    fun `every status has a label and a sentence`() {
        for (status in GestureModelStatus.entries) {
            assertTrue(status.label.isNotBlank())
            assertTrue("${status.name} has no explanation", status.detail.length > 20)
        }
        assertEquals(1, GestureModelStatus.entries.count { !it.stale })
    }

    @Test
    fun `no status blames the model for a mapping the app owns`() {
        // The old CHANGED text told the user the installed model "still fires the
        // old action", which taught them a mental model that is not true.
        for (status in GestureModelStatus.entries) {
            assertFalse(
                "${status.name} still describes the model as owning the action",
                status.detail.contains("old action"),
            )
        }
    }
}
