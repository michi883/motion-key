package dev.motionkey.capture

import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The guided session end to end: countdown → capture → verdict → next example,
 * with the files on disk to match.
 *
 * Driven on virtual time with a fake recorder, so each case pins one behaviour the
 * user depends on: an accepted clip is kept and counted, a rejected one is deleted
 * and *not* counted, stopping mid-clip leaves nothing behind, and the session ends
 * itself at the recommended count instead of looping forever.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CaptureDriverTest {

    @get:Rule
    val temp = TemporaryFolder()

    /** A recorder that writes a stub file and reports whatever stats the test wants. */
    private class FakeRecorder(var stats: ClipStats = GOOD) : ClipRecorder {
        override var isRecording = false
            private set
        var started = 0
        var discarded = 0

        override fun start() {
            isRecording = true
            started++
        }

        override fun stop(outFile: File): Int {
            isRecording = false
            outFile.parentFile?.mkdirs()
            outFile.writeText("stub clip\n")
            return stats.frames
        }

        override fun discard() {
            isRecording = false
            discarded++
        }

        override fun stats(): ClipStats = stats

        companion object {
            val GOOD = ClipStats(40, 40, 40, 0.2f, 0.02f, 2500L)
            val NO_FRAMES = ClipStats.EMPTY
        }
    }

    private fun session(recorded: Int = 0, minimum: Int = 4, recommended: Int = 8) =
        CaptureSession.forGesture(
            className = "quokka_flick",
            displayName = "Quokka flick",
            minimum = minimum,
            recommended = recommended,
            recorded = recorded,
        )

    @Test
    fun `one example is counted in, recorded, accepted and filed`() = runTest {
        val recorder = FakeRecorder()
        val library = DemoLibrary(temp.root)
        var changes = 0
        val driver = CaptureDriver(recorder, library, this, { changes++ })

        driver.start(session())
        // Counting in: nothing is recording yet.
        advanceTimeBy(500)
        assertEquals(
            CaptureSession.Step.GetReady(CaptureSession.COUNTDOWN_SECONDS),
            driver.session.value?.step,
        )
        assertFalse(recorder.isRecording)

        // Through the countdown and into the clip.
        advanceTimeBy(3_100)
        assertTrue(recorder.isRecording)
        assertTrue(driver.session.value?.step is CaptureSession.Step.Recording)

        // Through the clip: accepted, filed, counted.
        advanceTimeBy(2_600)
        val step = driver.session.value?.step
        assertTrue("step was $step", step is CaptureSession.Step.Review)
        assertEquals(ClipVerdict.Accepted, (step as CaptureSession.Step.Review).verdict)
        assertEquals(1, driver.session.value?.recorded)
        assertEquals(1, library.count("quokka_flick"))
        assertEquals(1, changes)

        driver.close()
    }

    @Test
    fun `an accepted example advances to the next one on its own`() = runTest {
        val driver = CaptureDriver(FakeRecorder(), DemoLibrary(temp.root), this)
        driver.start(session())

        advanceTimeBy(3_100 + 2_600 + CaptureSession.REVIEW_HOLD_MILLIS + 100)
        // No tap in between: this is the whole point of a session.
        assertEquals("Example 2 of 8", driver.session.value?.progressLine)
        driver.close()
    }

    @Test
    fun `a rejected example is deleted, uncounted, and waits for the user`() = runTest {
        val recorder = FakeRecorder(FakeRecorder.NO_FRAMES)
        val library = DemoLibrary(temp.root)
        var changes = 0
        val driver = CaptureDriver(recorder, library, this, { changes++ })

        driver.start(session())
        advanceUntilIdle()

        val step = driver.session.value?.step
        assertTrue(step is CaptureSession.Step.Review)
        assertFalse((step as CaptureSession.Step.Review).verdict.accepted)
        assertEquals(0, driver.session.value?.recorded)
        // The file must not survive: training would otherwise learn from it.
        assertEquals(0, library.count("quokka_flick"))
        assertEquals(0, changes)
        // And the loop has stopped rather than charging into another failure.
        assertEquals(1, recorder.started)

        driver.close()
    }

    @Test
    fun `retrying a rejection records the same example again`() = runTest {
        val recorder = FakeRecorder(FakeRecorder.NO_FRAMES)
        val library = DemoLibrary(temp.root)
        val driver = CaptureDriver(recorder, library, this)

        driver.start(session())
        advanceUntilIdle()
        assertEquals("Example 1 of 8", driver.session.value?.progressLine)

        recorder.stats = FakeRecorder.GOOD
        driver.again()
        advanceTimeBy(3_100 + 2_600)

        assertEquals(1, driver.session.value?.recorded)
        assertEquals(1, library.count("quokka_flick"))
        assertEquals(2, recorder.started)
        driver.close()
    }

    @Test
    fun `replacing the last example deletes its file and un-counts it`() = runTest {
        val library = DemoLibrary(temp.root)
        val driver = CaptureDriver(FakeRecorder(), library, this)

        driver.start(session())
        advanceTimeBy(3_100 + 2_600)
        assertEquals(1, library.count("quokka_flick"))

        driver.deleteLastAndRetry()
        assertEquals(0, library.count("quokka_flick"))
        assertEquals(0, driver.session.value?.recorded)
        driver.close()
    }

    @Test
    fun `pausing mid-clip throws the part-recorded clip away`() = runTest {
        val recorder = FakeRecorder()
        val library = DemoLibrary(temp.root)
        val driver = CaptureDriver(recorder, library, this)

        driver.start(session())
        advanceTimeBy(3_100 + 500) // recording, half a clip in
        assertTrue(recorder.isRecording)

        driver.pause()
        assertEquals(CaptureSession.Step.Paused, driver.session.value?.step)
        assertEquals(1, recorder.discarded)
        assertFalse(recorder.isRecording)
        // Nothing half-written reached the library.
        assertEquals(0, library.count("quokka_flick"))

        // Time passing while paused records nothing.
        advanceTimeBy(10_000)
        assertEquals(CaptureSession.Step.Paused, driver.session.value?.step)
        assertEquals(1, recorder.started)

        driver.resume()
        advanceTimeBy(3_100 + 2_600)
        assertEquals(1, driver.session.value?.recorded)
        driver.close()
    }

    @Test
    fun `stopping ends the session and keeps what was recorded`() = runTest {
        val library = DemoLibrary(temp.root)
        val driver = CaptureDriver(FakeRecorder(), library, this)

        driver.start(session())
        advanceTimeBy(3_100 + 2_600)
        driver.finish()

        assertEquals(CaptureSession.Step.Finished, driver.session.value?.step)
        assertEquals(1, library.count("quokka_flick"))
        // A finished session records nothing more, however long it is left open.
        advanceTimeBy(30_000)
        assertEquals(1, library.count("quokka_flick"))
        driver.close()
    }

    @Test
    fun `the session stops itself at the recommended count`() = runTest {
        val library = DemoLibrary(temp.root)
        val driver = CaptureDriver(FakeRecorder(), library, this)

        // Two short of the recommended three.
        driver.start(session(recorded = 1, minimum = 1, recommended = 3))
        advanceUntilIdle()

        assertEquals(CaptureSession.Step.Finished, driver.session.value?.step)
        assertEquals(3, driver.session.value?.recorded)
        assertEquals(2, library.count("quokka_flick"))
        driver.close()
    }

    @Test
    fun `closing clears the session so Teach shows its list again`() = runTest {
        val driver = CaptureDriver(FakeRecorder(), DemoLibrary(temp.root), this)
        driver.start(session())
        advanceTimeBy(3_100 + 500)

        driver.close()
        assertNull(driver.session.value)
        assertFalse(driver.isActive)
        advanceUntilIdle()
        assertNull(driver.session.value)
    }

    @Test
    fun `everyday clips are judged by the everyday rules`() = runTest {
        val library = DemoLibrary(temp.root)
        // An empty frame: rejected for a gesture, accepted for everyday movements.
        val recorder = FakeRecorder(ClipStats(40, 0, 0, 0f, 0f, 2500L))
        val driver = CaptureDriver(recorder, library, this)

        driver.start(
            CaptureSession.forEveryday("_background", "Everyday movements", 3, 6, 0)
        )
        advanceTimeBy(3_100 + 2_600)

        val step = driver.session.value?.step
        assertEquals(
            ClipVerdict.Accepted,
            (step as CaptureSession.Step.Review).verdict,
        )
        assertEquals(1, library.count("_background"))
        driver.close()
    }

    @Test
    fun `an external deletion is reflected in the open session`() = runTest {
        val library = DemoLibrary(temp.root)
        val driver = CaptureDriver(FakeRecorder(), library, this)
        driver.start(session(recorded = 3))
        driver.syncRecorded(2)
        assertEquals(2, driver.session.value?.recorded)
        driver.close()
    }

    @Test
    fun `starting over deletes every example and counts back in`() = runTest {
        val library = DemoLibrary(temp.newFolder("demos"))
        val recorder = FakeRecorder()
        val driver = CaptureDriver(recorder, library, backgroundScope)

        driver.start(session())
        advanceTimeBy(20_000)
        advanceUntilIdle()
        assertTrue(library.count("quokka_flick") > 0)

        driver.restart()
        advanceUntilIdle()

        // Every file gone, the session counting into example 1 again.
        assertEquals(0, library.count("quokka_flick"))
        val open = driver.session.value!!
        assertEquals(0, open.recorded)
        assertEquals("Example 1 of 8", open.progressLine)
    }

    @Test
    fun `deleting the last example holds the session instead of recording again`() = runTest {
        val library = DemoLibrary(temp.newFolder("demos"))
        val recorder = FakeRecorder()
        val driver = CaptureDriver(recorder, library, backgroundScope)

        driver.start(session())
        advanceTimeBy(6_000)
        advanceUntilIdle()
        val before = library.count("quokka_flick")
        assertTrue(before > 0)
        val startedBefore = recorder.started

        driver.deleteLast()
        advanceUntilIdle()

        assertEquals(before - 1, library.count("quokka_flick"))
        assertEquals(CaptureSession.Step.Paused, driver.session.value!!.step)
        // Nothing was recorded on its own: the user decides what happens next.
        assertEquals(startedBefore, recorder.started)
    }

    @Test
    fun `starting over on a class with no clips is harmless`() = runTest {
        val library = DemoLibrary(temp.newFolder("demos"))
        val driver = CaptureDriver(FakeRecorder(), library, backgroundScope)

        driver.start(session())
        driver.restart()
        advanceUntilIdle()

        assertEquals(0, driver.session.value!!.recorded)
    }
}
