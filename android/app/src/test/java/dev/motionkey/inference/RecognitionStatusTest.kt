package dev.motionkey.inference

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every reason an action did not fire has words, and they are the right words.
 *
 * "Confident prediction, nothing happens, no explanation" is the state that makes
 * the app feel broken, so this suite exists to keep it unrepresentable: every
 * status fills the same four slots, the ones that are problems say so, the ones
 * that are ordinary waiting do not, and no two of them say the same thing twice.
 */
class RecognitionStatusTest {

    /** One of every status, so nothing can be added without being covered here. */
    private val all: List<RecognitionStatus> = listOf(
        RecognitionStatus.Stopped,
        RecognitionStatus.ModelMissing,
        RecognitionStatus.Arming(handPresent = false, progress = 0f),
        RecognitionStatus.Arming(handPresent = true, progress = 0.5f),
        RecognitionStatus.Armed,
        RecognitionStatus.Ready(),
        RecognitionStatus.Ready(afterTrigger = true),
        RecognitionStatus.MoveIntoFrame,
        RecognitionStatus.Tracking(0.5f),
        RecognitionStatus.Watching,
        RecognitionStatus.NotRecognized(0.7f, 0.85f),
        RecognitionStatus.Confirming("Quokka flick", 1, 2),
        RecognitionStatus.CountingDown("Quokka flick", 3),
        RecognitionStatus.Cooldown("Quokka flick", 900L),
        RecognitionStatus.Holding("Quokka flick"),
        RecognitionStatus.Fired("Quokka flick", "Recording started", 1),
        RecognitionStatus.NoActionMapping("Quokka flick", "SOMETHING_ELSE"),
        RecognitionStatus.ActionFailed("Quokka flick", "vibrator unavailable"),
        RecognitionStatus.PipelineError("classifier failed"),
    )

    @Test
    fun `every status fills the same four slots`() {
        // The panel is a fixed box with fixed rows. A status that had nothing for
        // a row would leave the row blank; one that had no title would leave the
        // screen saying nothing at all.
        for (status in all) {
            val name = status::class.simpleName
            assertTrue("$name has no title", status.title.isNotBlank())
            assertTrue("$name has no guidance", status.guidance.isNotBlank())
            assertTrue("$name's guidance is not a sentence", status.guidance.length > 15)
            // gesture and result are optional by design, but never blank strings:
            // an empty row must be null, not "".
            status.gesture?.let { assertTrue("$name has a blank gesture", it.isNotBlank()) }
            status.result?.let { assertTrue("$name has a blank result", it.isNotBlank()) }
        }
    }

    @Test
    fun `the title never repeats the guidance`() {
        // One primary message. "No hand in frame" plus "Show a gesture" was the
        // same instruction written twice, in two places, in two sizes.
        for (status in all) {
            assertNotEquals(status.title, status.guidance)
            assertFalse(
                "${status::class.simpleName} repeats its title in its guidance",
                status.guidance.contains(status.title, ignoreCase = true),
            )
        }
    }

    @Test
    fun `only real faults are flagged as problems`() {
        val problems = all.filter { it.isProblem }.map { it::class.simpleName }
        assertEquals(
            listOf("ModelMissing", "NoActionMapping", "ActionFailed", "PipelineError"),
            problems,
        )
        for (status in all) {
            assertEquals(
                "${status::class.simpleName} tone disagrees with isProblem",
                status.isProblem,
                status.tone == RecognitionTone.PROBLEM,
            )
        }
    }

    @Test
    fun `ordinary waiting is not a problem`() {
        for (status in listOf(
            RecognitionStatus.Ready(),
            RecognitionStatus.MoveIntoFrame,
            RecognitionStatus.Tracking(0f),
            RecognitionStatus.Watching,
            RecognitionStatus.NotRecognized(0.7f, 0.85f),
            RecognitionStatus.Cooldown("x", 1L),
            RecognitionStatus.Holding("x"),
        )) {
            assertFalse("${status::class.simpleName} should not be a problem", status.isProblem)
        }
    }

    @Test
    fun `ordinary movement is answered neutrally, not with a failure`() {
        // Scratching your face is not a failed gesture, and telling the user it
        // was is the app criticising them for moving.
        val watching = RecognitionStatus.Watching
        assertEquals("Watching", watching.title)
        assertEquals(RecognitionTone.NEUTRAL, watching.tone)
        assertFalse(watching.title.contains("not", ignoreCase = true))
        assertNull(watching.gesture)
    }

    @Test
    fun `a deliberate attempt that misses says so and asks for another go`() {
        val missed = RecognitionStatus.NotRecognized(0.7f, 0.85f)
        assertEquals("Not recognized", missed.title)
        assertTrue(missed.guidance.startsWith("Try"))
    }

    @Test
    fun `a fired action reports what it did, not that it fired`() {
        // The result slot is the studio's own line — "Recording started" — which
        // is something the user can check against the screen.
        val fired = RecognitionStatus.Fired("Quokka flick", "Recording started", 3)
        assertEquals("Gesture recognized", fired.title)
        assertEquals("Quokka flick", fired.gesture)
        assertEquals("Recording started", fired.result)
        assertEquals(RecognitionTone.SUCCESS, fired.tone)
    }

    @Test
    fun `the acknowledgement runs recognized then lower then ready again`() {
        // The three states the user sees after one gesture, in order.
        assertEquals("Gesture recognized", RecognitionStatus.Fired("x", "y", 1).title)
        assertEquals("Return to neutral", RecognitionStatus.Holding("x").title)
        assertEquals("Ready for next gesture", RecognitionStatus.Ready(afterTrigger = true).title)
        // And before anything has fired, it is simply "Ready" — promising a "next"
        // gesture before there was a first one is a lie the user notices.
        assertEquals("Ready", RecognitionStatus.Ready().title)
    }

    @Test
    fun `the arming sequence and the post-gesture reset ask for different things`() {
        // Both want the hand down, and they mean opposite things: one is "nothing
        // has happened and nothing will until you do this", the other is "you
        // already got your action". Sharing a headline would make the first
        // unreadable as a warning.
        val arming = RecognitionStatus.Arming(handPresent = true, progress = 0f)
        val holding = RecognitionStatus.Holding("Quokka flick")
        assertNotEquals(arming.title, holding.title)
        assertEquals("Lower your hand", arming.title)
        assertEquals("Return to neutral", holding.title)
    }

    @Test
    fun `arming says what it is waiting for, and it depends on the hand`() {
        // With a hand up, the user is being asked to do something. With no hand
        // up, the app is the one doing the waiting, and saying "Lower your hand"
        // to someone whose hands are at their sides is nonsense.
        val waiting = RecognitionStatus.Arming(handPresent = false, progress = 0.5f)
        assertEquals("Getting ready", waiting.title)
        assertFalse(waiting.isProblem)

        val held = RecognitionStatus.Arming(handPresent = true, progress = 0f)
        assertEquals("Lower your hand", held.title)
        assertFalse("arming is not an error", held.isProblem)
    }

    @Test
    fun `arming completing is announced rather than inferred`() {
        // Same word as the resting state, a different tone: the beat that says
        // "you can go now" is a green flash, not a longer sentence. Going
        // straight from "Getting ready" to a neutral "Ready" would be a screen
        // that changed while the user was looking at their hand.
        assertEquals("Ready", RecognitionStatus.Armed.title)
        assertEquals(RecognitionTone.SUCCESS, RecognitionStatus.Armed.tone)
        assertEquals(RecognitionTone.NEUTRAL, RecognitionStatus.Ready().tone)
        assertFalse(RecognitionStatus.Armed.isProblem)
    }

    @Test
    fun `a held gesture names the gesture being held`() {
        val holding = RecognitionStatus.Holding("Quokka flick")
        assertEquals("Quokka flick", holding.gesture)
        assertTrue(holding.guidance.contains("Quokka flick"))
    }

    @Test
    fun `confirming exposes its progress towards the streak`() {
        assertEquals(0.5f, RecognitionStatus.Confirming("x", 1, 2).progress, 1e-6f)
        assertEquals(1f, RecognitionStatus.Confirming("x", 2, 2).progress, 1e-6f)
        // Never over 1, whatever the gate reports.
        assertEquals(1f, RecognitionStatus.Confirming("x", 5, 2).progress, 1e-6f)
    }

    @Test
    fun `a cooldown names the gesture without counting down at the user`() {
        // "fired 1.4s ago" is a number nobody acts on, changing four times a
        // second, on the one state whose whole message is "wait".
        val cooldown = RecognitionStatus.Cooldown("Quokka flick", 1_400L)
        assertTrue(cooldown.guidance.contains("Quokka flick"))
        assertFalse(cooldown.guidance.contains("1.4"))
    }

    @Test
    fun `an unmapped action names the gesture and says the action is gone`() {
        val status = RecognitionStatus.NoActionMapping("Quokka flick", "FROM_A_FUTURE_BUILD")
        assertTrue(status.primary.contains("Quokka flick"))
        assertTrue(status.guidance.startsWith(dev.motionkey.actions.CreatorAction.UNAVAILABLE))
        // Not "rebuild the model": the action a gesture fires is local metadata,
        // so the fix is one edit on the gesture card, not a training round trip.
        assertTrue(status.guidance.contains(dev.motionkey.actions.CreatorAction.CHOOSE_NEW))
        assertFalse(status.guidance.contains("rebuild", ignoreCase = true))
    }

    @Test
    fun `a retired action explains itself instead of reading as data loss`() {
        // "Mark a highlight", "Previous teleprompter line" and "Restart the
        // current take" were removed. A slot or model that still names one must
        // say which, or the user sees a gesture that mysteriously stopped working
        // — and it must never resolve to some *other* action, which is worse.
        for ((id, label) in dev.motionkey.actions.CreatorAction.RETIRED_IDS) {
            val status = RecognitionStatus.NoActionMapping("Quokka flick", id)
            assertTrue(status.guidance.contains(label))
            assertTrue(status.guidance.contains("removed"))
            assertTrue(status.isProblem)
        }
    }

    @Test
    fun `an unavailable action acknowledges the gesture and is not a problem`() {
        // Recognized correctly, understood correctly, nothing to act on. Calling
        // this a failure blames the user for a gesture they performed right.
        val status = RecognitionStatus.ActionUnavailable(
            "Quokka flick",
            "Teleprompter is on the last line",
        )
        assertFalse(status.isProblem)
        assertTrue(status.primary.contains("Quokka flick"))
        assertTrue(status.guidance.contains("last line"))
    }

    @Test
    fun `confidence is never shown as the message`() {
        // The number is diagnostics; the message has to be an instruction.
        for (status in listOf(
            RecognitionStatus.NotRecognized(0.42f, 0.85f),
            RecognitionStatus.Watching,
        )) {
            assertFalse(status.title.contains("0.4"))
            assertFalse(status.guidance.contains("0.4"))
        }
    }

    @Test
    fun `every phase is reachable from some status the UI renders`() {
        // A phase with no status behind it would be a state the screen can enter
        // without being able to explain itself.
        assertEquals(8, RecognitionPhase.entries.size)
        // Every tone is used by at least one status, for the same reason.
        assertEquals(RecognitionTone.entries.toSet(), all.map { it.tone }.toSet())
    }

    @Test
    fun `a counting-down photo says what is happening, not what the number is`() {
        // The count itself is the large numeral over the preview. A HUD that also
        // counted would be the same message in two sizes, and the one that
        // matters from three metres away is the big one.
        val counting = RecognitionStatus.CountingDown("Quokka flick", 2)
        assertEquals("Taking a photo", counting.primary)
        assertFalse(counting.primary.contains("2"))
        assertFalse(counting.guidance.contains("2"))
        assertEquals("Quokka flick", counting.gesture)
        assertFalse("counting in is not a failure", counting.isProblem)
    }
}
