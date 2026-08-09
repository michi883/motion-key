package dev.motionkey.inference

/**
 * The four states the recognition screen renders large enough to read from
 * across a room, plus the two it can be in when it is not recognizing.
 *
 * Confidence is deliberately *not* one of these. A number the user cannot act on
 * is not feedback; it belongs in the diagnostics panel.
 */
enum class RecognitionPhase {
    /** Not running. */
    STOPPED,

    /**
     * Running, but waiting for the neutral state that makes it safe to fire.
     *
     * Nothing dispatches in this phase — see [GestureArming]. It is its own phase
     * rather than a flavour of [WAITING] because the two mean opposite things to
     * the user: waiting is "go ahead", arming is "not yet".
     */
    ARMING,

    /** Running, armed, but there is nothing to work with yet. */
    WAITING,

    /** A hand is in frame and its motion is being collected. */
    TRACKING,

    /** A gesture is winning and being confirmed. */
    RECOGNIZED,

    /**
     * A gesture was recognized and its capture is being counted in.
     *
     * Its own phase rather than a flavour of [RECOGNIZED] or [FIRED], because it
     * is neither: the decision is made and nothing has happened yet. **Nothing
     * else can fire while the pipeline is in it** — no window is collected and
     * the gate is never offered one, the same guarantee arming gives.
     */
    COUNTDOWN,

    /** An action just fired; held on screen long enough to read. */
    FIRED,

    /** The pipeline cannot run. */
    ERROR,
}

/**
 * How a status should *look*. Colour, icon and opacity are allowed to change with
 * it; nothing about the layout is.
 */
enum class RecognitionTone {
    /** Not running. */
    OFF,

    /** Running, nothing to report. The resting state. */
    NEUTRAL,

    /** Working on something — a hand is being followed. */
    TRACKING,

    /** A gesture is winning and being confirmed. */
    CONFIRMING,

    /** A gesture fired. */
    SUCCESS,

    /** Something is wrong and the user or developer has to fix it. */
    PROBLEM,
}

/**
 * Why the pipeline is where it is — in particular, why a gesture the model is
 * confident about did *not* fire an action.
 *
 * "Confident prediction, nothing happens, no explanation" is the state that
 * makes the app feel broken, so every non-trigger path has a case here and the
 * UI always shows one. Each carries the words the user reads, so the explanation
 * cannot drift from the condition that produced it.
 *
 * **Two lines, always two.** The HUD renders [primary] and [secondary] at fixed
 * positions in a fixed-size box, so nothing grows when a gesture fires or shrinks
 * when it is idle — the single most distracting thing about the old screen. The
 * structured fields ([title], [gesture], [result], [guidance]) are what the two
 * lines are composed from, and what tests assert against.
 *
 * **One message at a time.** [primary] is the only primary message, with the
 * user's own name for the gesture folded into it rather than competing with it
 * on a second row; the camera overlay shows the hand and says nothing. "No hand
 * in frame" over the preview and "Show a gesture" underneath it were two ways of
 * saying one thing.
 *
 * No Android imports — covered by `RecognitionStatusTest` and asserted
 * throughout `GesturePipelineTest`.
 */
sealed interface RecognitionStatus {

    /** The state, in two or three words. The only primary message on screen. */
    val title: String

    /** The user's own name for the gesture involved, when one is. */
    val gesture: String? get() = null

    /** What the action did — "Recording started" — when one just ran. */
    val result: String? get() = null

    /** What to do next. Never repeats [title]. */
    val guidance: String

    /** True when this state is a problem the user (or the developer) must fix. */
    val isProblem: Boolean get() = false

    val tone: RecognitionTone

    /**
     * The one line the HUD shows large — the state with the user's own name for
     * the gesture folded into it, so there is a single primary message rather
     * than a title and a name competing for the same glance.
     *
     * `Ready` · `Tracking gesture` · `Confirming “Hand close”` ·
     * `“Hand close” recognized` · `Lower your hand` · `Ready for next gesture`.
     */
    val primary: String get() = title

    /**
     * The short line under it: what the action *did* if one just ran, otherwise
     * what to do next. Never a second state.
     */
    val secondary: String get() = result ?: guidance

    data object Stopped : RecognitionStatus {
        override val title = "Stopped"
        override val guidance = "Start gesture control to use your gestures."
        override val tone = RecognitionTone.OFF
    }

    data object ModelMissing : RecognitionStatus {
        override val title = "No model yet"
        override val guidance = "Record examples, then build your model."
        override val isProblem = true
        override val tone = RecognitionTone.PROBLEM
    }

    /**
     * Gesture control has started and **nothing can fire yet**.
     *
     * The state that did not exist, and whose absence meant opening the screen
     * with a hand up performed an action the user never asked for. It has two
     * wordings because it has two causes, and they need different things from
     * the user: with no hand in frame the app is simply working through its
     * neutral windows, and with a hand up it is waiting for that hand to come
     * down. Saying "Getting ready" at someone holding a gesture would leave them
     * holding it.
     */
    data class Arming(val handPresent: Boolean, val progress: Float) : RecognitionStatus {
        override val title = if (handPresent) "Lower your hand" else "Getting ready"
        override val guidance = if (handPresent) {
            "Nothing fires until your hand is out of frame."
        } else {
            "Checking the camera. Nothing can fire yet."
        }
        override val tone = RecognitionTone.TRACKING
    }

    /**
     * Arming just completed. Held for one beat, then it becomes [Ready].
     *
     * This is the moment the user is waiting for, so it is announced rather than
     * inferred: going straight from "Getting ready" to "Ready" is a screen that
     * changed while they were looking at their hand.
     */
    data object Armed : RecognitionStatus {
        override val title = "Ready"
        override val guidance = "Show a gesture and it fires its shortcut."
        override val tone = RecognitionTone.SUCCESS
    }

    /**
     * Running, hand down, nothing to do — the resting state.
     *
     * After an action has fired this reads "Ready for next gesture", which is the
     * end of the acknowledgement sequence: recognized → lower your hand → ready
     * again. It is the same state either way; only the words differ.
     */
    data class Ready(val afterTrigger: Boolean = false) : RecognitionStatus {
        override val title = if (afterTrigger) "Ready for next gesture" else "Ready"
        override val guidance = if (afterTrigger) "Show another gesture." else "Show a gesture in frame."
        override val tone = RecognitionTone.NEUTRAL
    }

    data object MoveIntoFrame : RecognitionStatus {
        override val title = "Move hand into frame"
        override val guidance = "Only part of your hand is visible."
        override val tone = RecognitionTone.TRACKING
    }

    data class Tracking(val progress: Float) : RecognitionStatus {
        override val title = "Tracking"
        override val guidance = "Keep going for about a second."
        override val tone = RecognitionTone.TRACKING
    }

    /**
     * A hand is in frame and moving, and none of it looks like a command.
     *
     * This is the state ordinary movement lands in, so it is deliberately
     * uneventful: scratching your face used to be answered with "Not sure yet",
     * which reads as a failure the user has to do something about. Nothing is
     * wrong here and nothing is asked for.
     */
    data object Watching : RecognitionStatus {
        override val title = "Watching"
        override val guidance = "Nothing fires until you perform a gesture."
        override val tone = RecognitionTone.NEUTRAL
    }

    /**
     * A hand has arrived but has not done anything yet.
     *
     * The neutral state between "no hand" and "a gesture is being collected".
     * Announcing "Tracking gesture" the instant a hand appears claims a gesture
     * is under way when the user has only just raised their arm.
     */
    data object HandDetected : RecognitionStatus {
        override val title = "Hand detected"
        override val guidance = "Perform a gesture when you are ready."
        override val tone = RecognitionTone.NEUTRAL
    }

    /**
     * The model saw something gesture-shaped and could not pin it down.
     *
     * Only reachable when the classifier was genuinely close (see
     * [GestureGate.attemptConfidence]) **and stayed close across consecutive
     * windows** (see [GestureGate.attemptHits]) — a deliberate attempt that
     * missed, not every stray movement that happened to brush the threshold. It
     * also decays on its own (`GesturePipeline.NOT_RECOGNIZED_HOLD_MS`), because
     * a failure message that outlives the failure becomes a verdict on whatever
     * the user does next.
     */
    data class NotRecognized(val confidence: Float, val threshold: Float) : RecognitionStatus {
        override val title = "Not recognized"
        override val guidance = "Try that once more, more distinctly."
        override val tone = RecognitionTone.TRACKING
    }

    /**
     * The gesture landed and its photo is three seconds away.
     *
     * The HUD says *what* is happening; the count itself is the large numeral
     * over the preview, so this line deliberately does not repeat it. A HUD that
     * also counted would be the same message in two sizes, and the one that
     * matters from across a room is the big one.
     */
    data class CountingDown(
        override val gesture: String,
        val secondsLeft: Int,
    ) : RecognitionStatus {
        override val title = "Taking a photo"
        override val guidance = "Get in position."
        override val tone = RecognitionTone.CONFIRMING
    }

    data class Confirming(
        override val gesture: String,
        val streak: Int,
        val needed: Int,
    ) : RecognitionStatus {
        override val title = "Confirming"
        override val primary = "Confirming “$gesture”"
        // The ring already shows how far through the streak it is, and a user
        // holding a pose cannot act on "1 of 2".
        override val guidance = "Hold the gesture steady."
        override val tone = RecognitionTone.CONFIRMING

        /** 0..1, drives the debounce progress ring. */
        val progress: Float get() = (streak.toFloat() / needed).coerceIn(0f, 1f)
    }

    data class Cooldown(
        override val gesture: String,
        val remainingMs: Long,
    ) : RecognitionStatus {
        override val title = "Just a moment"
        override val guidance = "“$gesture” just fired — hold on."
        override val tone = RecognitionTone.NEUTRAL
    }

    /**
     * The gesture that just fired is still being held.
     *
     * Worded "Return to neutral" rather than "Lower your hand" so it cannot be
     * confused with [Arming]'s request, which looks identical on screen and means
     * something quite different: one is "you already got your action", the other
     * is "nothing has happened yet and nothing will until you do this".
     */
    data class Holding(override val gesture: String) : RecognitionStatus {
        override val title = "Return to neutral"
        override val guidance = "“$gesture” fired. Lower your hand."
        override val tone = RecognitionTone.NEUTRAL
    }

    /**
     * An action ran. [result] is what it *did* — "Recording started", "Highlight 3
     * added at 0:14" — not the name of the action that was requested, because the
     * user cannot check "action fired" against anything.
     */
    data class Fired(
        override val gesture: String,
        override val result: String,
        val triggers: Int,
    ) : RecognitionStatus {
        override val title = "Gesture recognized"
        override val primary = "“$gesture” recognized"
        override val guidance = "Lower your hand when you are done."
        override val tone = RecognitionTone.SUCCESS
    }

    /**
     * The gesture was recognized and its action understood — there was just
     * nothing for it to act on: a teleprompter already on its last line, a photo
     * with no camera frame yet.
     *
     * Deliberately **not** a problem: nothing is broken and the user did nothing
     * wrong. The gesture is acknowledged by name, and the reason names the one
     * thing that would make it work.
     */
    data class ActionUnavailable(
        override val gesture: String,
        val reason: String,
    ) : RecognitionStatus {
        override val title = "Nothing to do yet"
        override val primary = "“$gesture” recognized"
        override val guidance = reason
        override val tone = RecognitionTone.NEUTRAL
    }

    /**
     * The gesture is bound to an action this build cannot perform.
     *
     * Reachable when a slot saved by an older build names a removed action. It is
     * a problem — the gesture does nothing until it is fixed — but it is stated as
     * the app's change rather than the user's mistake, and it names the one thing
     * that fixes it. What it must never do is quietly fire something else.
     */
    data class NoActionMapping(
        override val gesture: String,
        val actionId: String?,
    ) : RecognitionStatus {
        override val title = "Action no longer available"
        override val primary = "“$gesture” has no action"
        override val guidance = dev.motionkey.actions.CreatorAction.unavailableNote(actionId)
        override val isProblem = true
        override val tone = RecognitionTone.PROBLEM
    }

    data class ActionFailed(
        override val gesture: String,
        val reason: String,
    ) : RecognitionStatus {
        override val title = "Action failed"
        override val guidance = reason
        override val isProblem = true
        override val tone = RecognitionTone.PROBLEM
    }

    data class PipelineError(val message: String) : RecognitionStatus {
        override val title = "Recognition error"
        override val guidance = message
        override val isProblem = true
        override val tone = RecognitionTone.PROBLEM
    }
}
