package dev.motionkey.inference

import dev.motionkey.actions.ActionOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The recognition → action chain, replayed end to end against real recorded
 * landmark data.
 *
 * This is the test that would have caught the zero-trigger bug: it asserts that
 * a recognized gesture reaches the action sink, that the trigger counter follows
 * it, and — the part that actually broke — that a failure in the action does not
 * take the recognition down with it.
 *
 * Everything except the CNN itself is production code here: `SequenceBuffer`,
 * `LandmarkNormalizer`, `GestureGate`, the metadata class table and the
 * dispatch bookkeeping. The classifier is injected so a JVM test needs no
 * LiteRT; the real model is exercised by `RecognitionPipelineInstrumentedTest`
 * on the device.
 */
class GesturePipelineTest {

    // Arbitrary names, as everywhere in this project: the class table comes from
    // the user's own slots, so a test that assumed particular names would be
    // testing a vocabulary that does not exist.
    private val labels = """
        {
          "format": "landmarks_v2",
          "classes": [
            {"index": 0, "name": "_background", "display_name": "No command", "action": null},
            {"index": 1, "name": "quokka_flick", "display_name": "Quokka flick",
             "action": "TOGGLE_RECORDING"},
            {"index": 2, "name": "banana_twist", "display_name": "Banana twist",
             "action": "TELEPROMPTER_NEXT"}
          ],
          "fps": 15, "sequence_frames": 24, "stride_frames": 5,
          "num_landmarks": 21, "channels": 64,
          "mean": ${zeros()}, "std": ${ones()}
        }
    """.trimIndent()

    private val metadata get() = ModelMetadata.parse(labels)

    /**
     * Records every action the pipeline asked for.
     *
     * Takes a [GestureBinding], not a [GestureClass]: what fires is the user's
     * current mapping, resolved per trigger, not what the model was trained
     * alongside.
     */
    private class RecordingSink(
        private val outcome: (GestureBinding) -> ActionOutcome = {
            ActionOutcome.Performed(it.actionId ?: "?", "did the thing")
        },
    ) : ActionSink {
        val performed = mutableListOf<String>()
        val actions = mutableListOf<String?>()
        override fun perform(binding: GestureBinding): ActionOutcome {
            performed += binding.displayName
            actions += binding.actionId
            return outcome(binding)
        }
    }

    /** Returns whatever [script] says for the current window, defaulting to no-command. */
    private class ScriptedClassifier(var index: Int = 0, var confidence: Float = 0.99f) :
        SequenceClassifier {
        var calls = 0
        override fun classify(rawSequence: FloatArray): Prediction {
            calls++
            return Prediction(index, confidence)
        }
    }

    private fun pipeline(
        classifier: SequenceClassifier,
        sink: ActionSink,
        gate: GestureGate = GestureGate(backgroundIndex = 0),
    ) = GesturePipeline(metadata, classifier, sink, gate)

    /**
     * Clears the neutral arming sequence by showing the camera an empty frame
     * until [GesturePipeline.isArmed].
     *
     * Every test that expects an action has to do this first, and that is the
     * point: a pipeline is born disarmed, so "the gesture fired" is never
     * reachable without first proving the user was not mid-gesture.
     */
    private fun arm(pipeline: GesturePipeline, fromMs: Long = 1_000L): Long {
        var t = fromMs
        var guard = 0
        while (!pipeline.isArmed && guard++ < ARM_FRAME_LIMIT) {
            pipeline.onFrame(LandmarkReplay.emptyFrame(), ASPECT, t, t)
            t += FRAME_MS
        }
        assertTrue("arming never completed after $guard empty frames", pipeline.isArmed)
        return t
    }

    /**
     * Replays a recording, then holds the last frame for [tailMs] so the sliding
     * window keeps producing overlapping inference windows — the situation that
     * turns one gesture into several triggers if the gate is wrong.
     *
     * Arms first unless the caller has already done so, because otherwise every
     * test here would be asserting the arming behaviour rather than the thing it
     * is about.
     */
    private fun replay(
        pipeline: GesturePipeline,
        resource: String,
        tailMs: Long = 0,
        startAtMs: Long = 10_000L,
    ): RecognitionState {
        if (!pipeline.isArmed) arm(pipeline)
        val frames = LandmarkReplay.load(resource)
        var state = pipeline.state
        for (frame in frames) {
            val t = startAtMs + frame.timestampMs
            state = pipeline.onFrame(frame.channels, ASPECT, t, t)
        }
        val last = frames.last()
        var extra = 0L
        while (extra < tailMs) {
            extra += FRAME_MS
            val t = startAtMs + last.timestampMs + extra
            state = pipeline.onFrame(last.channels, ASPECT, t, t)
        }
        return state
    }

    /**
     * Replays without arming first — the pipeline exactly as it exists the
     * moment gesture control opens.
     *
     * Only the entry-safety tests use this. Everywhere else, arming is scaffolding
     * that would obscure what the test is about.
     */
    private fun replayWithoutArming(
        pipeline: GesturePipeline,
        resource: String,
        tailMs: Long = 0,
        startAtMs: Long = 10_000L,
    ): RecognitionState {
        assertFalse("this helper is for a pipeline that has not armed", pipeline.isArmed)
        val frames = LandmarkReplay.load(resource)
        var state = pipeline.state
        for (frame in frames) {
            val t = startAtMs + frame.timestampMs
            state = pipeline.onFrame(frame.channels, ASPECT, t, t)
        }
        val last = frames.last()
        var extra = 0L
        while (extra < tailMs) {
            extra += FRAME_MS
            val t = startAtMs + last.timestampMs + extra
            state = pipeline.onFrame(last.channels, ASPECT, t, t)
        }
        return state
    }

    /** Feeds hand-absent frames, as when the user lowers their arm. */
    private fun idle(pipeline: GesturePipeline, fromMs: Long, durationMs: Long): Long {
        var t = fromMs
        val end = fromMs + durationMs
        while (t < end) {
            pipeline.onFrame(LandmarkReplay.emptyFrame(), ASPECT, t, t)
            t += FRAME_MS
        }
        return t
    }

    // ----------------------------------------------------------------- //
    // The entry guarantee: opening gesture control can never fire an action
    // ----------------------------------------------------------------- //

    /**
     * The headline assertion of the whole redesign.
     *
     * Recognition used to start the instant the screen appeared. The camera is
     * bound for the life of the Activity, so frames were already flowing; the
     * window filled from whatever the lens was pointed at, and about 1.6 seconds
     * later a confident classifier fired. Anyone who opened the screen while
     * holding a gesture — which is exactly what you do when you are checking
     * whether your gesture works — got an action they never asked for, and with
     * "Start or stop video recording" bound that is a take started by navigating.
     */
    @Test
    fun `entering gesture control while a gesture is held fires nothing`() {
        // Maximum confidence on a real gesture recording, from the very first
        // frame the pipeline ever sees. This is the worst case, and it is the
        // ordinary one.
        val classifier = ScriptedClassifier(index = 1, confidence = 1.0f)
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        // No arm() call: this is the pipeline as it exists the moment the screen
        // opens. Ten seconds of a held gesture — dozens of inference windows.
        val state = replayWithoutArming(pipeline, ALPHA, tailMs = 10_000)

        assertEquals("an action fired on entry", emptyList<String>(), sink.performed)
        assertEquals(0, state.triggers)
        assertEquals(0, state.recognitions)
        assertFalse(pipeline.isArmed)
        assertEquals(RecognitionPhase.ARMING, state.phase)
        assertTrue("got ${state.status}", state.status is RecognitionStatus.Arming)
    }

    @Test
    fun `a hand held close to the camera on entry fires nothing`() {
        // A hand filling the frame is what the camera sees when someone has just
        // put the phone down or tapped the screen, and a partly-visible hand is
        // where a classifier is least reliable. Neither may dispatch.
        val classifier = ScriptedClassifier(index = 2, confidence = 0.99f)
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        var t = 5_000L
        val close = LandmarkReplay.load(BETA).first().channels
        repeat(300) {
            t += FRAME_MS
            pipeline.onFrame(close, ASPECT, t, t)
        }

        assertEquals(emptyList<String>(), sink.performed)
        assertFalse(pipeline.isArmed)
    }

    @Test
    fun `the screen asks for the hand to come down rather than waiting silently`() {
        // "Getting ready" at someone holding a gesture leaves them holding it.
        val pipeline = pipeline(ScriptedClassifier(index = 1), RecordingSink())
        replayWithoutArming(pipeline, ALPHA, tailMs = 2_000)

        val held = pipeline.state.status
        assertTrue("got $held", held is RecognitionStatus.Arming)
        assertEquals("Lower your hand", held.title)

        // With nothing in frame the wording is about the app, not the user.
        val fresh = pipeline(ScriptedClassifier(index = 0), RecordingSink())
        fresh.onFrame(LandmarkReplay.emptyFrame(), ASPECT, 1_000L, 1_000L)
        assertEquals("Getting ready", fresh.state.status.title)
    }

    @Test
    fun `lowering the hand arms, and only then does a new gesture fire once`() {
        // The full sequence the user is walked through: hold → nothing → lower →
        // ready → perform → exactly one action.
        val classifier = ScriptedClassifier(index = 1, confidence = 0.99f)
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        replayWithoutArming(pipeline, ALPHA, tailMs = 4_000)
        assertEquals(emptyList<String>(), sink.performed)

        // Hand down. The classifier reports everyday movement, as a real model
        // trained with the no-command class does.
        classifier.index = 0
        val after = idle(pipeline, 40_000L, 4_000)
        assertTrue("neutral did not arm the pipeline", pipeline.isArmed)

        classifier.index = 1
        val state = replay(pipeline, ALPHA, tailMs = 3_000, startAtMs = after + 2_000)

        assertEquals(listOf("Quokka flick"), sink.performed)
        assertEquals(1, state.triggers)
    }

    @Test
    fun `arming completes with no hand in frame even if the model disagrees`() {
        // A model over-confident about an empty window is a real thing — it is
        // what an under-trained no-command class produces — and arming must not
        // depend on the classifier getting the easiest case right. Hand absent is
        // neutral on the frame data alone.
        val pipeline = pipeline(ScriptedClassifier(index = 1, confidence = 1.0f), RecordingSink())

        idle(pipeline, 1_000L, 4_000)

        assertTrue(pipeline.isArmed)
    }

    @Test
    fun `arming is announced when it completes`() {
        val pipeline = pipeline(ScriptedClassifier(index = 0), RecordingSink())
        arm(pipeline)

        assertEquals(RecognitionStatus.Armed, pipeline.state.status)
        assertEquals("Ready", pipeline.state.status.primary)
        assertEquals("Show a gesture and it fires its shortcut.", pipeline.state.status.secondary)
        assertTrue(pipeline.state.armed)
    }

    @Test
    fun `re-arming after an interruption throws away the window and the streak`() {
        // Coming back from the media viewer, from a permission dialog, or from
        // the background. The user's hand is very often in front of the lens at
        // exactly that moment, and a gesture that was halfway through its
        // confirmation streak must not complete it on the other side.
        val classifier = ScriptedClassifier(index = 1, confidence = 0.99f)
        val sink = RecordingSink()
        val gate = GestureGate(consecutiveHits = 3, backgroundIndex = 0)
        val pipeline = pipeline(classifier, sink, gate)

        arm(pipeline)
        // Build a streak, but stop before it fires.
        val frames = LandmarkReplay.load(ALPHA)
        var t = 10_000L
        for (frame in frames.take(frames.size / 2)) {
            t = 10_000L + frame.timestampMs
            pipeline.onFrame(frame.channels, ASPECT, t, t)
        }
        assertEquals(0, sink.performed.size)

        // The interruption.
        pipeline.arm()

        assertFalse(pipeline.isArmed)
        assertEquals(0, pipeline.state.recognitions)
        // Continuing the *same* held gesture across the interruption cannot fire:
        // the streak is gone and the neutral sequence has not been served.
        for (frame in frames) {
            t += FRAME_MS
            pipeline.onFrame(frame.channels, ASPECT, t, t)
        }
        assertEquals(emptyList<String>(), sink.performed)
    }

    @Test
    fun `partial landmarks during camera start-up cannot dispatch`() {
        // The first frames after a capture session configures are a mix of empty
        // and half-tracked hands. Feeding those to a classifier produces
        // confident nonsense, and none of it may reach an action.
        val classifier = ScriptedClassifier(index = 1, confidence = 1.0f)
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        val real = LandmarkReplay.load(ALPHA)
        var t = 2_000L
        repeat(200) { i ->
            t += FRAME_MS
            // Alternating: no hand, then a real landmark frame.
            val frame = if (i % 2 == 0) {
                LandmarkReplay.emptyFrame()
            } else {
                real[i % real.size].channels
            }
            pipeline.onFrame(frame, ASPECT, t, t)
        }

        assertEquals(emptyList<String>(), sink.performed)
    }

    @Test
    fun `an armed pipeline still refuses to fire at an empty frame`() {
        // A model confident about a window with no hand in its final frame used
        // to reach the gate, and the display was patched up afterwards — but the
        // action had already run. Now the window is offered as the no-command
        // class, so nothing fires at all.
        val classifier = ScriptedClassifier(index = 1, confidence = 1.0f)
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        // idle() both arms it and then keeps feeding empty frames the classifier
        // insists are a gesture.
        idle(pipeline, 1_000L, 12_000)

        assertTrue(pipeline.isArmed)
        assertEquals("fired at an empty frame", emptyList<String>(), sink.performed)
        assertEquals(RecognitionPhase.WAITING, pipeline.state.phase)
    }

    // ----------------------------------------------------------------- //
    // The core guarantee: one performance, exactly one action
    // ----------------------------------------------------------------- //

    @Test
    fun `a recognized gesture performs exactly one action`() {
        val classifier = ScriptedClassifier(index = 1)
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        val state = replay(pipeline, ALPHA, tailMs = 3_000)

        assertEquals(listOf("Quokka flick"), sink.performed)
        assertEquals(1, state.triggers)
        assertEquals(1, state.recognitions)
        assertEquals("Quokka flick", state.lastGesture)
    }

    @Test
    fun `overlapping windows of one gesture do not fire twice`() {
        val classifier = ScriptedClassifier(index = 2)
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        // Ten seconds of the same confident gesture: dozens of inference windows.
        val state = replay(pipeline, BETA, tailMs = 10_000)

        assertTrue("expected many inference windows, got ${classifier.calls}", classifier.calls > 10)
        assertEquals(1, sink.performed.size)
        assertEquals(1, state.triggers)
        assertTrue(state.status is RecognitionStatus.Holding || state.triggers == 1)
    }

    @Test
    fun `lowering the hand re-arms the gesture`() {
        val classifier = ScriptedClassifier(index = 1)
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        replay(pipeline, ALPHA, tailMs = 2_000)
        assertEquals(1, sink.performed.size)

        // Hand down: the classifier now says no-command, which releases the latch
        // and lets the cooldown expire.
        classifier.index = 0
        val after = idle(pipeline, 30_000L, 3_000)

        // Perform it again.
        classifier.index = 1
        val state = replay(pipeline, ALPHA, tailMs = 2_000, startAtMs = after)

        assertEquals(listOf("Quokka flick", "Quokka flick"), sink.performed)
        assertEquals(2, state.triggers)
    }

    @Test
    fun `the no-command class never fires an action`() {
        val classifier = ScriptedClassifier(index = 0, confidence = 1.0f)
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        val state = replay(pipeline, ALPHA, tailMs = 8_000)

        assertEquals(emptyList<String>(), sink.performed)
        assertEquals(0, state.triggers)
        assertTrue(classifier.calls > 10)
    }

    @Test
    fun `a near miss never fires and asks for another go`() {
        // 0.70 clears the attempt floor but not the firing threshold: the user
        // meant something and it did not land.
        val classifier = ScriptedClassifier(index = 1, confidence = 0.70f)
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        val state = replay(pipeline, ALPHA, tailMs = 0)

        assertEquals(emptyList<String>(), sink.performed)
        assertEquals(0, state.triggers)
        val status = state.status
        assertTrue("expected NotRecognized, got $status", status is RecognitionStatus.NotRecognized)
        assertEquals(0.70f, (status as RecognitionStatus.NotRecognized).confidence, 1e-6f)
    }

    @Test
    fun `ordinary movement is answered neutrally rather than with a failure`() {
        // Well below the attempt floor: this is what a hand that is simply moving
        // looks like, and the screen must not accuse the user of a failed gesture.
        val classifier = ScriptedClassifier(index = 1, confidence = 0.30f)
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        val state = replay(pipeline, ALPHA, tailMs = 0)

        assertEquals(emptyList<String>(), sink.performed)
        assertEquals(0, state.triggers)
        assertEquals(RecognitionStatus.Watching, state.status)
        assertFalse(state.status.isProblem)
    }

    @Test
    fun `cooldown blocks a second gesture that arrives too soon`() {
        val classifier = ScriptedClassifier(index = 1)
        val sink = RecordingSink()
        // Long cooldown so the second gesture certainly lands inside it.
        val gate = GestureGate(cooldownMs = 60_000L, backgroundIndex = 0)
        val pipeline = pipeline(classifier, sink, gate)

        replay(pipeline, ALPHA, tailMs = 1_500)
        assertEquals(1, sink.performed.size)

        // Release, then immediately perform a *different* gesture.
        classifier.index = 0
        val after = idle(pipeline, 30_000L, 1_000)
        classifier.index = 2
        val state = replay(pipeline, BETA, tailMs = 2_000, startAtMs = after)

        assertEquals("cooldown was not enforced", 1, sink.performed.size)
        assertEquals(1, state.triggers)
        assertTrue(
            "expected a Cooldown status, got ${state.status}",
            state.status is RecognitionStatus.Cooldown,
        )
    }

    // ----------------------------------------------------------------- //
    // Label resolution: the user's slots first, the model only as a fallback
    // ----------------------------------------------------------------- //

    @Test
    fun `with no slot for a class, the model's own binding is used`() {
        // The bundled sample model, or a class the user deleted without
        // rebuilding. Showing the trained name beats showing a raw class name.
        val classifier = ScriptedClassifier(index = 2)
        val bound = mutableListOf<String?>()
        val sink = RecordingSink { binding ->
            bound += binding.actionId
            ActionOutcome.Performed(binding.actionId!!, "ran ${binding.actionId}")
        }
        val pipeline = pipeline(classifier, sink)

        val state = replay(pipeline, BETA, tailMs = 1_500)

        // Class 2 is "Banana twist" → TELEPROMPTER_NEXT, per labels.json alone.
        assertEquals(listOf("TELEPROMPTER_NEXT"), bound)
        assertEquals("Banana twist", state.lastGesture)
        assertEquals("ran TELEPROMPTER_NEXT", state.lastAction)
    }

    @Test
    fun `a re-pointed gesture fires the new action with no rebuild`() {
        // The whole point of moving the mapping out of labels.json. The model on
        // disk still says class 2 advances the teleprompter; the user has since
        // said it takes a photo. Nothing was retrained, and the photo action runs.
        val classifier = ScriptedClassifier(index = 2)
        val sink = RecordingSink()
        val slots = listOf(
            dev.motionkey.gestures.GestureSlot(
                name = "banana_twist",
                displayName = "Renamed by the user",
                action = dev.motionkey.actions.CreatorAction.TAKE_PHOTO,
            )
        )
        val pipeline = GesturePipeline(
            metadata = metadata,
            classifier = classifier,
            actions = sink,
            bindings = { GestureBindings.of(slots) },
        )

        // Long enough a tail to carry the photo countdown the slot defaults to.
        val state = replay(pipeline, BETA, tailMs = COUNTDOWN_TAIL_MS)

        assertEquals(listOf("TAKE_PHOTO"), sink.actions)
        // And the name on screen is the one they last typed.
        assertEquals(listOf("Renamed by the user"), sink.performed)
        assertEquals("Renamed by the user", state.lastGesture)
    }

    @Test
    fun `the mapping is re-read on every trigger, not captured at construction`() {
        // A user edits a gesture and comes straight back to Use mode without
        // restarting recognition. The next gesture has to fire the new action.
        val classifier = ScriptedClassifier(index = 2)
        val sink = RecordingSink()
        var action = dev.motionkey.actions.CreatorAction.TAKE_PHOTO
        val pipeline = GesturePipeline(
            metadata = metadata,
            classifier = classifier,
            actions = sink,
            bindings = {
                GestureBindings.of(
                    listOf(
                        dev.motionkey.gestures.GestureSlot("banana_twist", "Banana twist", action)
                    )
                )
            },
        )

        replay(pipeline, BETA, tailMs = COUNTDOWN_TAIL_MS)
        assertEquals(listOf("TAKE_PHOTO"), sink.actions)

        action = dev.motionkey.actions.CreatorAction.TELEPROMPTER_NEXT
        pipeline.reset()
        replay(pipeline, BETA, tailMs = 1_500)

        assertEquals(listOf("TAKE_PHOTO", "TELEPROMPTER_NEXT"), sink.actions)
    }

    // ----------------------------------------------------------------- //
    // Failures in the chain surface instead of vanishing
    // ----------------------------------------------------------------- //

    @Test
    fun `a gesture with no usable action reports it and fires nothing`() {
        val classifier = ScriptedClassifier(index = 1)
        val sink = RecordingSink { ActionOutcome.NoMapping("SOMETHING_THIS_BUILD_LACKS") }
        val pipeline = pipeline(classifier, sink)

        val state = replay(pipeline, ALPHA, tailMs = 1_500)

        assertEquals(1, state.recognitions) // it *was* recognized
        assertEquals(0, state.triggers) // but nothing ran
        val status = state.status
        assertTrue("got $status", status is RecognitionStatus.NoActionMapping)
        assertTrue(status.isProblem)
        assertEquals("Quokka flick", (status as RecognitionStatus.NoActionMapping).gesture)
    }

    /**
     * The regression test for the zero-trigger bug.
     *
     * A `SecurityException` from the vibrator used to unwind out of dispatch,
     * past the trigger bookkeeping, and get swallowed by the camera loop — the
     * UI showed a confident prediction and a counter stuck at zero.
     */
    @Test
    fun `an action that throws is reported and the recognition still counts`() {
        val classifier = ScriptedClassifier(index = 1)
        val sink = ActionSink { throw SecurityException("vibrate: no android.permission.VIBRATE") }
        val pipeline = pipeline(classifier, sink)

        val state = replay(pipeline, ALPHA, tailMs = 1_500)

        assertEquals("the recognition was lost", 1, state.recognitions)
        assertEquals(0, state.triggers)
        val status = state.status
        assertTrue("got $status", status is RecognitionStatus.ActionFailed)
        assertTrue(status.isProblem)
        assertTrue(
            (status as RecognitionStatus.ActionFailed).reason.contains("VIBRATE")
        )
    }

    @Test
    fun `a class index the metadata does not describe surfaces a pipeline error`() {
        val classifier = ScriptedClassifier(index = 7) // model/labels mismatch
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        // No arming: a model whose class table does not match it can never arm,
        // because arming needs a window it can classify. The mismatch has to
        // surface as an error rather than as a screen stuck on "Getting ready".
        val state = replayWithoutArming(pipeline, ALPHA, tailMs = 1_000)

        assertEquals(emptyList<String>(), sink.performed)
        assertEquals(RecognitionPhase.ERROR, state.phase)
        val status = state.status
        assertTrue("got $status", status is RecognitionStatus.PipelineError)
        assertTrue((status as RecognitionStatus.PipelineError).message.contains("do not match"))
    }

    @Test
    fun `a classifier that throws surfaces a pipeline error instead of stalling`() {
        val sink = RecordingSink()
        val pipeline = pipeline({ error("interpreter closed") }, sink)

        val state = replayWithoutArming(pipeline, ALPHA, tailMs = 1_000)

        assertEquals(RecognitionPhase.ERROR, state.phase)
        assertTrue(state.status is RecognitionStatus.PipelineError)
    }

    // ----------------------------------------------------------------- //
    // The four states, and the reason shown in each
    // ----------------------------------------------------------------- //

    @Test
    fun `with no hand in frame the state is waiting and simply says ready`() {
        val pipeline = pipeline(ScriptedClassifier(index = 0), RecordingSink())
        arm(pipeline)

        // Well past the arming acknowledgement, so this is the resting state and
        // not the green "Ready" beat that follows arming.
        idle(pipeline, 10_000L, 6_000)

        assertEquals(RecognitionPhase.WAITING, pipeline.state.phase)
        // Not "no hand detected": nothing is wrong, and the overlay already shows
        // that there is no hand. One message, and it is the one to act on.
        assertEquals(RecognitionStatus.Ready(afterTrigger = false), pipeline.state.status)
        assertFalse(pipeline.state.handPresent)
    }

    @Test
    fun `a hand in frame moves the state to tracking while the window fills`() {
        val pipeline = pipeline(ScriptedClassifier(index = 0), RecordingSink())
        arm(pipeline)
        val frames = LandmarkReplay.load(ALPHA)

        // Only the first few frames: not enough to fill a 24-frame window.
        var state = pipeline.state
        for (frame in frames.take(6)) {
            val t = 10_000L + frame.timestampMs
            state = pipeline.onFrame(frame.channels, ASPECT, t, t)
        }

        assertEquals(RecognitionPhase.TRACKING, state.phase)
        assertTrue(state.handPresent)
        assertTrue("got ${state.status}", state.status is RecognitionStatus.Tracking)
        assertTrue(state.collectProgress > 0f && state.collectProgress < 1f)
    }

    @Test
    fun `confirming a gesture is reported with its streak`() {
        // Three hits needed, so the intermediate Confirming state is observable.
        val gate = GestureGate(consecutiveHits = 3, backgroundIndex = 0)
        val classifier = ScriptedClassifier(index = 1)
        val pipeline = pipeline(classifier, RecordingSink(), gate)
        arm(pipeline)
        val frames = LandmarkReplay.load(ALPHA)

        val streaks = mutableListOf<Int>()
        var confirming: RecognitionStatus.Confirming? = null
        for (frame in frames) {
            val t = 10_000L + frame.timestampMs
            val state = pipeline.onFrame(frame.channels, ASPECT, t, t)
            (state.status as? RecognitionStatus.Confirming)?.let {
                if (streaks.lastOrNull() != it.streak) streaks += it.streak
                confirming = it
            }
        }

        assertNotNull("never observed a Confirming state", confirming)
        assertEquals("Quokka flick", confirming!!.gesture)
        assertEquals(3, confirming!!.needed)
        // The streak is reported as it climbs, so the ring fills rather than jumping.
        assertEquals(listOf(1, 2), streaks)
        assertEquals(2f / 3f, confirming!!.progress, 1e-6f)
    }

    @Test
    fun `a fired result stays on screen long enough to read`() {
        val classifier = ScriptedClassifier(index = 1)
        val pipeline = pipeline(classifier, RecordingSink())

        replay(pipeline, ALPHA, tailMs = 500)
        assertEquals(RecognitionPhase.FIRED, pipeline.state.phase)

        // Well past the hold: the display returns to a live state.
        classifier.index = 0
        idle(pipeline, 60_000L, 2_000)
        assertTrue(pipeline.state.phase != RecognitionPhase.FIRED)
    }

    @Test
    fun `reset clears the counters and the gate`() {
        val classifier = ScriptedClassifier(index = 1)
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        replay(pipeline, ALPHA, tailMs = 1_500)
        assertEquals(1, sink.performed.size)

        pipeline.reset()
        assertEquals(0, pipeline.state.triggers)
        // A reset *is* a re-arm: it puts the pipeline back where a fresh one
        // starts, which is disarmed.
        assertEquals(RecognitionPhase.ARMING, pipeline.state.phase)
        assertFalse(pipeline.isArmed)

        arm(pipeline, fromMs = 80_000L)
        replay(pipeline, ALPHA, tailMs = 1_500, startAtMs = 90_000L)
        assertEquals(2, sink.performed.size)
    }

    // ----------------------------------------------------------------- //
    // Offline
    // ----------------------------------------------------------------- //

    /**
     * Recognition must keep working with the server stopped and the radios off.
     *
     * The structural guarantee is that nothing on this path can reach the
     * network: [GesturePipeline] takes a classifier and an action sink and holds
     * no HTTP client, no URL and no reference to `ModelStore`. Replaying a whole
     * gesture here with no network available at all is the behavioural half.
     */
    @Test
    fun `the pipeline recognizes and fires with no network dependency`() {
        val classifier = ScriptedClassifier(index = 1)
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        val state = replay(pipeline, ALPHA, tailMs = 1_500)

        assertEquals(1, state.triggers)
        // Nothing in the pipeline's construction accepts a URL or a client.
        val constructorTypes = GesturePipeline::class.java.constructors
            .flatMap { it.parameterTypes.toList() }
            .map { it.name }
        assertTrue(
            "the pipeline should take no network type, got $constructorTypes",
            constructorTypes.none { it.contains("http", ignoreCase = true) || it.contains("URL") },
        )
    }

    /**
     * Observed live on a Pixel: with a model over-confident about an empty
     * window, the display alternated between the gate's verdict on stride
     * frames and "no hand" on every frame in between, once per frame.
     */
    @Test
    fun `with no hand in frame the display does not flap between states`() {
        // A classifier that insists on a gesture no matter what it is given.
        val classifier = ScriptedClassifier(index = 1, confidence = 0.99f)
        val pipeline = pipeline(classifier, RecordingSink())

        replay(pipeline, ALPHA, tailMs = 500)

        val seen = mutableSetOf<RecognitionStatus>()
        var t = 60_000L
        repeat(120) {
            t += FRAME_MS
            seen += pipeline.onFrame(LandmarkReplay.emptyFrame(), ASPECT, t, t).status
        }

        // Exactly one status for the whole 120 frames. This gesture did fire
        // during the replay, so the resting state is the "next gesture" wording —
        // which is itself part of the return-to-neutral sequence.
        assertEquals(
            "the display flapped between $seen",
            setOf<RecognitionStatus>(RecognitionStatus.Ready(afterTrigger = true)),
            seen,
        )
        assertEquals(RecognitionPhase.WAITING, pipeline.state.phase)
    }

    /**
     * The full acknowledgement sequence from one performance: the action fires,
     * the screen asks for the hand to be lowered, and once it is, it says it is
     * ready for the next one.
     */
    @Test
    fun `after a gesture the screen asks for neutral and then reports ready again`() {
        val classifier = ScriptedClassifier(index = 1)
        val sink = RecordingSink()
        val pipeline = pipeline(classifier, sink)

        // Perform it: the action runs and the result is held on screen.
        replay(pipeline, ALPHA, tailMs = 0)
        assertEquals(1, sink.performed.size)
        assertTrue(pipeline.state.status is RecognitionStatus.Fired)

        // Keep holding it past the result hold: "lower your hand".
        var t = 40_000L
        val frames = LandmarkReplay.load(ALPHA)
        repeat(90) {
            t += FRAME_MS
            pipeline.onFrame(frames.last().channels, ASPECT, t, t)
        }
        assertTrue(
            "expected Holding, got ${pipeline.state.status}",
            pipeline.state.status is RecognitionStatus.Holding,
        )

        // Lower it: ready for the next one, and still exactly one action.
        repeat(90) {
            t += FRAME_MS
            pipeline.onFrame(LandmarkReplay.emptyFrame(), ASPECT, t, t)
        }
        assertEquals(RecognitionStatus.Ready(afterTrigger = true), pipeline.state.status)
        assertEquals(1, sink.performed.size)
    }

    // ----------------------------------------------------------------- //
    // The photo countdown
    // ----------------------------------------------------------------- //

    /** A slot bound to the photo action, with the countdown on or off. */
    private fun photoSlots(countdown: Boolean) = listOf(
        dev.motionkey.gestures.GestureSlot(
            name = "banana_twist",
            displayName = "Banana twist",
            action = dev.motionkey.actions.CreatorAction.TAKE_PHOTO,
            photoCountdown = countdown,
        )
    )

    /** Records every count announced, so the ticks can be asserted in order. */
    private class RecordingCounter : CountdownSink {
        val counts = mutableListOf<Int>()
        override fun tick(binding: GestureBinding, secondsLeft: Int) {
            counts += secondsLeft
        }
    }

    private fun photoPipeline(
        sink: ActionSink,
        counter: CountdownSink = CountdownSink { _, _ -> },
        countdown: Boolean = true,
    ) = GesturePipeline(
        metadata = metadata,
        classifier = ScriptedClassifier(index = 2),
        actions = sink,
        bindings = { GestureBindings.of(photoSlots(countdown)) },
        counter = counter,
    )

    @Test
    fun `a photo is recognized immediately and captured three seconds later`() {
        val sink = RecordingSink()
        val pipeline = photoPipeline(sink)

        // The gesture lands: recognized, counting, and nothing captured yet.
        replay(pipeline, BETA)
        assertEquals(RecognitionPhase.COUNTDOWN, pipeline.state.phase)
        assertEquals(1, pipeline.state.recognitions)
        assertTrue(sink.actions.isEmpty())

        // ...and three seconds later, exactly one photo.
        replay(pipeline, BETA, tailMs = COUNTDOWN_TAIL_MS)
        assertEquals(listOf("TAKE_PHOTO"), sink.actions)
        assertEquals(1, pipeline.state.triggers)
    }

    @Test
    fun `nothing can fire while a photo is counting down`() {
        // The whole point of the delay is that the user is moving — dropping
        // their arm, turning to the lens — in front of a camera that was, a
        // moment ago, watching for gestures. Not one of those frames may reach
        // the gate.
        val sink = RecordingSink()
        val classifier = ScriptedClassifier(index = 2)
        val pipeline = GesturePipeline(
            metadata = metadata,
            classifier = classifier,
            actions = sink,
            bindings = { GestureBindings.of(photoSlots(countdown = true)) },
        )

        val frames = LandmarkReplay.load(BETA)
        replay(pipeline, BETA)
        assertEquals(RecognitionPhase.COUNTDOWN, pipeline.state.phase)
        val classifiedSoFar = classifier.calls

        // Hold the gesture up for the rest of the count, one frame at a time.
        var t = 10_000L + frames.last().timestampMs
        var guard = 0
        while (guard++ < 400) {
            // Asserted *before* the frame that may end the count, so the
            // invariant under test is "while counting, nothing has fired" and
            // not "the capture never happens".
            if (pipeline.state.phase != RecognitionPhase.COUNTDOWN) break
            assertTrue("an action fired mid-count", sink.actions.isEmpty())
            t += FRAME_MS
            pipeline.onFrame(frames.last().channels, ASPECT, t, t)
        }

        // Not merely gated — never classified. The window is not collected at
        // all, which is what makes "actions are disabled" a property of the
        // pipeline rather than a promise about the gate.
        assertEquals(classifiedSoFar, classifier.calls)
        // One recognition, one capture, however long the hand stayed up.
        assertEquals(1, pipeline.state.recognitions)
        assertEquals(listOf("TAKE_PHOTO"), sink.actions)
    }

    @Test
    fun `the count is announced once per second, downwards`() {
        val counter = RecordingCounter()
        val pipeline = photoPipeline(RecordingSink(), counter)

        replay(pipeline, BETA, tailMs = COUNTDOWN_TAIL_MS)

        assertEquals(listOf(3, 2, 1), counter.counts)
    }

    @Test
    fun `a countdown capture leaves gesture control disarmed`() {
        // Requirement, not an accident: the user has just been counted in with
        // their hand down and their attention on the lens. Whatever they do while
        // looking at the result must not be read as the next gesture.
        val sink = RecordingSink()
        val pipeline = photoPipeline(sink)

        replay(pipeline, BETA, tailMs = COUNTDOWN_TAIL_MS)

        assertEquals(listOf("TAKE_PHOTO"), sink.actions)
        assertFalse("a capture must hand back a disarmed pipeline", pipeline.isArmed)
        // And the result is still on screen rather than replaced by the arming
        // message on the very next camera frame.
        assertTrue(pipeline.state.status is RecognitionStatus.Fired)
    }

    @Test
    fun `a disarmed capture re-arms only after the user returns to neutral`() {
        val sink = RecordingSink()
        val pipeline = photoPipeline(sink)
        replay(pipeline, BETA, tailMs = COUNTDOWN_TAIL_MS)
        assertFalse(pipeline.isArmed)

        // Hand down. Two neutral windows later, gesture control is live again.
        val t = idle(pipeline, fromMs = 60_000L, durationMs = 6_000L)
        assertTrue("returning to neutral must re-arm", pipeline.isArmed)

        // And the next performance fires again — one countdown, one photo.
        replay(pipeline, BETA, tailMs = COUNTDOWN_TAIL_MS, startAtMs = t + 1_000L)
        assertEquals(listOf("TAKE_PHOTO", "TAKE_PHOTO"), sink.actions)
    }

    @Test
    fun `immediate capture skips the countdown entirely`() {
        val sink = RecordingSink()
        val counter = RecordingCounter()
        val pipeline = photoPipeline(sink, counter, countdown = false)

        replay(pipeline, BETA)

        assertEquals(listOf("TAKE_PHOTO"), sink.actions)
        assertTrue("an immediate capture must not count", counter.counts.isEmpty())
        assertTrue(pipeline.state.status is RecognitionStatus.Fired)
        // Nothing to re-arm for: the ordinary latch and cooldown carry it.
        assertTrue(pipeline.isArmed)
    }

    @Test
    fun `leaving gesture control cancels a countdown rather than banking it`() {
        // A photo that lands after the user has walked away is not the one they
        // asked for.
        val sink = RecordingSink()
        val pipeline = photoPipeline(sink)

        replay(pipeline, BETA)
        assertEquals(RecognitionPhase.COUNTDOWN, pipeline.state.phase)

        pipeline.arm()
        idle(pipeline, fromMs = 60_000L, durationMs = 6_000L)

        assertTrue("a cancelled countdown must not capture", sink.actions.isEmpty())
    }

    @Test
    fun `only the photo action counts down`() {
        // Delaying "start recording" would delay the moment the take begins, and
        // delaying a teleprompter line is delaying a line.
        for (action in dev.motionkey.actions.CreatorAction.entries) {
            val binding = GestureBindings.of(
                listOf(
                    dev.motionkey.gestures.GestureSlot("g", "G", action, photoCountdown = true)
                )
            ).all().single()
            assertEquals(
                "${action.id} countdown",
                action == dev.motionkey.actions.CreatorAction.TAKE_PHOTO,
                binding.countsDown,
            )
        }
    }

    private companion object {
        /** Enough empty frames for two neutral windows, with room to spare. */
        const val ARM_FRAME_LIMIT = 500

        /**
         * A replay tail long enough to carry a photo countdown to its capture,
         * with margin for the frames the window needs first.
         */
        const val COUNTDOWN_TAIL_MS = GesturePipeline.COUNTDOWN_MS + 1_500L

        const val ALPHA = "/replay/gesture_alpha.csv"
        const val BETA = "/replay/gesture_beta.csv"
        const val ASPECT = 0.75f
        const val FRAME_MS = 33L

        fun zeros() = List(LandmarkFormat.CHANNELS) { 0.0 }.toString()
        fun ones() = List(LandmarkFormat.CHANNELS) { 1.0 }.toString()
    }
}
