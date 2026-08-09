package dev.motionkey.training

import dev.motionkey.gestures.GestureRegistry
import dev.motionkey.gestures.GestureSlot

/**
 * A short, stable digest of everything a training run consumes.
 *
 * The installed model is only as good as the data it was trained on, and the
 * user can change that data at any time — add a gesture, delete one, record
 * another example, delete an example, re-record the lot. None of that used to be
 * visible: the phone kept running yesterday's model against today's gesture list,
 * with no hint that anything was stale.
 *
 * So a build records the fingerprint of what it trained on, and the app compares
 * it against the fingerprint of what is on disk now. Different means outdated,
 * and outdated means "Rebuild model".
 *
 * ## What is deliberately *not* in here
 *
 * A gesture's display name, the action it fires, and its haptic and sound
 * preferences are **not** part of this digest, and putting them back would be a
 * bug — the one this file exists to document.
 *
 * They used to be. [forClass] hashed `displayName` and `actionId` alongside the
 * clip names, and because the whole-dataset digest is a digest *of the per-class
 * digests*, re-pointing one gesture from "Take a photo" to "Mark a highlight"
 * changed `all` and the app declared the model outdated. It then asked the user
 * to upload their entire dataset and retrain a classifier — to change a string in
 * a lookup table.
 *
 * The classifier maps a landmark sequence to a class index. It has never seen a
 * display name or an action id; neither field moves a single weight. What the
 * user changed was **which action the app runs when that index wins**, which is
 * local metadata (`GestureRegistry`), resolved at recognition time by
 * `GestureBindings`, and takes effect on the very next gesture.
 *
 * The line to hold: this digest covers **what the trainer reads** — which classes
 * exist, and which recordings are in each. Everything else about a gesture is
 * presentation, lives on the phone, and is free to change.
 *
 * Pure Kotlin (no Android imports, no hashing library) so `DatasetFingerprintTest`
 * pins exactly which changes must move it — and which must not.
 */
object DatasetFingerprint {

    /**
     * Per-class digests plus the digest of the whole dataset.
     *
     * The whole-dataset digest answers "should the model be rebuilt". The
     * per-class ones answer the question a user actually asks, which is about
     * *one* gesture: "is the thing I just recorded in the model yet?" Without
     * them a single new example anywhere marks everything stale, and the card for
     * the gesture you did not touch says the same thing as the card for the one
     * you did.
     */
    data class Record(val all: String, val classes: Map<String, String>) {

        /** The digest for one class, or null if it was not part of this dataset. */
        fun forClass(className: String): String? = classes[className]

        /**
         * Flat text, one entry per line, for the file stored next to the model.
         * Deliberately not JSON: `org.json` is stubbed in JVM unit tests and this
         * format is entirely ours.
         */
        fun encode(): String = buildString {
            append(FORMAT).append('\n')
            append("all=").append(all)
            for ((name, digest) in classes.toSortedMap()) {
                append('\n').append(name).append('=').append(digest)
            }
        }

        companion object {
            /**
             * Reads back [encode]. Anything that is not this format — including
             * the `fingerprint_v2` records written while display names and
             * actions were still mixed in — decodes to a record with no per-class
             * entries and the raw text as [all], so it compares unequal to
             * anything current and the app asks for a rebuild once. That is the
             * safe direction to be wrong in: the alternative is treating a
             * digest computed over different inputs as if it were comparable.
             */
            fun decode(text: String?): Record? {
                val trimmed = text?.trim().orEmpty()
                if (trimmed.isEmpty()) return null
                val lines = trimmed.lines()
                if (lines.firstOrNull() != FORMAT) return Record(trimmed, emptyMap())
                var all = ""
                val classes = mutableMapOf<String, String>()
                for (line in lines.drop(1)) {
                    val key = line.substringBefore('=', "")
                    val value = line.substringAfter('=', "")
                    if (key.isEmpty() || value.isEmpty()) continue
                    if (key == "all") all = value else classes[key] = value
                }
                return Record(all, classes)
            }
        }
    }

    /**
     * Bumped when [Record.encode]'s shape *or its inputs* change.
     *
     * v3 dropped display name and action from the digest. The version had to move
     * with them: a v2 digest and a v3 digest over the same dataset are different
     * numbers, and comparing them would report an outdated model for every user
     * exactly once — which is what the format check turns into a single honest
     * rebuild instead of a silent mismatch.
     */
    const val FORMAT = "fingerprint_v3"

    /**
     * Digests the training data behind [slots]: which classes exist, and the
     * recordings in each.
     *
     * [clipNamesFor] returns the file names of one class's recordings — names,
     * not contents: a recording is immutable once written, so its name (which
     * carries its timestamp) identifies it, and hashing megabytes of CSV on every
     * recomposition would not.
     *
     * The everyday-movements class is always included even when empty, so
     * training with zero everyday clips and training with three do not collide.
     */
    fun of(slots: List<GestureSlot>, clipNamesFor: (String) -> List<String>): Record {
        val classes = linkedMapOf<String, String>()
        for (className in listOf(GestureRegistry.BACKGROUND_NAME) + slots.map { it.name }) {
            classes[className] = forClass(className, clipNamesFor(className))
        }
        // The whole-dataset digest is a digest *of the per-class digests*, so the
        // two can never disagree about whether something changed.
        val canonical = buildString {
            append("v3")
            for ((name, digest) in classes) append('\n').append(name).append('|').append(digest)
        }
        return Record(hash(canonical), classes)
    }

    /**
     * The digest of one class: what the trainer is given for it — the class name
     * it trains under, and the recordings it holds.
     *
     * Nothing about how the class is *presented* belongs here. See the note on
     * the file.
     */
    fun forClass(className: String, clipNames: List<String>): String = hash(
        buildString {
            append(className)
            for (clip in clipNames.sorted()) append('|').append(clip)
        }
    )

    /**
     * FNV-1a 64, hex. Not cryptographic — it only has to change when the input
     * does, and be identical across app restarts, which `String.hashCode` also
     * manages but with far more collisions on short similar strings.
     */
    private fun hash(text: String): String {
        var h = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
        for (byte in text.encodeToByteArray()) {
            h = h xor (byte.toLong() and 0xff)
            h *= 0x100000001b3L
        }
        return h.toULong().toString(16).padStart(16, '0')
    }
}

/**
 * How the installed model relates to the **training data** on the phone right now.
 *
 * This is the state the Use screen has to be honest about: recognizing with a
 * model that predates the user's last *recording* is the one way the app can
 * misclassify a gesture while looking like it works.
 *
 * It says nothing about names or actions. Those are resolved live from the
 * user's slots, so a model is not stale for firing an action the user changed
 * five seconds ago — it fires the new one.
 */
enum class ModelFreshness {

    /** Nothing installed. Recognition has nothing to run. */
    NONE,

    /**
     * A model is installed but MotionKey did not train it here — the demo model
     * bundled in assets, trained on synthetic data with someone else's classes.
     */
    BUNDLED,

    /** Trained on exactly the classes and recordings currently on the phone. */
    CURRENT,

    /** The training data has changed since this model was trained. */
    OUTDATED,
    ;

    val usable: Boolean get() = this != NONE

    /** True when the user should be nudged to rebuild before trusting it. */
    val stale: Boolean get() = this == OUTDATED || this == BUNDLED

    val headline: String
        get() = when (this) {
            NONE -> "No model yet"
            BUNDLED -> "Demo model installed"
            CURRENT -> "Model matches your gestures"
            OUTDATED -> "Your examples changed"
        }

    val detail: String
        get() = when (this) {
            NONE -> "Record examples in Teach, then build your model."
            BUNDLED -> "This is the bundled sample model, not yours. Build yours in Teach."
            CURRENT -> "Recognition is running your personalized model, offline."
            OUTDATED -> "Rebuild the model to use the latest version."
        }

    companion object {

        /**
         * [recorded] is the fingerprint stored when the installed model was built
         * (null for the bundled model or a build from before this existed);
         * [current] is the fingerprint of the training data on disk now.
         */
        fun of(
            modelInstalled: Boolean,
            recorded: DatasetFingerprint.Record?,
            current: DatasetFingerprint.Record,
        ): ModelFreshness = when {
            !modelInstalled -> NONE
            recorded == null -> BUNDLED
            recorded.all == current.all -> CURRENT
            else -> OUTDATED
        }
    }
}
