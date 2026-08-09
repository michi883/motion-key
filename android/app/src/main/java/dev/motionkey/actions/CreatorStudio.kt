package dev.motionkey.actions

import dev.motionkey.media.MediaItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What performing a creator action produced, in the words the user reads.
 *
 * [Unavailable] is not a failure: the action exists, the gesture was recognized,
 * and the app understood it — there was simply nothing for it to act on (no
 * camera frame yet, a camera that will not record, a script already on its last
 * line). Reporting it as a failure would blame the user for a gesture they
 * performed correctly; reporting it as a success would count a capture that does
 * not exist.
 */
sealed interface CreatorResult {
    val message: String

    data class Done(override val message: String) : CreatorResult
    data class Unavailable(override val message: String) : CreatorResult
}

/**
 * Issues the real capture a creator action asks for.
 *
 * The seam that keeps [CreatorStudio] pure. The studio decides *whether* a photo
 * should be taken and owns everything the screen draws; this takes the picture.
 * `dev.motionkey.media.CameraMediaController` is the Android implementation;
 * tests inject a fake and assert the calls.
 *
 * Every method returns synchronously with the [MediaItem] it committed to, so the
 * count the user sees and the file on disk cannot disagree — the bytes may still
 * be being written, but the file is named and claimed.
 */
interface MediaController {

    /** Captures a photo now, or null when there is no camera frame to capture. */
    fun capturePhoto(nowMs: Long): MediaItem?

    /** Begins a real video recording. Returns false when the camera cannot. */
    fun startRecording(nowMs: Long): Boolean

    /**
     * Ends the recording.
     *
     * The file finalizes asynchronously; [CreatorStudio.onVideoSaved] is called
     * when it lands. [durationMs] is the studio's own timer, which is what the
     * user watched, rather than whatever the container rounds to.
     */
    fun stopRecording(nowMs: Long, durationMs: Long)

    companion object {
        /**
         * No camera. Every capture reports that it could not happen, which is the
         * honest answer on a JVM test or a benchmark harness — and keeps a
         * counter from climbing for a photo that does not exist.
         */
        val NONE = object : MediaController {
            override fun capturePhoto(nowMs: Long): MediaItem? = null
            override fun startRecording(nowMs: Long): Boolean = false
            override fun stopRecording(nowMs: Long, durationMs: Long) = Unit
        }
    }
}

/**
 * The creator surface the actions act on: a take that is really recording, real
 * photos on disk, and a teleprompter position.
 *
 * Every entry in [CreatorAction] used to be a `TODO` branch that vibrated and
 * logged, so two different actions were indistinguishable from each other and
 * from nothing happening. Then they moved counters, which proved the *binding*
 * worked but left the actions themselves pantomime — a photo count that climbed
 * with no photo behind it.
 *
 * Now the two capture actions produce files ([MediaController]) and the state
 * here is a view of what this session has captured. The rule for adding
 * anything: **the evidence must not be the sentence describing it, and it must
 * outlive the process.** A result string is written by the same code that would
 * write it if nothing had happened; a video you can play back tomorrow is not.
 *
 * ## The snapshot is one session, not all of history
 *
 * [photos] and [videos] hold what *this* run of gesture control captured. Opening
 * gesture control and being shown a photo count from yesterday, or a take
 * duration from a gesture the user has since re-pointed, is the staleness that
 * makes the surface unreadable: it looks exactly as live as the row next to it.
 * Everything ever captured lives in `MediaLibrary` and is reached through the
 * Media destination, which is always one tap away.
 *
 * Pure Kotlin: no Android imports, so `CreatorStudioTest` asserts every action's
 * effect on the JVM with a fake controller. [perform] is called from the camera
 * analysis thread and read from the UI, hence the synchronization and the
 * [StateFlow].
 */
class CreatorStudio(
    private val script: List<String> = DEMO_SCRIPT,
    private val media: MediaController = MediaController.NONE,
) {

    /** Everything the creator surface draws. */
    data class Snapshot(
        val recording: Boolean = false,
        /** Wall clock at which the current take started recording; 0 when stopped. */
        val recordingSinceMs: Long = 0L,
        /** Duration of the video that just stopped, so it stays on screen. */
        val lastTakeMillis: Long = 0L,
        /** True once a video has been recorded and stopped, so "Ready" is not a lie. */
        val stopped: Boolean = false,
        /** Photos captured this session, newest first. */
        val photos: List<MediaItem> = emptyList(),
        /** Videos recorded this session, newest first. */
        val videos: List<MediaItem> = emptyList(),
        /** Wall clock of the most recent capture, for the shutter flash. */
        val lastPhotoAtMs: Long = 0L,
        val line: Int = 0,
        val script: List<String> = emptyList(),
        /** Which parts of this are worth drawing — see [CreatorSections]. */
        val sections: CreatorSections = CreatorSections.ALL,
        /** Human-readable result of the last action — what the user is told happened. */
        val lastResult: String? = null,
        val lastResultAtMs: Long = 0L,
        /** Wall clock of the last teleprompter advance, for the "Next line" flash. */
        val lastAdvanceAtMs: Long = 0L,
    ) {

        val photoCount: Int get() = photos.size

        val videoCount: Int get() = videos.size

        val latestPhoto: MediaItem? get() = photos.firstOrNull()

        val latestVideo: MediaItem? get() = videos.firstOrNull()

        /** The newest capture of either kind — the one thumbnail on the Control screen. */
        val latestMedia: MediaItem?
            get() = listOfNotNull(latestPhoto, latestVideo).maxByOrNull { it.capturedAtMs }

        val scriptLine: String get() = script.getOrElse(line) { "" }

        /** The line just delivered, dimmed on screen so advancing visibly moves text. */
        val previousScriptLine: String get() = script.getOrElse(line - 1) { "" }

        /** The line after the current one, dimmed on screen for the same reason. */
        val nextScriptLine: String get() = script.getOrElse(line + 1) { "" }

        val lineNumber: Int get() = line + 1

        /** 0..1 through the script, for the progress bar. */
        val scriptProgress: Float
            get() = if (script.size <= 1) 1f else line.toFloat() / (script.size - 1)

        val atScriptEnd: Boolean get() = line >= script.lastIndex

        /**
         * The labels the creator surface shows, written out in words.
         *
         * "REC", "IDLE" and "TAKE" were camera-operator shorthand on a screen
         * whose whole job is telling someone who has never used the app what just
         * happened. A state nobody can read is not feedback.
         */
        val statusLabel: String
            get() = when {
                recording -> "Recording"
                stopped -> "Recording stopped"
                else -> "Ready"
            }

        val photoLabel: String get() = "Photos: $photoCount"

        val videoLabel: String get() = "Videos: $videoCount"

        val teleprompterLabel: String get() = "Teleprompter line $lineNumber of ${script.size}"

        /**
         * What the recording state line reads while gesture control is active,
         * kept separate from whether *recognition* is running. Confusing "stop
         * gesture control" with "stop recording" is a mistake that costs a take,
         * so this line never mentions gestures and never says a bare "Stop".
         */
        fun recordingLabel(nowMs: Long): String = when {
            recording -> "Video recording: ${clock(elapsedMillis(nowMs))}"
            stopped -> "Video saved: ${clock(lastTakeMillis)}"
            else -> "Not recording"
        }

        /** How long the current take has been recording at [nowMs]. */
        fun elapsedMillis(nowMs: Long): Long =
            if (recording) (nowMs - recordingSinceMs).coerceAtLeast(0L) else lastTakeMillis

        /** True for [SHUTTER_MILLIS] after a capture, so the screen can flash. */
        fun shutterActive(nowMs: Long): Boolean =
            lastPhotoAtMs > 0L && nowMs - lastPhotoAtMs in 0 until SHUTTER_MILLIS

        /**
         * True for [ADVANCE_MILLIS] after the script moved.
         *
         * One line replacing another is not obviously *movement* from across a
         * room — it reads as the text changing, which is also what a bug looks
         * like. A brief confirmation next to the script says the app did it on
         * purpose.
         */
        fun advanceActive(nowMs: Long): Boolean =
            lastAdvanceAtMs > 0L && nowMs - lastAdvanceAtMs in 0 until ADVANCE_MILLIS
    }

    private val _state = MutableStateFlow(Snapshot(script = script))
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    val snapshot: Snapshot get() = _state.value

    /**
     * Applies [action] and returns what happened, in the words the user reads —
     * "Photo 1 captured", "Recording started" — rather than the name of the
     * action that was requested.
     */
    @Synchronized
    fun perform(action: CreatorAction, nowMs: Long): CreatorResult {
        val before = _state.value
        val (next, result) = when (action) {
            CreatorAction.TOGGLE_RECORDING ->
                if (before.recording) stopRecording(before, nowMs) else startRecording(before, nowMs)

            CreatorAction.TAKE_PHOTO -> {
                val item = media.capturePhoto(nowMs)
                if (item == null) {
                    before to CreatorResult.Unavailable("No camera frame to photograph yet")
                } else {
                    val shots = listOf(item) + before.photos
                    before.copy(photos = shots, lastPhotoAtMs = nowMs) to
                        CreatorResult.Done("Photo ${shots.size} captured")
                }
            }

            CreatorAction.TELEPROMPTER_NEXT ->
                if (before.atScriptEnd) {
                    before to CreatorResult.Unavailable("Teleprompter is on the last line")
                } else {
                    val line = before.line + 1
                    before.copy(line = line, lastAdvanceAtMs = nowMs) to
                        CreatorResult.Done("Teleprompter advanced — line ${line + 1} of ${script.size}")
                }
        }
        _state.value = next.copy(
            lastResult = result.message,
            lastResultAtMs = nowMs,
            script = script,
        )
        return result
    }

    private fun startRecording(before: Snapshot, nowMs: Long): Pair<Snapshot, CreatorResult> =
        if (!media.startRecording(nowMs)) {
            before to CreatorResult.Unavailable("Camera cannot record right now")
        } else {
            before.copy(
                recording = true,
                recordingSinceMs = nowMs,
                lastTakeMillis = 0L,
                stopped = false,
            ) to CreatorResult.Done("Recording started")
        }

    private fun stopRecording(before: Snapshot, nowMs: Long): Pair<Snapshot, CreatorResult> {
        val length = before.elapsedMillis(nowMs)
        media.stopRecording(nowMs, length)
        return before.copy(
            recording = false,
            recordingSinceMs = 0L,
            lastTakeMillis = length,
            stopped = true,
        ) to CreatorResult.Done("Video saved — ${clock(length)}")
    }

    /** A photo finished writing. Replaces the claimed entry with the real one. */
    @Synchronized
    fun onPhotoSaved(item: MediaItem) {
        _state.value = _state.value.let { it.copy(photos = merge(it.photos, item)) }
    }

    /** A video finished finalizing — this is when its thumbnail can appear. */
    @Synchronized
    fun onVideoSaved(item: MediaItem) {
        _state.value = _state.value.let { it.copy(videos = merge(it.videos, item)) }
    }

    private fun merge(existing: List<MediaItem>, item: MediaItem): List<MediaItem> =
        (listOf(item) + existing.filter { it.file != item.file })
            .sortedByDescending { it.capturedAtMs }

    /**
     * Back to the top of the script.
     *
     * Deliberately *not* an action a gesture can fire: rewinding the script is
     * something you do between takes, at the phone, and a gesture that undoes
     * what the teleprompter gesture just did is the "Restart the current take"
     * mistake again. The Control screen offers it while recognition is stopped.
     */
    @Synchronized
    fun resetScript() {
        _state.value = _state.value.copy(line = 0, lastAdvanceAtMs = 0L)
    }

    /**
     * Narrows the surface to [sections] and **drops the state behind everything
     * they exclude**.
     *
     * Hiding a section without clearing it is how a take duration from a
     * recording gesture the user has since re-pointed at photos survives on
     * screen, looking exactly as live as the photo count beside it. If a section
     * is not being drawn, the state it draws is not being maintained either.
     */
    @Synchronized
    fun retain(sections: CreatorSections) {
        val before = _state.value
        // A take must not be left rolling into a configuration that can no longer
        // stop it: without a recording gesture the user has no way to end it.
        if (before.recording && !sections.recording) {
            media.stopRecording(System.currentTimeMillis(), before.lastTakeMillis)
        }
        _state.value = before.copy(
            sections = sections,
            recording = before.recording && sections.recording,
            recordingSinceMs = if (sections.recording) before.recordingSinceMs else 0L,
            lastTakeMillis = if (sections.recording) before.lastTakeMillis else 0L,
            stopped = before.stopped && sections.recording,
            line = if (sections.teleprompter) before.line else 0,
            // A result describing an action the surface no longer shows is the
            // most confusing kind of stale: it is the newest thing on screen.
            lastResult = before.lastResult.takeIf { sections == before.sections },
            lastResultAtMs = if (sections == before.sections) before.lastResultAtMs else 0L,
            lastAdvanceAtMs = if (sections.teleprompter) before.lastAdvanceAtMs else 0L,
        )
    }

    /**
     * Back to a clean slate for a fresh session of gesture control.
     *
     * Called every time the user taps *Start gesture control*, alongside the
     * pipeline's own reset. Nothing from the previous session may be on screen
     * when the next one begins: a photo count, a saved-video duration or a
     * teleprompter position left over from twenty minutes ago is
     * indistinguishable from one produced by the gesture just performed. The
     * files themselves are untouched and stay in Media.
     */
    @Synchronized
    fun reset() {
        _state.value = Snapshot(script = script, sections = _state.value.sections)
    }

    companion object {

        /** How long the shutter flash and a fresh thumbnail stay prominent. */
        const val SHUTTER_MILLIS = 900L

        /** How long the "Next line" confirmation stays next to the script. */
        const val ADVANCE_MILLIS = 1_200L

        /** m:ss, the format a creator reads on a camera. */
        fun clock(millis: Long): String {
            val total = (millis / 1000).coerceAtLeast(0)
            return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
        }

        /**
         * A short teleprompter script, so the teleprompter action has something
         * to move through.
         *
         * Short lines on purpose: this is read from across a room off a phone
         * screen, three lines at a time, and a sentence that wraps stops being
         * scannable exactly when the user needs it to be. Generic creator copy —
         * nothing here implies any particular gesture, since gestures are the
         * user's to invent.
         */
        val DEMO_SCRIPT = listOf(
            "Hey — welcome back.",
            "Today I built something.",
            "The phone is across the room.",
            "I never touch it once.",
            "It all runs on the phone.",
            "No cloud. No network.",
            "Setup takes two minutes.",
            "Then it just works.",
            "Thanks for watching.",
        )
    }
}
