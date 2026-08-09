package dev.motionkey.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The guided recording session's state machine.
 *
 * These are the transitions a user actually walks through — accepted, rejected,
 * retried, replaced, stopped early, continued past the recommended count — and the
 * counts shown while they do. The old flow had none of this: one tap recorded one
 * clip and printed a frame count, so "how many have I got and how many do I still
 * need" was something the user worked out by scrolling.
 */
class CaptureSessionTest {

    private fun gestureSession(recorded: Int = 0) = CaptureSession.forGesture(
        className = "quokka_flick",
        displayName = "Quokka flick",
        minimum = 4,
        recommended = 8,
        recorded = recorded,
    )

    @Test
    fun `a fresh session opens on the first example, counting in`() {
        val session = gestureSession()
        assertEquals("Example 1 of 8", session.progressLine)
        assertEquals(
            CaptureSession.Step.GetReady(CaptureSession.COUNTDOWN_SECONDS),
            session.step,
        )
        assertFalse(session.meetsMinimum)
        assertEquals(4, session.remainingToMinimum)
        assertEquals(8, session.remainingToRecommended)
    }

    @Test
    fun `one count is shown at a time, and it is the example number`() {
        // A user counting themselves in can act on "which example am I on".
        // They cannot act on the minimum or the recommended count, which is why
        // the session no longer prints all three at once.
        assertEquals("Example 6 of 8", gestureSession(recorded = 5).progressLine)
    }

    @Test
    fun `the supporting line has one threshold in it, not two`() {
        // It used to walk three sentences — "4 more needed before you can
        // train", then "3 more for better reliability", then "Enough examples —
        // extra ones still help" — describing the same axis the "Example 6 of 8"
        // counter above it already describes. Someone counting themselves in
        // cannot act on the gap between the minimum and the recommended count.
        assertEquals("4 more needed", gestureSession(recorded = 0).remainingLine)
        assertFalse(gestureSession(recorded = 0).finishable)

        assertEquals("Ready to finish", gestureSession(recorded = 5).remainingLine)
        assertTrue(gestureSession(recorded = 5).finishable)
        assertEquals("Ready to finish", gestureSession(recorded = 8).remainingLine)
    }

    @Test
    fun `an accepted clip advances the count and the example number`() {
        val after = gestureSession(recorded = 2)
            .startRecording()
            .review(ClipVerdict.Accepted)

        assertEquals(3, after.recorded)
        assertEquals(1, after.accepted)
        assertEquals(0, after.rejected)
        assertEquals("Example 4 of 8", after.next().progressLine)
    }

    @Test
    fun `a rejected clip is not counted and repeats the same example`() {
        val after = gestureSession(recorded = 2)
            .startRecording()
            .review(ClipVerdict.Retry(ClipCheck.LEFT_FRAME))

        assertEquals(2, after.recorded)
        assertEquals(0, after.accepted)
        assertEquals(1, after.rejected)
        // Still example 3: a rejection must not consume one of the eight.
        assertEquals("Example 3 of 8", after.progressLine)
        assertEquals(
            CaptureSession.Step.GetReady(CaptureSession.COUNTDOWN_SECONDS),
            after.another().step,
        )
    }

    @Test
    fun `the review step carries the verdict the user reads`() {
        val verdict = ClipVerdict.Retry(ClipCheck.TOO_BRIEF)
        val step = gestureSession().startRecording().review(verdict).step
        assertEquals(CaptureSession.Step.Review(verdict), step)
    }

    @Test
    fun `deleting the last example takes the count back down`() {
        val after = gestureSession(recorded = 3)
            .review(ClipVerdict.Accepted)
            .deleteLast()

        assertEquals(3, after.recorded)
        assertEquals(0, after.accepted)
        assertEquals(
            CaptureSession.Step.GetReady(CaptureSession.COUNTDOWN_SECONDS),
            after.step,
        )
    }

    @Test
    fun `deleting cannot drive the counts negative`() {
        val after = gestureSession(recorded = 0).deleteLast().deleteLast()
        assertEquals(0, after.recorded)
        assertEquals(0, after.accepted)
    }

    @Test
    fun `reaching the recommended count finishes the session`() {
        val after = gestureSession(recorded = 7).review(ClipVerdict.Accepted).next()
        assertEquals(CaptureSession.Step.Finished, after.step)
        assertTrue(after.meetsRecommended)
    }

    @Test
    fun `the user can keep going past the recommended count`() {
        val session = gestureSession(recorded = 8).another()
        assertEquals("Example 9 of 9", session.progressLine)
        assertEquals(
            CaptureSession.Step.GetReady(CaptureSession.COUNTDOWN_SECONDS),
            session.step,
        )
    }

    @Test
    fun `finishing early is allowed and reported honestly`() {
        val early = gestureSession(recorded = 1).review(ClipVerdict.Accepted).finish()
        assertEquals(CaptureSession.Step.Finished, early.step)
        assertFalse(early.meetsMinimum)
        assertTrue(early.summaryLine.contains("2 short"))

        val enough = gestureSession(recorded = 4).finish()
        assertTrue(enough.meetsMinimum)
        assertFalse(enough.summaryLine.contains("short"))
    }

    @Test
    fun `pause holds the session and resume counts in again`() {
        val paused = gestureSession().startRecording().pause()
        assertEquals(CaptureSession.Step.Paused, paused.step)
        assertFalse(paused.capturing)
        assertEquals(
            CaptureSession.Step.GetReady(CaptureSession.COUNTDOWN_SECONDS),
            paused.resume().step,
        )
    }

    @Test
    fun `recording progress is clamped and reported`() {
        val recording = gestureSession().startRecording().recordingProgress(1.4f)
        assertEquals(CaptureSession.Step.Recording(1f), recording.step)
        assertTrue(recording.capturing)
    }

    @Test
    fun `the summary counts what this session added, not what was already there`() {
        val session = gestureSession(recorded = 2)
            .review(ClipVerdict.Accepted)
            .review(ClipVerdict.Retry(ClipCheck.NO_MOVEMENT))
            .review(ClipVerdict.Accepted)
            .finish()

        assertEquals(4, session.recorded)
        assertEquals(2, session.accepted)
        assertEquals(1, session.rejected)
        assertTrue(session.summaryLine.contains("2 added"))
        assertTrue(session.summaryLine.contains("4 on file"))
        // The retry tally went: someone who has just watched a clip be rejected
        // and re-recorded does not need a count of it, and it was the only
        // number in the summary describing the past rather than the state.
        assertFalse(session.summaryLine.contains("retried"))
    }

    @Test
    fun `a gesture session prompts with the user's own name for it`() {
        assertEquals("Perform “Quokka flick”", gestureSession().prompt)
    }

    // --- the everyday-movements class ---------------------------------------- //

    private fun everydaySession(recorded: Int = 0) = CaptureSession.forEveryday(
        className = "_background",
        displayName = "Everyday movements",
        minimum = 3,
        recommended = 6,
        recorded = recorded,
    )

    @Test
    fun `everyday examples ask for a different movement each time`() {
        val prompts = (0 until CaptureSession.EVERYDAY_PROMPTS.size).map {
            everydaySession(recorded = it).prompt
        }
        assertEquals(CaptureSession.EVERYDAY_PROMPTS, prompts)
        // And it cycles rather than running out.
        assertEquals(
            CaptureSession.EVERYDAY_PROMPTS.first(),
            everydaySession(recorded = CaptureSession.EVERYDAY_PROMPTS.size).prompt,
        )
    }

    @Test
    fun `everyday prompts name concrete movements, never a gesture`() {
        // The list has to be specific enough to perform on request — "record
        // ordinary movement" is what users could not act on.
        assertTrue(CaptureSession.EVERYDAY_PROMPTS.size >= 5)
        assertTrue(
            CaptureSession.EVERYDAY_PROMPTS.any { it.contains("no hand", ignoreCase = true) }
        )
        assertTrue(
            CaptureSession.EVERYDAY_PROMPTS.any { it.contains("rest", ignoreCase = true) }
        )
    }

    @Test
    fun `the everyday class carries its own lower minimum`() {
        val session = everydaySession(recorded = 3)
        assertTrue(session.everyday)
        assertTrue(session.meetsMinimum)
        assertEquals("Example 4 of 6", session.progressLine)
    }

    @Test
    fun `starting over drops every example and counts back in from the first`() {
        val session = gestureSession(recorded = 6)
            .review(ClipVerdict.Accepted)
            .restart()

        assertEquals(0, session.recorded)
        assertEquals(0, session.accepted)
        assertEquals(0, session.rejected)
        assertEquals("Example 1 of 8", session.progressLine)
        assertEquals(CaptureSession.Step.GetReady(CaptureSession.COUNTDOWN_SECONDS), session.step)
    }

    @Test
    fun `deleting an example without replacing it holds the session`() {
        // Deleting and immediately counting into a replacement gives the user no
        // chance to decide they are done.
        val session = gestureSession(recorded = 5)
            .review(ClipVerdict.Accepted)
            .deleteLast(CaptureSession.Step.Paused)

        assertEquals(5, session.recorded)
        assertEquals(CaptureSession.Step.Paused, session.step)
    }

    @Test
    fun `the everyday class is introduced by what it buys, not what it collects`() {
        // Three rounds of naming, each further from the model: "Everyday
        // movements" named the data, "Teach when to do nothing" named the task
        // and still needed a sentence of rationale beside it, and this one names
        // the benefit — which is the only part that answers "why would I spend
        // six recordings on this". The rationale is behind the card's own `?`.
        assertEquals("Prevent accidental triggers", CaptureSession.EVERYDAY_TITLE)
        assertTrue(CaptureSession.EVERYDAY_TITLE.length < 40)
        assertTrue(CaptureSession.EVERYDAY_ACTION.length < 24)
        for (example in CaptureSession.EVERYDAY_EXAMPLES) {
            assertTrue("“$example” is not brief", example.length < 30)
        }
        // The internal names never surface.
        val copy = CaptureSession.EVERYDAY_TITLE + CaptureSession.EVERYDAY_ACTION +
            CaptureSession.EVERYDAY_EXAMPLES.joinToString()
        assertFalse(copy.contains("background", ignoreCase = true))
        assertFalse(copy.contains("no command", ignoreCase = true))
        assertFalse(copy.contains("class", ignoreCase = true))
    }
}
