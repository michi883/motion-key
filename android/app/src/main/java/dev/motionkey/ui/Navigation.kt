package dev.motionkey.ui

/**
 * The three things a person does with MotionKey, and the one place each of them
 * lives.
 *
 * Everything used to hang off the gesture list: media was buried in an overflow
 * menu and in a thumbnail that only appeared after a capture, and there was no
 * way to look at yesterday's photos without going through a screen about training.
 * A destination the user has to perform a gesture to reach is not a destination.
 *
 * Sections are the persistent bar; [Screen]s are the pages inside them.
 */
enum class NavSection(val label: String, val summary: String) {
    /** Create gestures, assign actions, record examples, build the model. */
    TEACH("Teach", "Create gestures and build your model"),

    /** Review the shortcuts, start recognition deliberately, perform gestures. */
    CONTROL("Control", "Start gesture control and use your gestures"),

    /** Look at, play, share and delete what gestures captured. */
    MEDIA("Media", "Photos and videos your gestures captured"),
}

/**
 * The six pages MotionKey has, each of which owns the whole window.
 *
 * The old layout was one permanently large camera preview with a short scrolling
 * control panel wedged underneath it. Everything the user had to decide lived in
 * that panel, so every decision cost several scrolls to reveal a few lines at a
 * time, and the camera took up the space whether or not the current job needed
 * it. Now each job is a page, and the camera is only on screen when the job is
 * about what the camera sees.
 *
 * [cameraVisible] is the rule that split: recording and recognition are pointless
 * without the preview, and choosing what a gesture is called or watching a model
 * build has nothing to do with it.
 *
 * **"Hidden" means covered, never unmounted.** The preview is mounted once by the
 * Activity and stays mounted — moving it between call sites re-parents the
 * `PreviewView` and crashes, and mounting it only where it shows is worse: CameraX
 * cannot configure a capture session until every attached use case has a surface,
 * so an unmounted `PreviewView` times the session out and `ImageAnalysis` silently
 * delivers nothing for the rest of the run. So [opaque] screens draw over the
 * preview rather than removing it.
 *
 * Pure Kotlin, no Android imports, so `NavigationTest` pins the rules.
 */
enum class Screen(
    val title: String,
    val section: NavSection,
    /** True when the live preview is the background of this screen. */
    val cameraVisible: Boolean,
    /** True when recognition should be running while this screen is up. */
    val recognizing: Boolean,
) {
    /** The gesture list: names, actions, example counts. The home screen. */
    GESTURES(
        title = "Your gestures",
        section = NavSection.TEACH,
        cameraVisible = false,
        recognizing = false,
    ),

    /** A guided recording session, full-screen on the camera. */
    RECORD(
        title = "Recording examples",
        section = NavSection.TEACH,
        cameraVisible = true,
        recognizing = false,
    ),

    /** Upload → train → install, with nothing to look at in the camera. */
    BUILD(
        title = "Build model",
        section = NavSection.TEACH,
        cameraVisible = false,
        recognizing = false,
    ),

    /**
     * The gesture control landing page: shortcuts, model state, recent captures,
     * and one button that starts recognition.
     *
     * **This is what "Control" opens, and it does not recognize anything.** The
     * screen used to start recognizing the instant it appeared, which meant
     * navigating to it while holding a gesture — exactly what someone does when
     * they are checking whether their gesture works — performed an action nobody
     * asked for. With "Start or stop video recording" bound, that is a take
     * started by the act of opening a screen. Recognition is now something the
     * user asks for, on a page that first shows them what it will do.
     */
    CONTROL(
        title = "Gesture control",
        section = NavSection.CONTROL,
        cameraVisible = false,
        recognizing = false,
    ),

    /** Active recognition: full-screen camera, fixed HUD, live creator surface. */
    USE(
        title = "Gesture control active",
        section = NavSection.CONTROL,
        cameraVisible = true,
        recognizing = true,
    ),

    /**
     * The photos and videos gestures have captured: open, play, share, delete.
     *
     * A capture action is not finished at the moment the file is written. "Take a
     * photo" whose photo cannot be looked at is a counter with extra steps, so
     * the result needs somewhere to be — and somewhere reachable *before* the
     * first capture, or the user cannot tell an empty library from a broken one.
     */
    MEDIA(
        title = "Media",
        section = NavSection.MEDIA,
        cameraVisible = false,
        recognizing = false,
    ),
    ;

    /** True when this screen draws its own opaque background over the preview. */
    val opaque: Boolean get() = !cameraVisible

    /**
     * True when the persistent section bar is drawn under this screen.
     *
     * The two camera pages are the exceptions: their controls float over a live
     * preview at fixed positions, and a nav bar there would both cover the frame
     * the user is gesturing into and offer a one-tap exit from a recording
     * session that has state to lose. Both carry their own explicit way out.
     */
    val showsNavBar: Boolean get() = this != RECORD && this != USE

    /**
     * Where the system back button goes, or null to leave the app.
     *
     * Each page returns to the head of its own section, and the head of a
     * section returns to Teach — which is the app's home. [MEDIA] is a section
     * head too, so its own back goes home; the Activity separately remembers
     * when Media was opened mid-session and returns there instead, because a
     * creator who taps a thumbnail to check a photo has not finished using
     * gesture control.
     */
    val back: Screen?
        get() = when (this) {
            GESTURES -> null
            RECORD, BUILD -> GESTURES
            CONTROL -> GESTURES
            USE -> CONTROL
            MEDIA -> GESTURES
        }

    companion object {
        /** The screen the app opens on. */
        val HOME = GESTURES

        /** Where the persistent bar's [NavSection] tabs go. */
        fun headOf(section: NavSection): Screen = when (section) {
            NavSection.TEACH -> GESTURES
            // Never USE: tapping a tab must not start recognition, which is the
            // whole reason CONTROL exists as a page of its own.
            NavSection.CONTROL -> CONTROL
            NavSection.MEDIA -> MEDIA
        }
    }
}
