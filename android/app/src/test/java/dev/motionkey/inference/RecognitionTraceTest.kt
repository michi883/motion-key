package dev.motionkey.inference

import dev.motionkey.actions.ActionOutcome
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The per-window record, and the pipeline's obligation to produce one.
 *
 * The property that matters most here is coverage: **every inference window
 * leaves a trace, including the ones nothing happens on**. A log that only
 * records triggers cannot answer the question it exists for — a gesture that did
 * not fire is exactly the case with no trigger to log, and it is the case that
 * needs explaining.
 */
class RecognitionTraceTest {

    private val defaultLocale = Locale.getDefault()

    @After
    fun restoreLocale() = Locale.setDefault(defaultLocale)

    private val labels = """
        {
          "format": "landmarks_v2",
          "classes": [
            {"index": 0, "name": "_background", "display_name": "Everyday movements",
             "action": null},
            {"index": 1, "name": "wobble_left", "display_name": "Wobble left",
             "action": "TAKE_PHOTO"},
            {"index": 2, "name": "kettle_lift", "display_name": "Kettle lift",
             "action": "TELEPROMPTER_NEXT"}
          ],
          "fps": 15, "sequence_frames": 24, "stride_frames": 5,
          "num_landmarks": 21, "channels": 64,
          "mean": ${List(64) { 0 }}, "std": ${List(64) { 1 }}
        }
    """.trimIndent()

    private val metadata get() = ModelMetadata.parse(labels)

    private class Collector : TraceSink {
        val traces = mutableListOf<RecognitionTrace>()
        override fun onWindow(trace: RecognitionTrace) {
            traces += trace
        }
    }

    /** Returns a fixed distribution, so the trace's top-N is predictable. */
    private class Scored(var scores: FloatArray) : SequenceClassifier {
        override fun classify(rawSequence: FloatArray): Prediction {
            var best = 0
            for (i in scores.indices) if (scores[i] > scores[best]) best = i
            return Prediction(best, scores[best], scores)
        }
    }

    private fun handFrame(): FloatArray = FloatArray(LandmarkFormat.CHANNELS).also {
        it[LandmarkFormat.PRESENT_CHANNEL] = 1f
        // A plausible hand: every landmark inside the frame, so isFullyVisible holds.
        for (l in 0 until LandmarkFormat.NUM_LANDMARKS) {
            val c = LandmarkFormat.channel(l, 0)
            it[c] = 0.30f + 0.004f * l
            it[c + 1] = 0.40f + 0.004f * l
            it[c + 2] = 0f
        }
    }

    private fun drive(
        pipeline: GesturePipeline,
        frame: FloatArray,
        frames: Int,
        fromMs: Long = 1_000L,
    ): Long {
        var t = fromMs
        repeat(frames) {
            pipeline.onFrame(frame, ASPECT, t, t)
            t += FRAME_MS
        }
        return t
    }

    // --- coverage ---------------------------------------------------------- //

    @Test
    fun `every inference window leaves a trace, armed or not`() {
        val collector = Collector()
        val pipeline = GesturePipeline(
            metadata = metadata,
            classifier = Scored(floatArrayOf(0.9f, 0.05f, 0.05f)),
            actions = { ActionOutcome.Performed("x", "did it") },
            trace = collector,
        )
        // 24 frames fill the window, then one window per 5 frames of stride.
        drive(pipeline, FloatArray(LandmarkFormat.CHANNELS), frames = 24 + 5 * 6)
        assertEquals(
            "one trace per inference window",
            7,
            collector.traces.size,
        )
        assertTrue(
            "the arming windows must be traced too",
            collector.traces.any { it.decision == RecognitionTrace.Decisions.ARMING },
        )
        assertEquals(
            "window numbers must be consecutive from zero",
            (0L until collector.traces.size).toList(),
            collector.traces.map { it.window },
        )
    }

    @Test
    fun `a window that fires nothing still records why`() {
        val collector = Collector()
        val pipeline = GesturePipeline(
            metadata = metadata,
            // Below the gate's 0.85 but the right class: the exact case that is
            // invisible without a trace.
            classifier = Scored(floatArrayOf(0.15f, 0.80f, 0.05f)),
            actions = { ActionOutcome.Performed("x", "did it") },
            trace = collector,
        )
        drive(pipeline, FloatArray(LandmarkFormat.CHANNELS), frames = 24 + 10)
        collector.traces.clear()
        drive(pipeline, handFrame(), frames = 30, fromMs = 100_000L)

        val gated = collector.traces.filter { it.decision != RecognitionTrace.Decisions.ARMING }
        assertTrue("expected gated windows", gated.isNotEmpty())
        val low = gated.first()
        assertEquals(RecognitionTrace.Decisions.LOW_CONFIDENCE, low.decision)
        assertEquals(RecognitionTrace.Reasons.BELOW_THRESHOLD, low.reason)
        assertEquals("wobble_left", low.winner?.name)
        assertEquals(0.80f, low.winner!!.confidence, 1e-4f)
    }

    @Test
    fun `a trace carries the runners-up, not just the winner`() {
        val collector = Collector()
        val pipeline = GesturePipeline(
            metadata = metadata,
            classifier = Scored(floatArrayOf(0.10f, 0.48f, 0.42f)),
            actions = { ActionOutcome.Performed("x", "did it") },
            trace = collector,
        )
        drive(pipeline, FloatArray(LandmarkFormat.CHANNELS), frames = 24 + 10)
        collector.traces.clear()
        // The jump to 100 s stalls the sequence buffer, which resets the grid —
        // so the window has to refill from scratch before a window is classified.
        drive(pipeline, handFrame(), frames = 30, fromMs = 100_000L)

        val t = collector.traces.first { it.decision != RecognitionTrace.Decisions.ARMING }
        assertEquals(
            listOf("wobble_left", "kettle_lift", "_background"),
            t.top.map { it.name },
        )
        // A near tie between two gestures is a data problem; a confident win that
        // misses the gate is a threshold problem. Only the margin tells them apart.
        assertEquals(0.06f, t.margin, 1e-4f)
    }

    @Test
    fun `a trace records how much of the window had a hand in it`() {
        val collector = Collector()
        val pipeline = GesturePipeline(
            metadata = metadata,
            classifier = Scored(floatArrayOf(0.9f, 0.05f, 0.05f)),
            actions = { ActionOutcome.Performed("x", "did it") },
            trace = collector,
        )
        drive(pipeline, FloatArray(LandmarkFormat.CHANNELS), frames = 24 + 10)
        val empty = collector.traces.last()
        assertEquals(0, empty.handFrames)
        assertEquals(24, empty.windowFrames)
        assertEquals(0f, empty.handRatio, 1e-6f)

        collector.traces.clear()
        drive(pipeline, handFrame(), frames = 40, fromMs = 100_000L)
        val full = collector.traces.last()
        assertEquals(24, full.handFrames)
        assertEquals(1f, full.handRatio, 1e-6f)
    }

    @Test
    fun `a fired window records the action and what dispatch did`() {
        val collector = Collector()
        val pipeline = GesturePipeline(
            metadata = metadata,
            classifier = Scored(floatArrayOf(0.02f, 0.95f, 0.03f)),
            actions = { ActionOutcome.Performed(it.actionId ?: "?", "Photo 1 captured") },
            // TAKE_PHOTO counts down, so bind the class that does not.
            bindings = {
                GestureBindings(
                    mapOf("wobble_left" to GestureBinding("wobble_left", "Wobble left", "TELEPROMPTER_NEXT"))
                )
            },
            trace = collector,
        )
        drive(pipeline, FloatArray(LandmarkFormat.CHANNELS), frames = 24 + 10)
        collector.traces.clear()
        drive(pipeline, handFrame(), frames = 30, fromMs = 100_000L)

        val fired = collector.traces.firstOrNull { it.decision == RecognitionTrace.Decisions.FIRE }
        assertNotNull("expected a FIRE window", fired)
        assertEquals("TELEPROMPTER_NEXT", fired!!.actionId)
        assertEquals(RecognitionTrace.Outcomes.PERFORMED, fired.outcome)
        assertEquals("", fired.reason)
    }

    @Test
    fun `a dispatch failure is recorded on the window that caused it`() {
        val collector = Collector()
        val pipeline = GesturePipeline(
            metadata = metadata,
            classifier = Scored(floatArrayOf(0.02f, 0.95f, 0.03f)),
            actions = { ActionOutcome.Failed(it.actionId ?: "?", "no vibrator") },
            bindings = {
                GestureBindings(
                    mapOf("wobble_left" to GestureBinding("wobble_left", "Wobble left", "TELEPROMPTER_NEXT"))
                )
            },
            trace = collector,
        )
        drive(pipeline, FloatArray(LandmarkFormat.CHANNELS), frames = 24 + 10)
        collector.traces.clear()
        drive(pipeline, handFrame(), frames = 30, fromMs = 100_000L)

        val fired = collector.traces.first { it.decision == RecognitionTrace.Decisions.FIRE }
        assertEquals(RecognitionTrace.Outcomes.FAILED, fired.outcome)
    }

    // --- attribution ------------------------------------------------------- //

    private fun trace(
        expected: String?,
        winner: String,
        decision: String,
        confidence: Float = 0.9f,
    ) = RecognitionTrace(
        window = 0,
        timestampMs = 0,
        armed = true,
        top = listOf(RecognitionTrace.ScoredClass(1, winner, confidence)),
        decision = decision,
        reason = "",
        handFrames = 24,
        windowFrames = 24,
        emptyWindow = false,
        fullyVisible = true,
        latencyMs = 0.0,
        expected = expected,
    )

    @Test
    fun `the wrong class winning is attributed to the classifier`() {
        val t = trace("wobble_left", "kettle_lift", RecognitionTrace.Decisions.LOW_CONFIDENCE)
        assertEquals(false, t.correct)
        assertEquals(RecognitionTrace.Failures.CLASSIFIER, t.failure)
    }

    @Test
    fun `the right class held back is attributed to the gate`() {
        val t = trace("wobble_left", "wobble_left", RecognitionTrace.Decisions.LOW_CONFIDENCE)
        assertEquals(true, t.correct)
        assertEquals(RecognitionTrace.Failures.GATE, t.failure)
    }

    @Test
    fun `everyday movement that fires is a false trigger`() {
        val t = trace("_background", "wobble_left", RecognitionTrace.Decisions.FIRE)
        assertEquals(RecognitionTrace.Failures.FALSE_TRIGGER, t.failure)
    }

    @Test
    fun `everyday movement the gate catches is not a failure of the gate`() {
        val t = trace("_background", "_background", RecognitionTrace.Decisions.IDLE)
        assertNull(t.failure)
    }

    @Test
    fun `a correct fire is no failure at all`() {
        val t = trace("wobble_left", "wobble_left", RecognitionTrace.Decisions.FIRE)
        assertNull(t.failure)
    }

    @Test
    fun `a live session has no ground truth and so no attribution`() {
        val t = trace(null, "wobble_left", RecognitionTrace.Decisions.LOW_CONFIDENCE)
        assertNull(t.correct)
        assertNull(t.failure)
    }

    // --- wire format ------------------------------------------------------- //

    @Test
    fun `json survives a locale with a comma decimal separator`() {
        // The bug this pins would only ever appear on someone else's phone:
        // String.format on a German locale writes 0,9000, which is neither valid
        // JSON nor parseable by the trainer's diff.
        Locale.setDefault(Locale.GERMANY)
        val json = trace("a", "b", RecognitionTrace.Decisions.FIRE, confidence = 0.9f).toJson()
        assertTrue("found a comma decimal separator in $json", "\"p\":0.9000" in json)
        assertTrue("," in json) // separators are still commas, obviously
    }

    @Test
    fun `json carries every field the host diff keys on`() {
        val json = trace("wobble_left", "wobble_left", RecognitionTrace.Decisions.FIRE).toJson()
        for (key in KEYS) {
            assertTrue("missing \"$key\" in $json", "\"$key\":" in json)
        }
    }

    @Test
    fun `fixed formatting is exact at the boundaries`() {
        assertEquals("0.0000", RecognitionTrace.fixed(0f))
        assertEquals("1.0000", RecognitionTrace.fixed(1f))
        assertEquals("0.8500", RecognitionTrace.fixed(0.85f))
        assertEquals("0.0001", RecognitionTrace.fixed(0.0001f))
        assertEquals("-0.5000", RecognitionTrace.fixed(-0.5f))
        assertEquals("0.0000", RecognitionTrace.fixed(Float.NaN))
    }

    @Test
    fun `a class name with a quote in it cannot break the json`() {
        val t = trace("a\"b", "c\\d", RecognitionTrace.Decisions.FIRE)
        val json = t.toJson()
        assertTrue("\\\"" in json)
        assertTrue("\\\\" in json)
    }

    private companion object {
        const val ASPECT = 0.75f
        const val FRAME_MS = 66L
        val KEYS = listOf(
            "window", "t", "armed", "top", "decision", "reason", "hand_frames",
            "window_frames", "empty", "fully_visible", "latency_ms", "action",
            "outcome", "expected", "correct", "failure",
        )
    }
}
