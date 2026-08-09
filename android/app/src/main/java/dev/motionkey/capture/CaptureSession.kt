package dev.motionkey.capture

/**
 * One guided recording session: everything the Teach screen shows while the user
 * records examples for a single class, and every transition it can make.
 *
 * Recording used to be one tap per example, with the result printed at the bottom
 * of a long page — so recording eight examples meant eight round trips between
 * the camera and a button, reading a frame count each time. A session instead
 * runs *itself*: get ready → record → verdict → next example, with the camera
 * never leaving the screen, and stops when the user says so.
 *
 * Immutable, with every transition a pure function returning the next state, so
 * `CaptureSessionTest` drives the whole flow (accepted, rejected, retried,
 * deleted, paused, finished early) on the JVM with no camera and no clock. The UI
 * owns the timers and the files; this owns what the state *means*.
 */
data class CaptureSession(
    /** Wire name of the class being recorded (a gesture slug, or `_background`). */
    val className: String,
    /** What the user calls it. */
    val displayName: String,
    /** True for the everyday-movements class, which is prompted and judged differently. */
    val everyday: Boolean,
    val minimum: Int,
    val recommended: Int,
    /** Clips this class has on disk right now, including ones from earlier sessions. */
    val recorded: Int,
    val step: Step = Step.GetReady(COUNTDOWN_SECONDS),
    /** Accepted in *this* session, for the closing summary. */
    val accepted: Int = 0,
    val rejected: Int = 0,
) {

    /** Where the session is. The UI renders exactly one of these at a time. */
    sealed interface Step {

        /** Counting the user in. [secondsLeft] reaches 0 the moment recording starts. */
        data class GetReady(val secondsLeft: Int) : Step

        /** Capturing. [progress] is 0..1 through the clip. */
        data class Recording(val progress: Float) : Step

        /** The clip has been judged; [verdict] says whether it was kept. */
        data class Review(val verdict: ClipVerdict) : Step

        /** Held at the user's request. Resuming starts the next countdown. */
        data object Paused : Step

        /** The user stopped, or the recommended count was reached. */
        data object Finished : Step
    }

    /** 1-based number of the example being recorded now. */
    val exampleNumber: Int get() = recorded + 1

    /**
     * The "of N" in "Example 3 of 8" — the recommended count, unless the user has
     * chosen to keep going past it, in which case it tracks them.
     */
    val target: Int get() = maxOf(recommended, exampleNumber)

    val remainingToMinimum: Int get() = (minimum - recorded).coerceAtLeast(0)

    val remainingToRecommended: Int get() = (recommended - recorded).coerceAtLeast(0)

    /** Training is only unblocked once every class is past its minimum. */
    val meetsMinimum: Boolean get() = recorded >= minimum

    val meetsRecommended: Boolean get() = recorded >= recommended

    /**
     * The one supporting line on the recording screen: how many more, or that
     * there are enough.
     *
     * It used to read "3 more needed before you can train", then
     * "2 more for better reliability", then "Enough examples — extra ones still
     * help" — three different sentences describing the same axis the example
     * counter above it was already describing. Someone counting themselves in
     * cannot act on the difference between the minimum and the recommended
     * count, so there is now one threshold in the words: below the minimum it
     * says how far, and past it the session is simply finishable.
     */
    val remainingLine: String
        get() = if (meetsMinimum) "Ready to finish" else "$remainingToMinimum more needed"

    /** True once stopping here would not leave the class short. */
    val finishable: Boolean get() = meetsMinimum

    /**
     * "Example 3 of 8" — the only count on the recording screen.
     *
     * A session used to show this *and* "5 recorded · 4 minimum · 8 recommended"
     * *and* a countdown at the same time, which is four numbers for a user who is
     * about to perform a gesture and can act on exactly one of them. The minimum
     * only matters when it is not met, and then it is [remainingLine]'s job.
     */
    val progressLine: String get() = "Example $exampleNumber of $target"

    /**
     * What to perform for this example.
     *
     * Everyday examples cycle through concrete suggestions rather than repeating
     * one instruction: the class only works if the clips are *varied*, and a user
     * told "record ordinary movement" eight times records the same thing eight
     * times.
     */
    val prompt: String
        get() = if (everyday) {
            EVERYDAY_PROMPTS[(exampleNumber - 1).mod(EVERYDAY_PROMPTS.size)]
        } else {
            "Perform “$displayName”"
        }

    /** True while a clip is being captured, so the recorder is running. */
    val capturing: Boolean get() = step is Step.Recording

    // --- transitions ------------------------------------------------------- //

    fun countdown(secondsLeft: Int): CaptureSession =
        copy(step = Step.GetReady(secondsLeft.coerceAtLeast(0)))

    fun startRecording(): CaptureSession = copy(step = Step.Recording(0f))

    fun recordingProgress(progress: Float): CaptureSession =
        copy(step = Step.Recording(progress.coerceIn(0f, 1f)))

    /**
     * Files the verdict on the clip just captured. An accepted clip is on disk,
     * so [recorded] goes up with it; a rejected clip was deleted, so it does not.
     */
    fun review(verdict: ClipVerdict): CaptureSession = copy(
        step = Step.Review(verdict),
        recorded = if (verdict.accepted) recorded + 1 else recorded,
        accepted = if (verdict.accepted) accepted + 1 else accepted,
        rejected = if (verdict.accepted) rejected else rejected + 1,
    )

    /**
     * Moves on after a verdict. Reaching the recommended count ends the session
     * rather than looping forever — the user can still choose [another].
     */
    fun next(): CaptureSession =
        if (meetsRecommended) copy(step = Step.Finished) else copy(step = Step.GetReady(COUNTDOWN_SECONDS))

    /** Records the same example number again after a rejection, or another one past the target. */
    fun another(): CaptureSession = copy(step = Step.GetReady(COUNTDOWN_SECONDS))

    /**
     * Throws away the example just accepted — "that one was wrong". The caller
     * deletes the file; this un-counts it.
     *
     * [next] is where the session goes afterwards: straight back into a countdown
     * when the user is replacing it, or [Step.Paused] when they only wanted it
     * gone and have not said what to do next.
     */
    fun deleteLast(next: Step = Step.GetReady(COUNTDOWN_SECONDS)): CaptureSession = copy(
        recorded = (recorded - 1).coerceAtLeast(0),
        accepted = (accepted - 1).coerceAtLeast(0),
        step = next,
    )

    /**
     * Throws away everything recorded for this class and counts back in from the
     * first example — "these are all wrong, let me start this gesture over".
     */
    fun restart(): CaptureSession = copy(
        recorded = 0,
        accepted = 0,
        rejected = 0,
        step = Step.GetReady(COUNTDOWN_SECONDS),
    )

    /** Reflects a clip deleted from outside the session (the manage-examples list). */
    fun withRecorded(count: Int): CaptureSession = copy(recorded = count.coerceAtLeast(0))

    fun pause(): CaptureSession = copy(step = Step.Paused)

    fun resume(): CaptureSession = copy(step = Step.GetReady(COUNTDOWN_SECONDS))

    fun finish(): CaptureSession = copy(step = Step.Finished)

    /**
     * The line shown when the session ends.
     *
     * What changed, and what the class has now. The retry count went: a user who
     * has just watched three clips be rejected and re-recorded does not need a
     * tally of them, and it was the only number on the screen that described the
     * past rather than the state.
     */
    val summaryLine: String
        get() = buildString {
            append("$accepted added · $recorded on file")
            if (!meetsMinimum) append(" · $remainingToMinimum short")
        }

    companion object {
        /** Long enough to lower the phone and get back into shot. */
        const val COUNTDOWN_SECONDS = 3

        /** How long each example records for. One clip must cover a whole gesture. */
        const val RECORD_MILLIS = 2500L

        /** How long an accepted verdict stays on screen before the next countdown. */
        const val REVIEW_HOLD_MILLIS = 1100L

        /**
         * How the everyday-movements class is introduced: **by the thing it buys
         * the user**, not by the data it collects and not by the failure it
         * prevents.
         *
         * The naming went through three rounds and each one moved further from
         * the model. "Everyday movements" named the data. "Teach when to do
         * nothing" named the task, which was better, but it still needed a
         * sentence of rationale and a list of examples beside it before anyone
         * knew why they would spend six recordings on it — three blocks of copy
         * on a card the user is trying to scan past. "Prevent accidental
         * triggers" names the benefit, which is the only part that answers "why
         * would I". The rationale and the examples moved to [HelpTopic.EVERYDAY]
         * behind the card's own `?`, and the concrete prompts appear where they
         * are actually actionable — inside the recording session, one at a time
         * ([EVERYDAY_PROMPTS]).
         *
         * The class is still called `GestureRegistry.BACKGROUND_DISPLAY_NAME`
         * wherever a class *name* is what is wanted (the readiness list, the
         * class table).
         */
        const val EVERYDAY_TITLE = "Prevent accidental triggers"

        /** The card's own primary button, named for what it improves. */
        const val EVERYDAY_ACTION = "Improve accuracy"

        val EVERYDAY_EXAMPLES = listOf(
            "Hand resting",
            "Scratching your face",
            "Reaching for something",
            "No hand in frame",
        )

        /**
         * Concrete everyday movements to ask for, in order. Straight from the
         * failure mode they prevent: a model that has never seen a hand resting,
         * a hand out of shot, or someone scratching their face will happily
         * classify all three as a command.
         */
        val EVERYDAY_PROMPTS = listOf(
            "Sit still with no hand in the frame",
            "Rest your hand in your lap",
            "Scratch your face or head",
            "Reach for something nearby",
            "Adjust your clothes or hair",
            "Move around naturally, no gestures",
        )

        /** Opens a session for a user-created gesture. */
        fun forGesture(
            className: String,
            displayName: String,
            minimum: Int,
            recommended: Int,
            recorded: Int,
        ): CaptureSession = CaptureSession(
            className = className,
            displayName = displayName,
            everyday = false,
            minimum = minimum,
            recommended = recommended,
            recorded = recorded,
        )

        /** Opens a session for the system-managed everyday-movements class. */
        fun forEveryday(
            className: String,
            displayName: String,
            minimum: Int,
            recommended: Int,
            recorded: Int,
        ): CaptureSession = CaptureSession(
            className = className,
            displayName = displayName,
            everyday = true,
            minimum = minimum,
            recommended = recommended,
            recorded = recorded,
        )
    }
}
