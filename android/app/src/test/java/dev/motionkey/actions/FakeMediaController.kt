package dev.motionkey.actions

import dev.motionkey.media.MediaItem
import dev.motionkey.media.MediaKind
import java.io.File

/**
 * A [MediaController] that records what it was asked to do and hands back
 * plausible files, so the studio's decisions can be asserted on the JVM.
 *
 * The point of the seam: [CreatorStudio] decides *whether* to capture and owns
 * everything the screen draws, and this stands in for the camera that would
 * actually do it. That is what lets "a camera that will not record is reported
 * rather than pretended" be a unit test rather than something you find out on a
 * tripod.
 */
class FakeMediaController(
    /** Set false to simulate a camera that has not produced a frame yet. */
    var canCapture: Boolean = true,
    /** Set false to simulate a camera that would not bind a video use case. */
    var canRecord: Boolean = true,
) : MediaController {

    val photos = mutableListOf<MediaItem>()
    val started = mutableListOf<Long>()

    /** Every stop, with the wall clock and the duration it was handed. */
    val stopped = mutableListOf<Pair<Long, Long>>()

    override fun capturePhoto(nowMs: Long): MediaItem? {
        if (!canCapture) return null
        val item = MediaItem(
            file = File("/tmp/motionkey-test/photo_$nowMs.jpg"),
            kind = MediaKind.PHOTO,
            capturedAtMs = nowMs,
        )
        photos += item
        return item
    }

    override fun startRecording(nowMs: Long): Boolean {
        if (!canRecord) return false
        started += nowMs
        return true
    }

    override fun stopRecording(nowMs: Long, durationMs: Long) {
        stopped += nowMs to durationMs
    }

    /** The duration handed over with the most recent recording. */
    val lastDuration: Long get() = stopped.lastOrNull()?.second ?: -1L
}
