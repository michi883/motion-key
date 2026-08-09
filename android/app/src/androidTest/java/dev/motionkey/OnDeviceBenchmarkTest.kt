package dev.motionkey

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.motionkey.actions.CreatorAction
import dev.motionkey.capture.HandLandmarkAnalyzer
import dev.motionkey.inference.GestureClassifier
import dev.motionkey.inference.LandmarkFormat
import dev.motionkey.inference.ModelMetadata
import java.io.File
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device smoke test + the before/after benchmark the judging criteria ask
 * for: fp32 vs int8, XNNPACK on vs off, on the actual Arm CPU.
 *
 * Both models ship in assets (trained on synthetic demos by
 * benchmarks/run_host_pipeline.sh) so this runs on a fresh install.
 * benchmarks/run_device_latency.sh pulls the logged numbers into
 * benchmarks/results/device/.
 */
@RunWith(AndroidJUnit4::class)
class OnDeviceBenchmarkTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun materializeAsset(name: String): File {
        val out = File(context.cacheDir, name)
        context.assets.open(name).use { input ->
            out.outputStream().use { input.copyTo(it) }
        }
        return out
    }

    /** A synthetic but hand-shaped sequence, so normalization does its real work. */
    private fun handSequence(frames: Int): FloatArray {
        val sequence = FloatArray(frames * LandmarkFormat.CHANNELS)
        for (f in 0 until frames) {
            val base = f * LandmarkFormat.CHANNELS
            sequence[base + LandmarkFormat.PRESENT_CHANNEL] = 1f
            val travel = 0.3f + 0.4f * f / frames
            for (l in 0 until LandmarkFormat.NUM_LANDMARKS) {
                val c = base + LandmarkFormat.channel(l, 0)
                val angle = 2.0 * Math.PI * l / LandmarkFormat.NUM_LANDMARKS
                val radius = 0.18f * (0.4f + 0.6f * l / LandmarkFormat.NUM_LANDMARKS)
                sequence[c] = travel + radius * cos(angle).toFloat()
                sequence[c + 1] = 0.5f + radius * sin(angle).toFloat()
                sequence[c + 2] = 0.2f * radius
            }
        }
        return sequence
    }

    @Test
    fun handLandmarkerLoadsOnDevice() {
        // Verifies the Gradle-fetched .task asset and MediaPipe init on this device.
        val analyzer = HandLandmarkAnalyzer(context) { _, _, _, _, _ -> }
        Log.i(BENCHMARK_TAG, "hand_landmarker delegate=${analyzer.delegateName}")
        assertTrue(analyzer.delegateName in listOf("CPU", "GPU"))
        analyzer.close()
    }

    @Test
    fun classifierRunsOnLandmarkSequences() {
        GestureClassifier(
            materializeAsset("model_int8.tflite"),
            materializeAsset("labels.json"),
        ).use { classifier ->
            assertEquals(LandmarkFormat.CHANNELS, classifier.channels)
            assertTrue(classifier.sequenceFrames > 0)
            assertEquals(classifier.labels.size, classifier.labels.toSet().size)

            val (label, confidence) = classifier.classify(
                handSequence(classifier.sequenceFrames)
            )
            assertTrue(label in classifier.labels.indices)
            assertTrue(confidence in 0f..1f)
            // int8 output quantization steps are ~1/256, so the softmax row sums
            // to 1 only to within a couple of those steps.
            assertEquals(1f, classifier.scores.sum(), 1e-2f)

            // An empty frame stream must be classifiable too (nobody in shot).
            val (emptyLabel, _) = classifier.classify(
                FloatArray(classifier.sequenceFrames * classifier.channels)
            )
            assertTrue(emptyLabel in classifier.labels.indices)
        }
    }

    @Test
    fun everyClassResolvesToAUserNameAndAnAction() {
        // Whatever the model was trained on — the bundled placeholder or the
        // user's own gestures — each output index must resolve to a name to show
        // and an action to fire, with no gesture vocabulary compiled into the app.
        GestureClassifier(
            materializeAsset("model_int8.tflite"),
            materializeAsset("labels.json"),
        ).use { classifier ->
            val classes = classifier.classes
            assertTrue("model must have a no-command class plus gestures", classes.size >= 2)
            classes.forEachIndexed { index, gestureClass ->
                assertEquals(index, gestureClass.index)
                assertTrue(gestureClass.displayName.isNotBlank())
                if (gestureClass.isNoCommand) {
                    assertEquals(ModelMetadata.NO_COMMAND_NAME, gestureClass.name)
                    assertEquals(null, gestureClass.action)
                } else {
                    assertNotNull("gesture ${gestureClass.name} has no action", gestureClass.action)
                    assertNotNull(
                        "action ${gestureClass.action} is unknown to this build",
                        CreatorAction.fromId(gestureClass.action),
                    )
                }
            }
            Log.i(
                BENCHMARK_TAG,
                "classes " + classes.joinToString { "${it.displayName}→${it.action ?: "—"}" },
            )
        }
    }

    @Test
    fun benchmarkFp32VsInt8AndXnnpack() {
        val labels = materializeAsset("labels.json")
        var slowest = 0.0
        for (model in listOf("model_fp32.tflite", "model_int8.tflite")) {
            for (xnnpack in listOf(true, false)) {
                GestureClassifier(materializeAsset(model), labels, useXnnpack = xnnpack).use { clf ->
                    val sequence = handSequence(clf.sequenceFrames)
                    repeat(WARMUP) { clf.classify(sequence) }
                    val latencies = DoubleArray(RUNS)
                    for (i in 0 until RUNS) {
                        val start = System.nanoTime()
                        clf.classify(sequence)
                        latencies[i] = (System.nanoTime() - start) / 1e6
                    }
                    latencies.sort()
                    val p50 = latencies[RUNS / 2]
                    val p95 = latencies[(RUNS * 95) / 100]
                    slowest = maxOf(slowest, p50)
                    // Parsed by benchmarks/run_device_latency.sh — keep the format stable.
                    Log.i(
                        BENCHMARK_TAG,
                        "device_latency_ms model=$model xnnpack=$xnnpack " +
                            "p50=%.3f p95=%.3f runs=$RUNS".format(p50, p95),
                    )
                }
            }
        }
        assertTrue(
            "classification must stay far under one stride (~333 ms)",
            slowest < 50.0,
        )
    }

    private companion object {
        const val RUNS = 200
        const val WARMUP = 20
        const val BENCHMARK_TAG = "MotionKeyBenchmark"
    }
}
