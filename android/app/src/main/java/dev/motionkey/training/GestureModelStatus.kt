package dev.motionkey.training

/**
 * One class as the *installed model* describes it — read out of `labels.json`.
 *
 * Only [name] is load-bearing. The display name and action `labels.json` also
 * carries are a record of what the mapping was at training time, kept for
 * diagnostics and for a model whose classes have no slot on this phone (the
 * bundled sample). What a gesture is *called* and what it *fires* now comes from
 * `GestureRegistry`, which is why neither appears here.
 *
 * A plain value rather than the model's own `GestureClass` so this package stays
 * free of the inference layer.
 */
data class TrainedGesture(val name: String)

/**
 * Where one gesture stands relative to the model that is actually installed.
 *
 * The whole-dataset freshness answers "should I rebuild". It cannot answer the
 * question a user asks while looking at a card, which is about *that* gesture:
 * record one new example and every card reads "outdated", including the two you
 * did not touch. This narrows it to the gesture in front of you and says which
 * kind of stale it is — never built, dropped from the model, or its examples
 * changed.
 *
 * **There is no "name or action changed" state, and adding one back would be a
 * bug.** It existed, it read "The installed model still fires the old action.
 * Rebuild to apply the change", and it was wrong twice over: the installed model
 * does not decide which action fires (`GestureBindings` does, from the user's
 * slots), and rebuilding a classifier cannot change a string in a lookup table
 * any faster than editing the lookup table. Renaming a gesture or re-pointing it
 * now leaves this status exactly where it was, because nothing the classifier
 * knows about has changed.
 *
 * Pure Kotlin so `GestureModelStatusTest` covers every combination.
 */
enum class GestureModelStatus(val label: String, val detail: String) {

    /** No model on the phone at all. */
    NOT_BUILT(
        label = "Not in a model yet",
        detail = "Build your model to start using this gesture.",
    ),

    /** A model is installed, but it was trained without this gesture. */
    MISSING(
        label = "Not in your model",
        detail = "This gesture was added after the model was built. Rebuild to include it.",
    ),

    /** In the model, but trained on a different set of examples. */
    EXAMPLES_CHANGED(
        label = "Examples changed",
        detail = "The model was trained on a different set of examples. Rebuild to use these.",
    ),

    /** Trained on exactly this gesture, with these examples. */
    IN_MODEL(
        label = "In your model",
        detail = "Recognition runs this gesture offline.",
    ),
    ;

    /** True when the installed model does not match this gesture's examples. */
    val stale: Boolean get() = this != IN_MODEL

    companion object {

        /**
         * Works out where [name] stands.
         *
         * [trained] is the installed model's class table, or null when nothing is
         * installed. [recordedDigest] is this class's digest at build time (null
         * for a model built under an older fingerprint format, or one that never
         * had this class); [currentDigest] is its digest now. Neither digest
         * covers the display name or the action — see [DatasetFingerprint].
         *
         * Order matters: absent outranks re-recorded, because that is the order
         * in which the answers stop being useful — "it is not in there at all"
         * makes "its examples differ" beside the point.
         */
        fun of(
            name: String,
            trained: List<TrainedGesture>?,
            recordedDigest: String?,
            currentDigest: String,
        ): GestureModelStatus {
            if (trained == null) return NOT_BUILT
            trained.firstOrNull { it.name == name } ?: return MISSING
            // A model with no per-class digest recorded (the bundled one, or an
            // older build) cannot prove its examples match, and claiming they do
            // is the failure this whole mechanism exists to prevent.
            if (recordedDigest == null || recordedDigest != currentDigest) return EXAMPLES_CHANGED
            return IN_MODEL
        }
    }
}
