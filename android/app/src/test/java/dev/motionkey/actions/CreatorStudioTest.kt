package dev.motionkey.actions

import dev.motionkey.media.MediaItem
import dev.motionkey.media.MediaKind
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every action in the catalog has to *do* something the user can inspect, and say
 * what it did.
 *
 * Before this existed each action was a `TODO` branch that vibrated and logged, so
 * two different actions were indistinguishable from each other and from nothing
 * happening. Then they moved counters, which proved the binding but left the
 * actions themselves pantomime. These tests are the guarantee that each one
 * changes different state, that the two capture actions ask the camera for a real
 * file, and that the sentence the user is shown describes the result rather than
 * the request.
 */
class CreatorStudioTest {

    private val script = listOf("line one", "line two", "line three")

    private val media = FakeMediaController()

    private fun studio(controller: MediaController = media) = CreatorStudio(script, controller)

    private fun message(result: CreatorResult): String = result.message

    @Test
    fun `a fresh studio is idle with nothing captured`() {
        val snapshot = studio().snapshot
        assertFalse(snapshot.recording)
        assertEquals(0, snapshot.photoCount)
        assertEquals(0, snapshot.videoCount)
        assertEquals(1, snapshot.lineNumber)
        assertEquals("line one", snapshot.scriptLine)
        assertEquals(0L, snapshot.elapsedMillis(50_000L))
    }

    // ---------------------------------------------------------------- catalog

    @Test
    fun `the catalog is exactly the three actions that are complete on their own`() {
        // Closed on purpose. An action earns its place by producing something the
        // user can open, needing no other action to have run first, and being
        // understandable without a second concept. "Previous teleprompter line",
        // "Restart the current take" and "Mark a highlight" each failed one.
        assertEquals(
            listOf(
                "Take a photo",
                "Start or stop video recording",
                "Next teleprompter line",
            ),
            CreatorAction.entries.map { it.label },
        )
    }

    @Test
    fun `no action depends on another one having run first`() {
        // What removing "Mark a highlight" bought. Every action can be the very
        // first thing a user performs, so a gesture can never be recognized
        // correctly and still do nothing because of an ordering rule nobody
        // explained.
        for (action in CreatorAction.entries) {
            val studio = studio(FakeMediaController())
            val result = studio.perform(action, 1_000L)
            assertTrue(
                "${action.id} did nothing as the first action performed: ${result.message}",
                result is CreatorResult.Done,
            )
        }
    }

    @Test
    fun `the removed actions are gone but still explain themselves`() {
        // A slot or a model can still name one. It must not resolve to a
        // *different* action — a gesture that quietly starts taking photos
        // because its old action went away is worse than one that does nothing —
        // and the user is told which action went and what to do about it.
        for (id in listOf("TELEPROMPTER_PREV", "RESTART_TAKE", "MARK_HIGHLIGHT")) {
            assertNull("$id must not resolve", CreatorAction.fromId(id))
            assertTrue(CreatorAction.isRetired(id))
            val note = CreatorAction.unavailableNote(id)
            assertTrue(note.startsWith(CreatorAction.UNAVAILABLE))
            assertTrue(note.contains(CreatorAction.CHOOSE_NEW))
        }
        // An id we have never heard of gets the same treatment: from the user's
        // side "removed" and "never existed" are one situation with one fix.
        val unknown = CreatorAction.unavailableNote("SOMETHING_ELSE")
        assertTrue(unknown.startsWith(CreatorAction.UNAVAILABLE))
        assertTrue(unknown.contains(CreatorAction.CHOOSE_NEW))
    }

    @Test
    fun `every action explains what the user will see`() {
        for (action in CreatorAction.entries) {
            assertTrue("${action.id} has no evidence line", action.evidence.isNotBlank())
        }
    }

    // -------------------------------------------------------------- recording

    @Test
    fun `toggling recording starts a real recording and a running timer`() {
        val studio = studio()
        assertEquals(
            "Recording started",
            message(studio.perform(CreatorAction.TOGGLE_RECORDING, 1_000L)),
        )
        assertTrue(studio.snapshot.recording)
        assertEquals(listOf(1_000L), media.started)
        assertEquals(5_000L, studio.snapshot.elapsedMillis(6_000L))
    }

    @Test
    fun `a camera that cannot record says so instead of pretending`() {
        val studio = studio(FakeMediaController(canRecord = false))
        val result = studio.perform(CreatorAction.TOGGLE_RECORDING, 0L)

        assertTrue(result is CreatorResult.Unavailable)
        // The one thing that must not happen: a timer running with no file
        // behind it, which is the whole failure mode this catalog was trimmed
        // to eliminate.
        assertFalse(studio.snapshot.recording)
    }

    @Test
    fun `toggling again stops it and reports the length`() {
        val studio = studio()
        studio.perform(CreatorAction.TOGGLE_RECORDING, 1_000L)
        val result = studio.perform(CreatorAction.TOGGLE_RECORDING, 13_500L)

        // Named as a saved artefact, not just a state change: "stopped" tells the
        // creator the camera changed, "saved" tells them they have a file. And it
        // says "video", never "take" — camera-crew shorthand on a screen whose
        // whole job is telling a first-time user what just happened.
        assertEquals("Video saved — 0:12", message(result))
        assertFalse(studio.snapshot.recording)
        assertEquals(12_500L, media.lastDuration)
        // The length of the finished take stays on screen.
        assertEquals(12_500L, studio.snapshot.elapsedMillis(99_000L))
    }

    @Test
    fun `a saved video appears once the file lands`() {
        val studio = studio()
        studio.perform(CreatorAction.TOGGLE_RECORDING, 0L)
        studio.perform(CreatorAction.TOGGLE_RECORDING, 4_000L)
        assertEquals(0, studio.snapshot.videoCount)

        // The container finalizes asynchronously; this is the callback.
        studio.onVideoSaved(
            MediaItem(File("/tmp/video_0.mp4"), MediaKind.VIDEO, 0L, durationMs = 4_000L)
        )

        assertEquals(1, studio.snapshot.videoCount)
        assertEquals("Videos: 1", studio.snapshot.videoLabel)
        assertEquals(4_000L, studio.snapshot.latestVideo?.durationMs)
    }

    // ----------------------------------------------------------------- photos

    @Test
    fun `taking a photo asks the camera for a file and arms the shutter`() {
        val studio = studio()
        assertEquals(0, studio.snapshot.photoCount)
        assertFalse(studio.snapshot.shutterActive(1_000L))

        val result = studio.perform(CreatorAction.TAKE_PHOTO, 1_000L)

        assertEquals("Photo 1 captured", message(result))
        assertEquals(1, studio.snapshot.photoCount)
        assertEquals("Photos: 1", studio.snapshot.photoLabel)
        // A real file was claimed, not just a counter moved.
        assertEquals(1, media.photos.size)
        assertEquals(media.photos.single().file, studio.snapshot.latestPhoto?.file)
        // The shutter flash is on for a beat and then gone, so a photo taken ten
        // seconds ago does not look like one taken now.
        assertTrue(studio.snapshot.shutterActive(1_100L))
        assertFalse(studio.snapshot.shutterActive(1_000L + CreatorStudio.SHUTTER_MILLIS))

        studio.perform(CreatorAction.TAKE_PHOTO, 5_000L)
        assertEquals(2, studio.snapshot.photoCount)
    }

    @Test
    fun `a photo with no camera frame is unavailable, not counted`() {
        val studio = studio(FakeMediaController(canCapture = false))
        val result = studio.perform(CreatorAction.TAKE_PHOTO, 0L)

        assertTrue(result is CreatorResult.Unavailable)
        assertEquals(0, studio.snapshot.photoCount)
    }

    @Test
    fun `photos can be captured while a take is rolling`() {
        val studio = studio()
        studio.perform(CreatorAction.TOGGLE_RECORDING, 0L)
        studio.perform(CreatorAction.TAKE_PHOTO, 7_000L)

        assertTrue(studio.snapshot.recording)
        assertEquals(1, studio.snapshot.photoCount)
    }

    @Test
    fun `the newest capture of either kind is the one shown`() {
        val studio = studio()
        studio.onPhotoSaved(MediaItem(File("/tmp/photo_100.jpg"), MediaKind.PHOTO, 100L))
        studio.onVideoSaved(MediaItem(File("/tmp/video_300.mp4"), MediaKind.VIDEO, 300L))
        assertEquals(300L, studio.snapshot.latestMedia?.capturedAtMs)

        studio.onPhotoSaved(MediaItem(File("/tmp/photo_500.jpg"), MediaKind.PHOTO, 500L))
        assertEquals(500L, studio.snapshot.latestMedia?.capturedAtMs)
    }

    // ----------------------------------------------------------- teleprompter

    @Test
    fun `the teleprompter advances and reports its position`() {
        val studio = studio()
        assertEquals(
            "Teleprompter advanced — line 2 of 3",
            message(studio.perform(CreatorAction.TELEPROMPTER_NEXT, 0L)),
        )
        assertEquals("line two", studio.snapshot.scriptLine)
    }

    @Test
    fun `the teleprompter says so at the end rather than pretending`() {
        val studio = studio()
        repeat(script.size) { studio.perform(CreatorAction.TELEPROMPTER_NEXT, 0L) }
        val result = studio.perform(CreatorAction.TELEPROMPTER_NEXT, 0L)
        assertTrue(result is CreatorResult.Unavailable)
        assertEquals(script.size, studio.snapshot.lineNumber)
    }

    @Test
    fun `the teleprompter exposes the line coming next, so advancing looks like movement`() {
        val studio = CreatorStudio(listOf("one", "two", "three"), media)
        assertEquals("one", studio.snapshot.scriptLine)
        assertEquals("two", studio.snapshot.nextScriptLine)

        studio.perform(CreatorAction.TELEPROMPTER_NEXT, 0L)

        assertEquals("two", studio.snapshot.scriptLine)
        assertEquals("three", studio.snapshot.nextScriptLine)
        // At the end there is nothing coming, and nothing invented.
        studio.perform(CreatorAction.TELEPROMPTER_NEXT, 0L)
        assertEquals("", studio.snapshot.nextScriptLine)
    }

    @Test
    fun `the teleprompter position is stated rather than abbreviated`() {
        val studio = CreatorStudio(listOf("first line", "second line"), media)
        assertEquals("Teleprompter line 1 of 2", studio.snapshot.teleprompterLabel)
        studio.perform(CreatorAction.TELEPROMPTER_NEXT, 0L)
        assertEquals("Teleprompter line 2 of 2", studio.snapshot.teleprompterLabel)
        assertEquals("second line", studio.snapshot.scriptLine)
    }

    @Test
    fun `the teleprompter shows where you were as well as where you are`() {
        // Three lines on screen at once is what makes advancing read as travel
        // down a script rather than as the text mysteriously changing — which,
        // from across a room, is also what a bug looks like.
        val studio = CreatorStudio(listOf("one", "two", "three"), media)
        assertEquals("", studio.snapshot.previousScriptLine)

        studio.perform(CreatorAction.TELEPROMPTER_NEXT, 0L)

        assertEquals("one", studio.snapshot.previousScriptLine)
        assertEquals("two", studio.snapshot.scriptLine)
        assertEquals("three", studio.snapshot.nextScriptLine)
    }

    @Test
    fun `advancing raises a confirmation that then goes away`() {
        val studio = studio()
        assertFalse(studio.snapshot.advanceActive(0L))

        studio.perform(CreatorAction.TELEPROMPTER_NEXT, 1_000L)

        assertTrue(studio.snapshot.advanceActive(1_100L))
        // And it is gone before the user has finished reading the new line, so
        // it cannot be mistaken for a verdict on whatever happens next.
        assertFalse(studio.snapshot.advanceActive(1_000L + CreatorStudio.ADVANCE_MILLIS))
    }

    @Test
    fun `exactly one line moves per advance`() {
        // The gate is what stops a held gesture walking the script; this is the
        // other half — one call, one line, with no way to skip.
        val studio = CreatorStudio(listOf("a", "b", "c", "d"), media)
        repeat(3) { i ->
            studio.perform(CreatorAction.TELEPROMPTER_NEXT, i * 1_000L)
            assertEquals(i + 2, studio.snapshot.lineNumber)
        }
    }

    @Test
    fun `the script can be put back to the start, and no gesture can do it`() {
        // Rewinding is deliberately not in the catalog: a shortcut whose whole
        // effect is undoing what another shortcut just did is indistinguishable
        // on camera from the app forgetting what it did. It lives on the Control
        // screen, where the user is already standing at the phone.
        val studio = studio()
        studio.perform(CreatorAction.TELEPROMPTER_NEXT, 0L)
        studio.perform(CreatorAction.TELEPROMPTER_NEXT, 1_000L)
        assertEquals(3, studio.snapshot.lineNumber)

        studio.resetScript()

        assertEquals(1, studio.snapshot.lineNumber)
        assertEquals("line one", studio.snapshot.scriptLine)
        assertFalse(studio.snapshot.advanceActive(1_100L))
        assertTrue(
            "no action may rewind the script",
            CreatorAction.entries.none { action ->
                val other = studio(FakeMediaController())
                other.perform(CreatorAction.TELEPROMPTER_NEXT, 0L)
                val before = other.snapshot.line
                other.perform(action, 1_000L)
                other.snapshot.line < before
            },
        )
    }

    @Test
    fun `script progress runs from the first line to the last`() {
        val studio = CreatorStudio(listOf("a", "b", "c"), media)
        assertEquals(0f, studio.snapshot.scriptProgress, 1e-6f)
        studio.perform(CreatorAction.TELEPROMPTER_NEXT, 0L)
        assertEquals(0.5f, studio.snapshot.scriptProgress, 1e-6f)
        studio.perform(CreatorAction.TELEPROMPTER_NEXT, 0L)
        assertEquals(1f, studio.snapshot.scriptProgress, 1e-6f)
        assertTrue(studio.snapshot.atScriptEnd)
    }

    @Test
    fun `the demo script is short enough to read from across a room`() {
        assertTrue(CreatorStudio.DEMO_SCRIPT.size >= 5)
        for (line in CreatorStudio.DEMO_SCRIPT) {
            assertTrue("blank line in the demo script", line.isNotBlank())
            // One line of a phone-width HUD. Anything longer wraps or gets
            // ellipsised, and a teleprompter that hides half its own line is
            // demonstrating the opposite of what it is there to demonstrate.
            assertTrue("“$line” is too long to read at a glance", line.length <= 34)
        }
    }

    // ------------------------------------------------- one action, one effect

    @Test
    fun `every action produces a distinct visible result`() {
        // The property that matters: no two actions can look the same to the user.
        val results = CreatorAction.entries.map { action ->
            message(studio(FakeMediaController()).perform(action, 1_000L))
        }
        assertEquals(results.size, results.toSet().size)
        for (result in results) assertTrue(result.isNotBlank())
    }

    @Test
    fun `each action moves a different piece of visible state`() {
        // Not just "something changed" — the specific thing the user is told
        // changed. This is what makes the demo evidence rather than a claim.
        val recording = studio(FakeMediaController())
            .also { it.perform(CreatorAction.TOGGLE_RECORDING, 0L) }
        assertTrue(recording.snapshot.recording)

        val photo = studio(FakeMediaController())
            .also { it.perform(CreatorAction.TAKE_PHOTO, 0L) }
        assertEquals(1, photo.snapshot.photoCount)

        val next = studio(FakeMediaController())
            .also { it.perform(CreatorAction.TELEPROMPTER_NEXT, 0L) }
        assertEquals(2, next.snapshot.lineNumber)
    }

    @Test
    fun `every action changes the studio state it claims to`() {
        for (action in CreatorAction.entries) {
            val studio = studio(FakeMediaController())
            val before = studio.snapshot.copy(lastResult = null, lastResultAtMs = 0L)
            studio.perform(action, 1_000L)
            val after = studio.snapshot.copy(lastResult = null, lastResultAtMs = 0L)
            assertNotEquals("$action changed nothing", before, after)
        }
    }

    // ------------------------------------------------------------- the words

    @Test
    fun `the strip says what happened in words, not camera shorthand`() {
        val studio = studio(FakeMediaController())
        assertEquals("Ready", studio.snapshot.statusLabel)

        studio.perform(CreatorAction.TOGGLE_RECORDING, 1_000L)
        assertEquals("Recording", studio.snapshot.statusLabel)

        studio.perform(CreatorAction.TOGGLE_RECORDING, 3_000L)
        assertEquals("Recording stopped", studio.snapshot.statusLabel)
        assertEquals("Photos: 0", studio.snapshot.photoLabel)
    }

    @Test
    fun `no label is an unexplained abbreviation`() {
        val studio = studio(FakeMediaController())
        studio.perform(CreatorAction.TOGGLE_RECORDING, 0L)
        val labels = listOf(
            studio.snapshot.statusLabel,
            studio.snapshot.photoLabel,
            studio.snapshot.videoLabel,
            studio.snapshot.teleprompterLabel,
            studio.snapshot.recordingLabel(4_000L),
        )
        // "Take" joins the list: it is camera-crew shorthand for a video, and a
        // creator who reads "Stop" next to it can lose one by tapping the wrong
        // thing. Everything the user reads says "video".
        for (banned in listOf("REC", "IDLE", "TAKE", "Take", "★")) {
            assertTrue(
                "“$banned” is back on the strip",
                labels.none { it.contains(banned) },
            )
        }
    }

    @Test
    fun `the recording line is about the camera, never about recognition`() {
        // Two independent systems. This line says only what the camera is doing;
        // whether gesture control is running is the recognition state's business.
        val studio = studio(FakeMediaController())
        assertEquals("Not recording", studio.snapshot.recordingLabel(0L))

        studio.perform(CreatorAction.TOGGLE_RECORDING, 0L)
        assertEquals("Video recording: 0:12", studio.snapshot.recordingLabel(12_000L))

        studio.perform(CreatorAction.TOGGLE_RECORDING, 12_000L)
        assertEquals("Video saved: 0:12", studio.snapshot.recordingLabel(30_000L))

        for (label in listOf(
            studio.snapshot.recordingLabel(0L),
            studio.snapshot.statusLabel,
        )) {
            assertFalse(label.contains("gesture", ignoreCase = true))
            assertFalse(label.contains("recogni", ignoreCase = true))
        }
    }

    @Test
    fun `the last result is remembered for the screen to show`() {
        val studio = studio()
        studio.perform(CreatorAction.TOGGLE_RECORDING, 4_200L)
        assertEquals("Recording started", studio.snapshot.lastResult)
        assertEquals(4_200L, studio.snapshot.lastResultAtMs)
    }

    @Test
    fun `the clock reads like a camera`() {
        assertEquals("0:00", CreatorStudio.clock(0))
        assertEquals("0:09", CreatorStudio.clock(9_400))
        assertEquals("1:00", CreatorStudio.clock(60_000))
        assertEquals("12:05", CreatorStudio.clock(725_000))
        assertEquals("0:00", CreatorStudio.clock(-5_000))
    }

    @Test
    fun `the default script has something to advance through`() {
        assertTrue(CreatorStudio.DEMO_SCRIPT.size >= 3)
        assertTrue(CreatorStudio.DEMO_SCRIPT.all { it.isNotBlank() })
    }

    @Test
    fun `reset returns to a clean slate`() {
        // Called every time gesture control starts. Nothing from the last
        // session may be on screen when the next one begins: a photo count from
        // twenty minutes ago is indistinguishable from one produced a second ago.
        val studio = studio()
        studio.perform(CreatorAction.TOGGLE_RECORDING, 0L)
        studio.perform(CreatorAction.TAKE_PHOTO, 1_000L)
        studio.perform(CreatorAction.TELEPROMPTER_NEXT, 2_000L)
        studio.perform(CreatorAction.TOGGLE_RECORDING, 3_000L)

        studio.reset()

        assertFalse(studio.snapshot.recording)
        assertEquals(0, studio.snapshot.photoCount)
        assertEquals(0L, studio.snapshot.lastTakeMillis)
        assertEquals(1, studio.snapshot.lineNumber)
        assertNull(studio.snapshot.lastResult)
        assertEquals("Ready", studio.snapshot.statusLabel)
        assertEquals(script, studio.snapshot.script)
    }

    // -------------------------------------------- the surface follows config

    @Test
    fun `hiding a section clears the state behind it`() {
        // The stale-state bug: re-point the recording gesture at photos and the
        // take duration from twenty minutes ago stays on screen, looking exactly
        // as current as the photo count next to it.
        val studio = studio()
        studio.perform(CreatorAction.TOGGLE_RECORDING, 0L)
        studio.perform(CreatorAction.TELEPROMPTER_NEXT, 1_000L)
        studio.perform(CreatorAction.TOGGLE_RECORDING, 8_000L)
        assertEquals(8_000L, studio.snapshot.lastTakeMillis)

        studio.retain(CreatorSections(photos = true))

        assertEquals(0L, studio.snapshot.lastTakeMillis)
        assertFalse(studio.snapshot.stopped)
        assertEquals(1, studio.snapshot.lineNumber)
        assertEquals("Not recording", studio.snapshot.recordingLabel(99_000L))
    }

    @Test
    fun `switching configuration drops the last result too`() {
        // The newest line on screen describing an action the surface no longer
        // shows is the most confusing kind of stale.
        val studio = studio()
        studio.perform(CreatorAction.TAKE_PHOTO, 0L)
        assertEquals("Photo 1 captured", studio.snapshot.lastResult)

        studio.retain(CreatorSections(teleprompter = true))

        assertNull(studio.snapshot.lastResult)
    }

    @Test
    fun `a take is never left rolling into a configuration that cannot stop it`() {
        val studio = studio()
        studio.perform(CreatorAction.TOGGLE_RECORDING, 0L)
        assertTrue(studio.snapshot.recording)

        studio.retain(CreatorSections(photos = true))

        assertFalse(studio.snapshot.recording)
        // And the camera was actually told, so the file finalizes.
        assertEquals(1, media.stopped.size)
    }

    @Test
    fun `retaining the same sections keeps the last result`() {
        val studio = studio()
        studio.retain(CreatorSections.ALL)
        studio.perform(CreatorAction.TAKE_PHOTO, 0L)
        studio.retain(CreatorSections.ALL)
        assertEquals("Photo 1 captured", studio.snapshot.lastResult)
    }
}
