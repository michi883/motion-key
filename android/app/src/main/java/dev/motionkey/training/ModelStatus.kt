package dev.motionkey.training

/**
 * The one thing the user needs to know about their model, in one place.
 *
 * Model state used to be spread across four surfaces: a freshness card in Teach,
 * a build timeline underneath it, a stale banner in Use, and a build button whose
 * label was the only hint that a rebuild was needed. They could disagree, and
 * when they did there was no way to tell which one was right.
 *
 * Pure Kotlin so `ModelStatusTest` pins every combination.
 */
enum class ModelStatus {
    /** No usable model, and not enough data to make one. */
    NOT_TRAINED,

    /** Enough examples recorded; nothing built yet. */
    READY_TO_BUILD,

    /** A build is running right now. */
    BUILDING,

    /** Trained on exactly the gestures and examples on the phone. */
    READY,

    /** The gestures or examples changed after this model was trained. */
    OUTDATED,

    /** The last build stopped with an error. */
    FAILED,
}

/** The one button offered next to a [ModelStatus], if any. */
enum class ModelAction(val label: String) {
    BUILD("Build model"),
    REBUILD("Rebuild model"),

    /**
     * Opens the gesture control landing page — it does not start recognizing.
     *
     * Named for what tapping it does. "Use my gestures" promised that using them
     * was about to happen, and for a while it was literally true: the destination
     * began classifying the moment it appeared, so opening it while holding a
     * gesture fired a shortcut. The label and the behaviour were changed together.
     */
    USE("Open gesture control"),
    RETRY("Try again"),
    RECORD("Record examples"),
}

/**
 * What the build screen's one big button does right now.
 *
 * ## The bug this type exists to make impossible
 *
 * The screen used to choose between "build" and "open gesture control" by asking
 * [BuildState.complete] — *did a build finish during this run of the app*. That
 * flag stays true until the process dies, so after one successful build the
 * primary button was permanently **Open gesture control** and **no control on the
 * screen called build at all**. Recording new examples and tapping *Rebuild
 * model* on the gesture card navigated the user to a screen that could not
 * rebuild, with no error and nothing to press. The pipeline was fine the whole
 * time — [BuildPipeline.run] resets itself and a second run has always worked.
 *
 * The question the button has to answer is about the **installed model**, not
 * about session history: does what is on the phone match the examples on the
 * phone. That is [ModelStatus], and it is already computed. [BuildState] only
 * gets a say in the two cases that are genuinely about this run — a build is
 * happening, or the last one broke.
 */
enum class BuildPrompt(val label: String) {
    /** A build is running right now. */
    WAITING("Building…"),

    /** Nothing installed that matches these examples. */
    BUILD("Build model"),

    /** Installed, but the examples moved on after it was trained. */
    REBUILD("Rebuild model"),

    /** The last build stopped with an error. */
    RETRY("Try again"),

    /**
     * The installed model was trained on exactly these examples.
     *
     * The only prompt that does not build, and the reason the screen still
     * offers a quiet *Build again* beside it: "you do not need to" is a good
     * default and a bad dead end.
     */
    USE("Open gesture control"),
    ;

    /** True when tapping this starts a build. */
    val builds: Boolean get() = this != USE && this != WAITING

    companion object {
        /**
         * Order matters: a running build outranks everything (it is about to
         * change the answer), then a failure the user has to act on, then how
         * the installed model relates to the dataset.
         */
        fun of(build: BuildState, model: ModelStatusReport): BuildPrompt = when {
            build.running -> WAITING
            build.failure != null -> RETRY
            model.status == ModelStatus.READY -> USE
            model.status == ModelStatus.OUTDATED -> REBUILD
            else -> BUILD
        }
    }
}

/**
 * A [ModelStatus] with the words that go with it and the single action that
 * follows from it.
 *
 * The action matters as much as the status: after a build installs, the only
 * thing anyone wants is to try it, and making them find their way back to a mode
 * switch is the difference between a demo that flows and one that stalls.
 */
data class ModelStatusReport(
    val status: ModelStatus,
    val headline: String,
    val detail: String,
    val action: ModelAction?,
    /**
     * Why recognition should not be trusted right now, or null when it can be.
     *
     * Two cases, and both look identical from the Use screen unless it says so:
     * the dataset has moved on since the model was trained, or the installed
     * model is the bundled sample and was never the user's at all.
     */
    val warning: String? = null,
) {
    /** True while the user should not be starting another build. */
    val busy: Boolean get() = status == ModelStatus.BUILDING

    /** True when recognition would run something that is not the user's model. */
    val stale: Boolean get() = warning != null

    companion object {

        /**
         * Folds everything that bears on the model into one report.
         *
         * Order matters: a running build outranks everything (it is about to
         * change the answer), then a failure (the user has to act on it), then
         * how the installed model relates to the dataset, and only then whether
         * there is enough data to build at all.
         */
        fun of(
            freshness: ModelFreshness,
            readiness: DatasetReadiness,
            build: BuildState,
        ): ModelStatusReport = when {
            build.running -> ModelStatusReport(
                status = ModelStatus.BUILDING,
                headline = "Building model",
                detail = "This takes a few seconds.",
                action = null,
            )

            build.failure != null -> ModelStatusReport(
                status = ModelStatus.FAILED,
                headline = "Build failed",
                detail = "${build.failure!!.first.title}: ${build.failure!!.second}",
                action = ModelAction.RETRY,
            )

            // Worded for what can actually cause it: a class was added or
            // removed, or examples were recorded, deleted or replaced. It
            // deliberately does *not* say "your gestures changed", which a user
            // reasonably reads as including the name and the action — neither of
            // which the classifier has ever seen, and neither of which can
            // reach this state (see DatasetFingerprint).
            freshness == ModelFreshness.OUTDATED -> ModelStatusReport(
                status = ModelStatus.OUTDATED,
                headline = "Gestures changed",
                detail = "Rebuild before using gesture control.",
                action = if (readiness.ready) ModelAction.REBUILD else ModelAction.RECORD,
                warning = "This model was trained on a different set of examples — " +
                    "it can misread your gestures.",
            )

            freshness == ModelFreshness.CURRENT -> ModelStatusReport(
                status = ModelStatus.READY,
                headline = "Model ready",
                detail = "Your gestures are ready to use.",
                action = ModelAction.USE,
            )

            // A bundled sample model may be installed, but it is not the user's,
            // so it must never read as "ready" — the whole point of the app is
            // that the gestures are theirs.
            readiness.ready -> ModelStatusReport(
                status = ModelStatus.READY_TO_BUILD,
                headline = "Ready to build",
                detail = "You have enough examples.",
                action = ModelAction.BUILD,
                warning = sampleWarning(freshness),
            )

            else -> ModelStatusReport(
                status = ModelStatus.NOT_TRAINED,
                headline = "Not ready yet",
                detail = readiness.problems.firstOrNull()
                    ?: "Create a gesture and record a few examples.",
                action = ModelAction.RECORD,
                warning = sampleWarning(freshness),
            )
        }

        private fun sampleWarning(freshness: ModelFreshness): String? =
            if (freshness == ModelFreshness.BUNDLED) {
                "This is the bundled sample model, not yours — its gestures are not the " +
                    "ones you created."
            } else {
                null
            }
    }
}
