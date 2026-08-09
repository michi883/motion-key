package dev.motionkey.capture

import android.content.Context
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor

/**
 * The front camera, bound once for as long as the screen is up.
 *
 * Binding used to live inside the preview composable, which was fine while there
 * was one screen. With a Teach mode and a Use mode, a composable-owned binding
 * means CameraX tears the camera down and brings it back up every time the user
 * switches — half a second of black, twice a demo. So the [PreviewView] and the
 * binding belong to the Activity, and the composables just place the view.
 *
 * ## Three use cases, and why not four
 *
 * `Preview` + `ImageAnalysis` + `VideoCapture` is a combination CameraX
 * guarantees on any camera at hardware level LIMITED or above. Adding
 * `ImageCapture` on top would make four concurrent use cases, which is only
 * guaranteed at LEVEL_3 — and the front camera, which is the only one MotionKey
 * uses, is rarely LEVEL_3. A binding that throws on the reviewer's phone is not a
 * feature.
 *
 * So photos are taken from the analysis stream instead
 * ([HandLandmarkAnalyzer.latestFrame]), which costs nothing extra, cannot fail to
 * bind, and works *during* a video recording — which a fourth use case would have
 * struggled with anyway. The frame is the rotated, mirrored bitmap MediaPipe is
 * already given every frame, so the photo is exactly what the user saw.
 *
 * `ImageAnalysis` is never dropped from the binding under any circumstances:
 * it is gesture recognition. If [VideoCapture] cannot bind, recording is reported
 * as unsupported and everything else carries on.
 */
class CameraSession(
    private val context: Context,
    private val analyzer: ImageAnalysis.Analyzer,
    private val executor: Executor,
) {

    val previewView: PreviewView = PreviewView(context).apply {
        // FIT_CENTER, not FILL_CENTER: the whole frame the model sees must be the
        // whole frame the user sees, or "keep your hand in the frame" is a lie at
        // any pane shape other than 4:3.
        scaleType = PreviewView.ScaleType.FIT_CENTER
    }

    private var provider: ProcessCameraProvider? = null

    /**
     * The bound video use case, or null when this camera would not take it.
     * `CameraMediaController` reads it; a null here is what makes the recording
     * action report itself as unavailable instead of failing silently.
     */
    @Volatile
    var videoCapture: VideoCapture<Recorder>? = null
        private set

    /** True once [bind] has attached a usable video use case. */
    val recordingSupported: Boolean get() = videoCapture != null

    /** Binds preview + analysis (+ video if it fits) to [owner]. Returns an error, or null. */
    suspend fun bind(owner: LifecycleOwner): String? = try {
        val cameraProvider = withContext(Dispatchers.IO) {
            ProcessCameraProvider.getInstance(context).get()
        }
        provider = cameraProvider
        val fourThree = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .build()
        val preview = Preview.Builder()
            .setResolutionSelector(fourThree)
            .build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(fourThree)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
            .also { it.setAnalyzer(executor, analyzer) }
        // HD, not the highest available: a tripod demo does not need 4K, and the
        // lower the recorder's demand on the camera the more likely the three-way
        // binding is to be satisfiable on a mid-range phone.
        val recorder = Recorder.Builder()
            .setQualitySelector(
                QualitySelector.fromOrderedList(listOf(Quality.HD, Quality.SD))
            )
            .build()
        val video = VideoCapture.withOutput(recorder)

        cameraProvider.unbindAll()
        videoCapture = null
        // Try with video; fall back to the two use cases recognition cannot live
        // without. Losing the ability to record a video is a missing feature;
        // losing ImageAnalysis is the app.
        val bound = bindOrNull(cameraProvider, owner, preview, analysis, video)
        if (bound) {
            videoCapture = video
        } else {
            Log.w(TAG, "video use case would not bind; recording disabled")
            cameraProvider.bindToLifecycle(
                owner, CameraSelector.DEFAULT_FRONT_CAMERA, preview, analysis
            )
        }
        null
    } catch (e: Exception) {
        e.message ?: "Could not open the front camera (${e::class.java.simpleName})"
    }

    /**
     * Attempts one binding, reporting whether the camera accepted it.
     *
     * Only an unsupported *combination* is caught here — that is the documented
     * `IllegalArgumentException` from `bindToLifecycle`. Anything else is a real
     * camera failure and belongs to the caller.
     */
    private fun bindOrNull(
        provider: ProcessCameraProvider,
        owner: LifecycleOwner,
        vararg useCases: UseCase,
    ): Boolean = try {
        provider.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, *useCases)
        true
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "use case combination rejected: ${e.message}")
        provider.unbindAll()
        false
    }

    fun unbind() {
        provider?.unbindAll()
        provider = null
        videoCapture = null
    }

    private companion object {
        const val TAG = "CameraSession"
    }
}
