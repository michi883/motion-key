package dev.motionkey.ui

/**
 * One point of help: a short heading and one sentence under it.
 *
 * Deliberately not a paragraph type. Help exists so the screens can stop
 * explaining themselves, and help that is itself three paragraphs long simply
 * moves the wall of text one tap away.
 */
data class HelpPoint(val heading: String, val body: String)

/**
 * The explanations the screens used to carry inline, moved behind a `?`.
 *
 * Every main screen had grown a preamble: what a gesture example is, why the
 * everyday-movements class matters, what a rebuild invalidates, where captures
 * are stored, why recognition does not start on its own. All of it true, all of
 * it worth saying **once**, and none of it worth reading on the fourth visit to
 * the screen. A user who already knows should see a title, a state and a button;
 * a user who does not should be one tap from the answer.
 *
 * The rule the [HelpPoint] shape enforces: a heading you can scan and a single
 * sentence. If an explanation does not fit that, it is usually a sign the screen
 * is doing something that needs simplifying rather than describing.
 *
 * Pure Kotlin, no Android imports, so `HelpTest` can hold the copy to its own
 * rules without a device.
 */
enum class HelpTopic(val title: String, val points: List<HelpPoint>) {

    /** The gesture list. */
    TEACH(
        title = "Teaching gestures",
        points = listOf(
            HelpPoint(
                "Examples",
                "An example is one short clip of you performing your gesture.",
            ),
            HelpPoint(
                "Why several",
                "MotionKey learns from the small differences between them.",
            ),
            HelpPoint(
                "When to rebuild",
                "Recording, replacing or deleting examples needs a new model.",
            ),
            HelpPoint(
                "When not to",
                "Renaming a gesture or changing its action applies straight away.",
            ),
        ),
    ),

    /** Creating or editing one gesture. */
    GESTURE_SETUP(
        title = "Setting up a gesture",
        points = listOf(
            HelpPoint("Name", "Anything you like — it is only ever shown to you."),
            HelpPoint("Action", "The shortcut this gesture fires when MotionKey sees it."),
            HelpPoint("Test action", "Runs the shortcut now, with no model involved."),
            HelpPoint(
                "Applies immediately",
                "Name, action and feedback take effect without rebuilding.",
            ),
        ),
    ),

    /**
     * The no-command class, introduced by what it buys rather than what it is.
     *
     * The card used to carry this as a heading, a sentence of rationale and a
     * three-item list — a paragraph on a setup screen, which is a paragraph
     * nobody reads.
     */
    EVERYDAY(
        title = "Preventing accidental triggers",
        points = listOf(
            HelpPoint(
                "What it does",
                "Records ordinary movements so MotionKey learns when not to react.",
            ),
            HelpPoint("Hand resting", "Sit with your hand down or in your lap."),
            HelpPoint("Scratching your face", "Anything you do without meaning anything by it."),
            HelpPoint("Reaching for something", "Normal movement across the frame."),
            HelpPoint("No hand in frame", "An empty shot counts too, and is worth recording."),
        ),
    ),

    /** A guided recording session. */
    RECORD(
        title = "Recording examples",
        points = listOf(
            HelpPoint("Stay in frame", "Keep your whole hand visible for the whole clip."),
            HelpPoint("Perform it naturally", "Move the way you will really use the gesture."),
            HelpPoint("Vary it slightly", "Small differences between examples help recognition."),
            HelpPoint("Rejected clips", "A rejected clip is deleted, so just try it again."),
        ),
    ),

    /** Upload, train, install. */
    BUILD(
        title = "Building your model",
        points = listOf(
            HelpPoint("Three steps", "Your examples upload, a model trains, and it installs here."),
            HelpPoint("The only network step", "Recognition afterwards runs entirely on the phone."),
            HelpPoint("How long", "A few seconds for a set of gestures this size."),
            HelpPoint("When to rebuild", "Whenever you record, replace or delete examples."),
        ),
    ),

    /** The gesture control landing page. */
    CONTROL(
        title = "Gesture control",
        points = listOf(
            HelpPoint("Start deliberately", "Nothing is recognized until you tap Start."),
            HelpPoint("Lower your hand", "MotionKey waits for an empty frame before it arms."),
            HelpPoint("Between gestures", "Return to neutral so the next one is read cleanly."),
            HelpPoint("Offline", "Recognition never touches the network."),
        ),
    ),

    /** Active recognition. */
    USE(
        title = "Using your gestures",
        points = listOf(
            HelpPoint("Ready", "MotionKey is watching — perform a gesture to fire it."),
            HelpPoint("Return to neutral", "Lower your hand afterwards so the next one counts."),
            HelpPoint("One hand", "Keep a single hand in frame, roughly centred."),
            HelpPoint("Offline", "Nothing leaves the phone while gesture control runs."),
        ),
    ),

    /** The capture grid. */
    MEDIA(
        title = "Your media",
        points = listOf(
            HelpPoint("Where they live", "Inside MotionKey — never in your phone's gallery."),
            HelpPoint("Sharing", "Share sends a copy out through the usual apps."),
            HelpPoint("Offline", "Everything here opens with no network at all."),
            HelpPoint("Deleting", "Delete removes the file from this phone for good."),
        ),
    ),

    /** One photo, full screen. */
    PHOTO(
        title = "Photo",
        points = listOf(
            HelpPoint("Share", "Sends a copy out through the usual apps."),
            HelpPoint("Open in…", "Hands the file to another app on this phone."),
            HelpPoint("Delete", "Removes it from this phone for good."),
            HelpPoint("Resolution", "Photos come from the camera stream MotionKey watches."),
        ),
    ),

    /** One video, full screen. */
    VIDEO(
        title = "Video",
        points = listOf(
            HelpPoint("Playback", "Tap the video for play, pause and the scrubber."),
            HelpPoint("No audio", "MotionKey records picture only and never asks for a mic."),
            HelpPoint("Share", "Sends a copy out through the usual apps."),
            HelpPoint("Delete", "Removes it from this phone for good."),
        ),
    ),

    /** The developer drawer. */
    ADVANCED(
        title = "Advanced",
        points = listOf(
            HelpPoint("Training server", "Only used while building a model."),
            HelpPoint("Model details", "What the installed model was trained on."),
            HelpPoint("Live diagnostics", "Open them inside gesture control, where they update."),
        ),
    ),
    ;

    companion object {
        /**
         * The help a screen opens, so the `?` on every page is wired the same way
         * and no page can end up pointing at another page's answers.
         */
        fun forScreen(screen: Screen): HelpTopic = when (screen.name) {
            // Matched on the name rather than the constant: `ScreenStructureTest`
            // pins that nothing in this package but the Activity mentions the
            // recognition screen by symbol, because a reference to it is one
            // refactor away from being a navigation to it.
            "GESTURES" -> TEACH
            "RECORD" -> RECORD
            "BUILD" -> BUILD
            "CONTROL" -> CONTROL
            "MEDIA" -> MEDIA
            else -> USE
        }
    }
}
