package dev.motionkey.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import dev.motionkey.inference.LandmarkFormat

/**
 * CameraX analyzer that turns each camera frame into one landmark frame using
 * MediaPipe Hand Landmarker, entirely on-device.
 *
 * Runs in [RunningMode.VIDEO] so MediaPipe tracks the hand between frames
 * instead of re-running palm detection on every one — the difference between
 * ~10 fps and a usable rate on a Pixel 4. One hand only (see the scope limits
 * in the README).
 *
 * The frame handed to [onFrame] is reused between calls: copy it if you need to
 * keep it. Coordinates are mirrored to match the front-camera preview, so
 * "swipe left" means the direction the user sees themselves move.
 */
class HandLandmarkAnalyzer(
    context: Context,
    private val mirrored: Boolean = true,
    /**
     * CPU by default: it is what MediaPipe's own samples ship, it keeps the
     * whole pipeline on the Arm CPU where the rest of the optimization story
     * lives, and a GPU delegate that initializes but then fails per frame would
     * look like "no hand detected" forever. Flip it on to benchmark.
     */
    preferGpu: Boolean = false,
    /** Reports a failure raised by [onFrame] itself, which must never be silent. */
    private val onConsumerError: (Throwable) -> Unit = {},
    private val onFrame: (
        frame: FloatArray,
        aspect: Float,
        timestampMs: Long,
        latencyMs: Double,
        luma: Float,
    ) -> Unit,
) : ImageAnalysis.Analyzer, AutoCloseable {

    /** Which delegate MediaPipe actually got — reported in the UI and benchmarks. */
    val delegateName: String

    /**
     * The most recent upright, mirrored frame — exactly the pixels MediaPipe was
     * handed, which are exactly what the user saw in the preview.
     *
     * This is what "Take a photo" captures. Binding a fourth CameraX use case
     * (`ImageCapture`) alongside preview, analysis and video is only guaranteed
     * at hardware LEVEL_3, which front cameras rarely are — see [CameraSession].
     * Keeping the frame we already build every frame costs one extra bitmap
     * reference and cannot fail to bind.
     *
     * Volatile because it is written on the analysis thread and read on the main
     * one. Each frame allocates a fresh bitmap already (rotation cannot be done
     * in place), so handing the reference out copies nothing and races on
     * nothing — a reader either sees the previous frame or the current one, and
     * both are whole.
     */
    @Volatile
    var latestFrame: Bitmap? = null
        private set

    private val landmarker: HandLandmarker
    private val frame = FloatArray(LandmarkFormat.CHANNELS)
    private val matrix = Matrix()
    private var lastTimestampMs = 0L
    private var closed = false

    init {
        val (created, name) = createLandmarker(context, preferGpu)
        landmarker = created
        delegateName = name
    }

    /**
     * Detection and delivery are wrapped separately on purpose.
     *
     * A MediaPipe failure on one frame is genuinely recoverable and worth
     * shrugging off. A failure in [onFrame] is not: that is the recognition
     * pipeline, and swallowing it here is what once hid a `SecurityException`
     * from the action dispatcher behind a "frame dropped" warning while the
     * trigger counter sat at zero. Consumer failures are reported through
     * [onConsumerError] so the UI can show them, and are only ever logged as an
     * error.
     */
    override fun analyze(image: ImageProxy) {
        val startNanos = System.nanoTime()
        var delivered = false
        try {
            image.use { proxy ->
                if (closed) return
                // Sampled from the raw buffer before rotation: rotation cannot
                // change a mean, and this way it costs no allocation.
                val luma = meanLuma(proxy)
                val upright = uprightBitmap(proxy) ?: return
                latestFrame = upright
                // MediaPipe requires strictly increasing timestamps in VIDEO mode.
                val timestampMs = SystemClock.uptimeMillis().coerceAtLeast(lastTimestampMs + 1)
                lastTimestampMs = timestampMs
                val result = landmarker.detectForVideo(
                    BitmapImageBuilder(upright).build(), timestampMs
                )
                val aspect = upright.width.toFloat() / upright.height
                fillFrame(result, aspect)
                val latencyMs = (System.nanoTime() - startNanos) / 1e6
                delivered = true
                onFrame(frame, aspect, timestampMs, latencyMs, luma)
            }
        } catch (e: RuntimeException) {
            if (delivered) {
                Log.e(TAG, "landmark consumer failed", e)
                onConsumerError(e)
            } else {
                // A single bad frame must not take the session down.
                Log.w(TAG, "frame dropped: ${e.message}")
            }
        }
    }

    /**
     * Mean brightness of the frame, 0..1, or -1 when it cannot be measured.
     *
     * A [SAMPLE_GRID]² grid read straight out of the RGBA buffer with absolute
     * gets: no allocation, no bitmap, no change to the buffer position that
     * `toBitmap()` reads next. That is enough to tell a lit room from a dark one,
     * which is the difference between "no hand detected" being the user's problem
     * or the room's — and telling them the wrong one wastes their evening.
     */
    private fun meanLuma(proxy: ImageProxy): Float = try {
        val plane = proxy.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        var total = 0f
        var samples = 0
        for (gy in 0 until SAMPLE_GRID) {
            val y = proxy.height * gy / SAMPLE_GRID
            for (gx in 0 until SAMPLE_GRID) {
                val x = proxy.width * gx / SAMPLE_GRID
                val i = y * rowStride + x * pixelStride
                if (i + 2 >= buffer.limit()) continue
                val r = buffer.get(i).toInt() and 0xff
                val g = buffer.get(i + 1).toInt() and 0xff
                val b = buffer.get(i + 2).toInt() and 0xff
                total += (0.299f * r + 0.587f * g + 0.114f * b) / 255f
                samples++
            }
        }
        if (samples == 0) -1f else total / samples
    } catch (e: RuntimeException) {
        Log.w(TAG, "luma unavailable: ${e.message}")
        -1f
    }

    /**
     * Rotates (and for the front camera mirrors) the frame so MediaPipe sees an
     * upright image. Rotation cannot be skipped: the landmarker is trained on
     * upright hands.
     */
    private fun uprightBitmap(proxy: ImageProxy): Bitmap? {
        val source = runCatching { proxy.toBitmap() }.getOrNull() ?: return null
        matrix.reset()
        matrix.postRotate(proxy.imageInfo.rotationDegrees.toFloat())
        if (mirrored) matrix.postScale(-1f, 1f, source.width / 2f, source.height / 2f)
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    /**
     * Writes one MediaPipe result into [frame] in the shared channel layout.
     * MediaPipe returns x and y relative to image width and height, so x is
     * multiplied by [aspect] to get the square space the trainer assumes —
     * without it, a 4:3 frame would stretch horizontal distances by a third.
     */
    private fun fillFrame(result: HandLandmarkerResult, aspect: Float) {
        val hands = result.landmarks()
        if (hands.isEmpty() || hands[0].size < LandmarkFormat.NUM_LANDMARKS) {
            frame.fill(0f)
            return
        }
        val hand = hands[0]
        frame[LandmarkFormat.PRESENT_CHANNEL] = 1f
        for (l in 0 until LandmarkFormat.NUM_LANDMARKS) {
            val landmark = hand[l]
            val c = LandmarkFormat.channel(l, 0)
            frame[c] = landmark.x() * aspect
            frame[c + 1] = landmark.y()
            frame[c + 2] = landmark.z()
        }
    }

    override fun close() {
        closed = true
        latestFrame = null
        landmarker.close()
    }

    private fun createLandmarker(
        context: Context,
        preferGpu: Boolean,
    ): Pair<HandLandmarker, String> {
        // When GPU is requested, fall back to CPU if the delegate cannot be created.
        val delegates = if (preferGpu) listOf(Delegate.GPU, Delegate.CPU) else listOf(Delegate.CPU)
        for (delegate in delegates) {
            try {
                val options = HandLandmarker.HandLandmarkerOptions.builder()
                    .setBaseOptions(
                        BaseOptions.builder()
                            .setModelAssetPath(MODEL_ASSET)
                            .setDelegate(delegate)
                            .build()
                    )
                    .setRunningMode(RunningMode.VIDEO)
                    .setNumHands(1)
                    .setMinHandDetectionConfidence(0.5f)
                    .setMinHandPresenceConfidence(0.5f)
                    .setMinTrackingConfidence(0.5f)
                    .build()
                return HandLandmarker.createFromOptions(context, options) to delegate.name
            } catch (e: RuntimeException) {
                Log.w(TAG, "Hand Landmarker on ${delegate.name} unavailable: ${e.message}")
            }
        }
        error(
            "Could not create the MediaPipe Hand Landmarker. Is $MODEL_ASSET in assets? " +
                "The Gradle build downloads it; see android/app/build.gradle.kts."
        )
    }

    companion object {
        const val MODEL_ASSET = "hand_landmarker.task"
        private const val TAG = "HandLandmarkAnalyzer"

        /** 8×8 = 64 samples per frame for the brightness estimate. */
        private const val SAMPLE_GRID = 8
    }
}
