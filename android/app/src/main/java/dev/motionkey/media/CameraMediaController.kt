package dev.motionkey.media

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import dev.motionkey.actions.MediaController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/**
 * The Android half of [MediaController]: turns "take a photo" and "start
 * recording" into files on disk.
 *
 * ## Photos
 *
 * Written from the analysis stream's latest frame rather than a CameraX
 * `ImageCapture` use case — see [dev.motionkey.capture.CameraSession] for why a
 * fourth use case is not safe to bind on a front camera. The frame is already
 * rotated and mirrored for MediaPipe, so the JPEG is exactly what the user saw.
 *
 * The [MediaItem] is returned **synchronously**, before the bytes are written:
 * the file is named and claimed at that moment, so the count on screen and the
 * file on disk can never disagree, and the encode happens off the analysis thread
 * where it cannot cost a frame of recognition.
 *
 * ## Video
 *
 * A real `VideoCapture` recording to a real mp4. **No audio is captured**, which
 * is a decision rather than an omission: recording audio needs `RECORD_AUDIO`,
 * and an app whose entire argument is that nothing about you leaves the phone
 * should not acquire a microphone permission it does not need for its feature.
 * The interface says so ([VIDEO_ONLY_NOTE]).
 *
 * The duration is handed over at stop and written into the sidecar beside the
 * video once the container finalizes, so the length on the tile is the length the
 * user watched.
 */
class CameraMediaController(
    private val context: Context,
    private val library: MediaLibrary,
    /** The newest camera frame, or null before the first one arrives. */
    private val frames: () -> Bitmap?,
    /** The bound video use case, or null when this camera would not take one. */
    private val videoCapture: () -> VideoCapture<Recorder>?,
    private val scope: CoroutineScope,
    private val onPhotoSaved: (MediaItem) -> Unit,
    private val onVideoSaved: (MediaItem) -> Unit,
) : MediaController {

    private var recording: Recording? = null

    /** The file the active recording is writing into. */
    private var recordingFile: File? = null

    /** Duration handed over at stop, applied when the file finalizes. */
    private var pendingDurationMs = 0L

    override fun capturePhoto(nowMs: Long): MediaItem? {
        val frame = frames() ?: return null
        val file = library.newPhotoFile(nowMs)
        val item = MediaItem(file = file, kind = MediaKind.PHOTO, capturedAtMs = stampOf(file, nowMs))
        // The bitmap is replaced on the analysis thread every frame, so encode
        // from a copy: compressing the live reference races with the next frame.
        val snapshot = runCatching { frame.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
            ?: return null
        scope.launch(Dispatchers.IO) {
            val written = runCatching {
                file.parentFile?.mkdirs()
                file.outputStream().use { snapshot.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            }.isSuccess
            snapshot.recycle()
            if (written && file.length() > 0) {
                onPhotoSaved(item)
            } else {
                Log.e(TAG, "photo could not be written to $file")
                file.delete()
            }
        }
        return item
    }

    override fun startRecording(nowMs: Long): Boolean {
        if (recording != null) return true
        val capture = videoCapture() ?: return false
        val file = library.newVideoFile(nowMs)
        file.parentFile?.mkdirs()
        return try {
            recordingFile = file
            recording = capture.output
                .prepareRecording(context, FileOutputOptions.Builder(file).build())
                // No withAudioEnabled(): see the note on this class.
                .start(ContextCompat.getMainExecutor(context)) { event ->
                    if (event is VideoRecordEvent.Finalize) onFinalize(event, file)
                }
            true
        } catch (e: Exception) {
            Log.e(TAG, "could not start recording", e)
            recording = null
            recordingFile = null
            file.delete()
            false
        }
    }

    override fun stopRecording(nowMs: Long, durationMs: Long) {
        // Kept for the finalize callback: the sidecar can only be written once the
        // container is closed, but the duration the user watched is known now.
        pendingDurationMs = durationMs
        val active = recording ?: return
        recording = null
        runCatching { active.stop() }
            .onFailure { Log.e(TAG, "could not stop recording", it) }
    }

    private fun onFinalize(event: VideoRecordEvent.Finalize, file: File) {
        recordingFile = null
        if (event.hasError() && file.length() == 0L) {
            Log.e(TAG, "recording failed (${event.error}); no file kept")
            file.delete()
            return
        }
        val duration = pendingDurationMs
        // Sidecar first: the duration must be on disk before anything is told the
        // video exists, or a reader that reacts to the callback sees a file whose
        // length is still unknown.
        library.writeSidecar(file, duration)
        pendingDurationMs = 0L
        onVideoSaved(
            MediaItem(
                file = file,
                kind = MediaKind.VIDEO,
                capturedAtMs = stampOf(file, System.currentTimeMillis()),
                durationMs = duration,
            )
        )
    }

    /** The capture time the library will parse back out of the name. */
    private fun stampOf(file: File, fallback: Long): Long =
        file.nameWithoutExtension.substringAfter('_').toLongOrNull() ?: fallback

    /** True while a take is rolling, for a caller that needs to stop it on exit. */
    val isRecording: Boolean get() = recording != null

    /** Ends any active recording without a result — used when the screen goes away. */
    fun abandon() {
        recording?.let { runCatching { it.stop() } }
        recording = null
    }

    companion object {
        private const val TAG = "CameraMediaController"

        /**
         * Said next to the recording controls. An app that argues nothing leaves
         * the phone should be explicit about what it does and does not switch on.
         */
        const val VIDEO_ONLY_NOTE = "Video only — MotionKey never records audio."
    }
}
