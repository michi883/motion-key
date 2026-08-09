package dev.motionkey.capture

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Runs a [CaptureSession]: counts the user in, records, judges the clip, and goes
 * straight on to the next example — with no taps in between.
 *
 * This is the difference between "tap record, scroll to the camera, perform,
 * scroll back, read a frame count, tap record again" and a session the user can
 * actually stand in front of. It owns only the *timing* and the files; every
 * decision about what the state means lives in [CaptureSession], and every
 * decision about whether a clip is usable lives in [ClipCheck].
 *
 * An accepted example advances automatically after a beat. A rejected one stops
 * the loop and waits, because a rejection needs reading — and if the reason is
 * "you were out of frame", recording again immediately would just fail again.
 *
 * No Android imports: `CaptureDriverTest` drives whole sessions on the JVM with a
 * fake frame source.
 */
class CaptureDriver(
    private val recorder: ClipRecorder,
    private val library: DemoLibrary,
    private val scope: CoroutineScope,
    /** Called whenever the recordings on disk change, so readiness can be recomputed. */
    private val onDatasetChanged: () -> Unit = {},
    private val recordMillis: Long = CaptureSession.RECORD_MILLIS,
    private val countdownSeconds: Int = CaptureSession.COUNTDOWN_SECONDS,
    private val reviewHoldMillis: Long = CaptureSession.REVIEW_HOLD_MILLIS,
) {

    private val _session = MutableStateFlow<CaptureSession?>(null)

    /** The open session, or null when the Teach screen is not recording. */
    val session: StateFlow<CaptureSession?> = _session.asStateFlow()

    private var job: Job? = null

    val isActive: Boolean get() = _session.value != null

    /** Opens [initial] and starts the first countdown. */
    fun start(initial: CaptureSession) {
        _session.value = initial
        loop()
    }

    /** Records the same example again — after a rejection, or past the recommended count. */
    fun again() {
        update { it.another() }
        loop()
    }

    /** Holds the session. The camera stays up; nothing is recorded. */
    fun pause() {
        halt()
        update { it.pause() }
    }

    fun resume() {
        update { it.resume() }
        loop()
    }

    /**
     * Throws away the example just recorded and records it again — "that one was
     * wrong". The count goes back down, so the user is never credited for it.
     */
    fun deleteLastAndRetry() {
        halt()
        val current = _session.value ?: return
        if (library.deleteLast(current.className)) {
            onDatasetChanged()
            update { it.deleteLast() }
        }
        loop()
    }

    /**
     * Deletes the example just recorded and stops there, rather than immediately
     * counting into a replacement. "That one was wrong" and "that one was wrong
     * and I want another go right now" are different intentions, and a session
     * that starts a countdown the moment you delete something gives you no chance
     * to act on the first one.
     */
    fun deleteLast() {
        halt()
        val current = _session.value ?: return
        if (library.deleteLast(current.className)) {
            onDatasetChanged()
            update { it.deleteLast(CaptureSession.Step.Paused) }
        } else {
            update { it.pause() }
        }
    }

    /** Throws away every example for this class and counts back in from the first. */
    fun restart() {
        halt()
        val current = _session.value ?: return
        library.deleteAll(current.className)
        onDatasetChanged()
        update { it.restart() }
        loop()
    }

    /** Ends the session, keeping everything recorded so far. */
    fun finish() {
        halt()
        update { it.finish() }
    }

    /** Closes the session entirely and returns the Teach screen to its list. */
    fun close() {
        halt()
        _session.value = null
    }

    /** Reflects a clip count changed from outside (e.g. the manage-examples list). */
    fun syncRecorded(count: Int) = update { it.withRecorded(count) }

    private fun loop() {
        job?.cancel()
        job = scope.launch {
            while (isActive) {
                val opening = _session.value ?: return@launch

                for (second in countdownSeconds downTo 1) {
                    update { it.countdown(second) }
                    delay(1000)
                }
                update { it.countdown(0).startRecording() }

                recorder.start()
                var elapsed = 0L
                while (elapsed < recordMillis) {
                    delay(PROGRESS_TICK_MS)
                    elapsed += PROGRESS_TICK_MS
                    update { it.recordingProgress(elapsed.toFloat() / recordMillis) }
                }

                val clip = library.newClip(opening.className)
                recorder.stop(clip)
                val verdict = ClipCheck.judge(recorder.stats(), opening.everyday)
                if (verdict.accepted) {
                    onDatasetChanged()
                } else {
                    // A rejected clip must not reach training, and must not be
                    // counted: it is deleted before the user is told about it.
                    library.delete(clip)
                }
                update { it.review(verdict) }
                if (!verdict.accepted) return@launch

                delay(reviewHoldMillis)
                update { it.next() }
                if (_session.value?.step is CaptureSession.Step.Finished) return@launch
            }
        }
    }

    /** Stops the loop and makes sure no half-recorded clip is left behind. */
    private fun halt() {
        job?.cancel()
        job = null
        if (recorder.isRecording) recorder.discard()
    }

    private inline fun update(transform: (CaptureSession) -> CaptureSession) {
        _session.value = _session.value?.let(transform)
    }

    private companion object {
        /** Progress-bar granularity while recording. */
        const val PROGRESS_TICK_MS = 100L
    }
}
