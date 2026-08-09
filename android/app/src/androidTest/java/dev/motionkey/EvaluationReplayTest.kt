package dev.motionkey

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.motionkey.actions.ActionOutcome
import dev.motionkey.inference.GestureBinding
import dev.motionkey.inference.GestureClassifier
import dev.motionkey.inference.GesturePipeline
import dev.motionkey.inference.LandmarkFormat
import dev.motionkey.inference.RecognitionTrace
import dev.motionkey.inference.TraceSink
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Replays a labelled evaluation set through the real on-device pipeline and
 * writes one [RecognitionTrace] per inference window.
 *
 * ## What this is for
 *
 * `motionkey_trainer.evaluate` scores the same recordings on the host. This test
 * scores them on the phone, in the same schema, so the two can be diffed window
 * for window — which is the only way to answer "does the Pixel predict what the
 * trainer predicts?" The two paths differ in more places than they look:
 * the host runs TensorFlow's interpreter on x86/Arm64 with no delegate, the
 * phone runs LiteRT with XNNPACK and KleidiAI kernels, and only the phone runs
 * `SequenceBuffer`'s zero-order hold against real frame timing.
 *
 * ## Where the recordings come from
 *
 * `androidTest/assets/eval/<class>/<clip>.csv`, pushed by
 * `benchmarks/run_device_eval.sh`. **They must be recordings the model was not
 * trained on** — that is the whole point, and nothing here can check it, so the
 * script does the splitting.
 *
 * The directory is optional: with no evaluation set installed the test reports
 * that and passes, so a clean checkout still runs green. It is a measurement
 * harness, not an assertion about any particular model's quality — the two real
 * assertions are the ones that hold whatever the model does: a cold session must
 * not fire, and every window must produce a trace.
 */
@RunWith(AndroidJUnit4::class)
class EvaluationReplayTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val testContext = InstrumentationRegistry.getInstrumentation().context

    private data class Frame(val timestampMs: Long, val channels: FloatArray)

    private fun materializeAsset(name: String): File {
        val out = File(context.cacheDir, name.substringAfterLast('/'))
        context.assets.open(name).use { input -> out.outputStream().use { input.copyTo(it) } }
        return out
    }

    private fun classifier() = GestureClassifier(
        materializeAsset("model_int8.tflite"),
        materializeAsset("labels.json"),
    )

    /** `<class>` → clip asset paths, from the evaluation assets. Empty when none are installed. */
    private fun evalSet(): Map<String, List<String>> {
        val classes = testContext.assets.list(EVAL_ROOT).orEmpty()
        return classes.mapNotNull { cls ->
            val clips = testContext.assets.list("$EVAL_ROOT/$cls").orEmpty()
                .filter { it.endsWith(".csv") }
                .map { "$EVAL_ROOT/$cls/$it" }
            if (clips.isEmpty()) null else cls to clips.sorted()
        }.toMap()
    }

    private fun load(path: String): List<Frame> {
        val lines = testContext.assets.open(path).bufferedReader().readLines()
        assertEquals(LandmarkFormat.CSV_HEADER, lines.first().trim())
        return lines.drop(1).filter { it.isNotBlank() }.map { line ->
            val v = line.split(",").map { it.trim().toFloat() }
            Frame((v[0] * 1000).toLong(), FloatArray(LandmarkFormat.CHANNELS) { v[it + 1] })
        }
    }

    /**
     * Replays one clip. [preArmed] mirrors the host harness: a continuous session
     * has already cleared the neutral sequence by the time the user performs, so
     * feeding empty frames first is what makes the classifier's numbers
     * comparable rather than a measurement of the arming delay.
     */
    private fun replayClip(
        clf: GestureClassifier,
        frames: List<Frame>,
        expected: String,
        recording: String,
        preArmed: Boolean,
        out: MutableList<String>,
    ): Int {
        var fired = 0
        val pipeline = GesturePipeline(
            metadata = clf.metadata,
            classifier = { raw -> clf.classify(raw) },
            actions = { binding: GestureBinding ->
                fired++
                ActionOutcome.Performed(binding.actionId ?: "", "replayed")
            },
            trace = TraceSink { t ->
                // Tagged with the recording so the host diff can key on it; the
                // trace itself has no idea what file it came from.
                out.add(t.toJson().dropLast(1) + ",\"recording\":\"$recording\"}")
            },
            expectedClass = expected,
        )
        pipeline.arm()

        var clock = frames.first().timestampMs
        if (preArmed) {
            // Empty frames at the grid rate until arming completes: exactly what
            // a user standing still with their hands down supplies.
            val empty = FloatArray(LandmarkFormat.CHANNELS)
            val step = 1000L / clf.fps
            var guard = 0
            while (!pipeline.isArmed && guard++ < ARM_GUARD_FRAMES) {
                pipeline.onFrame(empty, ASPECT, clock, clock, 0.0)
                clock += step
            }
            assertTrue("pipeline never armed on empty frames", pipeline.isArmed)
            // The traces from arming are not part of the measurement.
            out.clear()
        }

        val offset = clock - frames.first().timestampMs
        for (f in frames) {
            val t = f.timestampMs + offset
            pipeline.onFrame(f.channels, ASPECT, t, t, 0.0)
        }
        return fired
    }

    @Test
    fun replays_the_evaluation_set_and_writes_one_trace_per_window() {
        val set = evalSet()
        val clf = classifier()
        val lines = mutableListOf<String>()
        var clips = 0
        var fired = 0
        try {
            if (set.isEmpty()) {
                Log.i(
                    TAG,
                    "no evaluation set installed at androidTest/assets/$EVAL_ROOT — " +
                        "run benchmarks/run_device_eval.sh to record and install one",
                )
                return
            }
            for ((cls, paths) in set.toSortedMap()) {
                for (path in paths) {
                    val recording = "$cls/${path.substringAfterLast('/')}"
                    val clipLines = mutableListOf<String>()
                    fired += replayClip(
                        clf, load(path), cls, recording, preArmed = true, out = clipLines,
                    )
                    lines += clipLines
                    clips++
                }
            }
            assertTrue("replayed $clips clips but produced no windows", lines.isNotEmpty())
        } finally {
            clf.close()
        }

        // Written where `adb pull` can reach it, and echoed to logcat so a run
        // over a cable that cannot pull still leaves the evidence behind.
        val out = File(context.getExternalFilesDir(null), OUT_FILE)
        out.writeText(lines.joinToString("\n") + "\n")
        lines.forEach { Log.i(TAG, it) }
        Log.i(TAG, "wrote ${lines.size} windows from $clips clips ($fired fired) to $out")
    }

    /**
     * The entry-safety property, measured over the whole evaluation set rather
     * than one fixture: replayed cold — the way the screen opens with a gesture
     * already in progress — **nothing may fire**.
     */
    @Test
    fun a_cold_session_fires_nothing_on_any_evaluation_recording() {
        val set = evalSet()
        val clf = classifier()
        try {
            if (set.isEmpty()) return
            for ((cls, paths) in set) {
                for (path in paths) {
                    val sink = mutableListOf<String>()
                    val fired = replayClip(
                        clf, load(path), cls, "$cls/x", preArmed = false, out = sink,
                    )
                    assertEquals(
                        "cold replay of $path fired an action before arming completed",
                        0,
                        fired,
                    )
                }
            }
        } finally {
            clf.close()
        }
    }

    private companion object {
        const val TAG = "MotionKeyEval"
        const val EVAL_ROOT = "eval"
        const val OUT_FILE = "eval_windows.jsonl"

        /** 4:3 portrait analysis frame, as `CameraSession` binds. */
        const val ASPECT = 0.75f

        /** Arming needs 2 windows; this is a generous ceiling, not a target. */
        const val ARM_GUARD_FRAMES = 400
    }
}
