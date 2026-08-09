package dev.motionkey.gestures

import dev.motionkey.actions.CreatorAction
import java.io.File

/**
 * The user's gesture slots: create up to [MAX_SLOTS], name them anything, assign
 * each an action, and change either whenever they like.
 *
 * There is no built-in gesture vocabulary anywhere in MotionKey — this registry
 * is the only place gesture names come from, and it is the user who fills it.
 * The no-command class ([BACKGROUND_NAME]) is system-managed: it is recorded
 * like a gesture but is never a slot and never counts against the limit.
 *
 * ## This file is the source of truth for names and actions
 *
 * `labels.json` records what the mapping was when the model was trained. This
 * records what it is *now*, and recognition resolves through
 * `GestureBindings`, which reads here first. That split is what makes changing a
 * gesture's action a local edit that applies to the next gesture, instead of a
 * reason to retrain a classifier that has never seen an action id.
 *
 * [GestureSlot.name] is assigned once, at creation, and never changes again —
 * see the note on [GestureSlot]. [update] deliberately cannot change it.
 *
 * Persisted as a small JSON file so slots survive a restart. Pure Kotlin (the
 * JSON is written by hand, no Android dependency) so `GestureRegistryTest`
 * covers the validation rules on the JVM.
 */
class GestureRegistry(private val file: File) {

    private val slots = mutableListOf<GestureSlot>()

    /**
     * Why the saved slots could not be read, or null when they were read fine.
     *
     * Loading is deliberately tolerant, but a failure has to be *visible*: this
     * class once threw on every single launch (Android's ICU regex engine rejects
     * an unescaped `}` that the JVM accepts), the `runCatching` swallowed it, and
     * the only symptom was that every gesture the user created disappeared when
     * they reopened the app. The UI shows this string.
     */
    var loadError: String? = null
        private set

    init {
        load()
    }

    /** Current slots, in creation order. */
    fun slots(): List<GestureSlot> = slots.toList()

    fun isFull(): Boolean = slots.size >= MAX_SLOTS

    fun find(name: String): GestureSlot? = slots.firstOrNull { it.name == name }

    /**
     * Checks a display name for the slot at [replacing] (null when adding).
     *
     * Uniqueness is checked on the **display name**, not the internal one: the
     * internal name is frozen at creation and invisible, so rejecting "Fist"
     * because a slot the user has since renamed to "Wave" still stores itself
     * under `fist` would be a rejection with no explanation on screen. [nameFor]
     * handles that collision silently instead.
     */
    fun validate(displayName: String, replacing: String? = null): Result<String> {
        val trimmed = displayName.trim()
        if (trimmed.isEmpty()) return Result.failure(NameErrorException(NameError.Empty))
        if (replacing == null && isFull()) {
            return Result.failure(NameErrorException(NameError.TooMany))
        }
        val slug = slugify(trimmed)
        if (slug.isEmpty() || !SLUG.matches(slug)) {
            return Result.failure(NameErrorException(NameError.Unusable))
        }
        if (slug in RESERVED || trimmed.lowercase() in RESERVED_DISPLAY) {
            return Result.failure(NameErrorException(NameError.Reserved))
        }
        // Compared through slugify, so it catches the names a *human* would call
        // the same: "Wave hello" and "wave  HELLO" differ as strings and are the
        // same gesture to anyone reading the list. Comparing the display names
        // directly let that pair through.
        val clash = slots.any { it.name != replacing && slugify(it.displayName) == slug }
        if (clash) return Result.failure(NameErrorException(NameError.Duplicate))
        return Result.success(slug)
    }

    /** Adds a slot. Returns the new slot or the [NameError] that blocked it. */
    fun add(
        displayName: String,
        action: CreatorAction,
        haptics: Boolean = true,
        sound: Boolean = true,
        photoCountdown: Boolean = true,
    ): Result<GestureSlot> = validate(displayName).map { slug ->
        GestureSlot(
            name = nameFor(slug),
            displayName = displayName.trim(),
            action = action,
            haptics = haptics,
            sound = sound,
            photoCountdown = photoCountdown,
        ).also {
            slots.add(it)
            save()
        }
    }

    /**
     * Changes a slot's presentation: what it is called, what it fires, and how it
     * announces itself. **The stored name and the recordings are untouched**, so
     * this never invalidates the model — see [GestureSlot].
     */
    fun update(
        current: String,
        displayName: String,
        action: CreatorAction,
        haptics: Boolean = true,
        sound: Boolean = true,
        photoCountdown: Boolean = true,
    ): Result<GestureSlot> {
        val index = slots.indexOfFirst { it.name == current }
        if (index < 0) return Result.failure(IllegalArgumentException("no slot named $current"))
        return validate(displayName, replacing = current).map {
            // `current`, not the slug of the new display name: the class name a
            // model was trained under, and the directory the recordings sit in,
            // must survive a rename.
            //
            // The new action id replaces whatever was stored, which is how a slot
            // whose action was removed gets repaired: picking one here is the
            // whole fix, and it takes effect on the next recognized gesture with
            // nothing rebuilt.
            GestureSlot(
                name = current,
                displayName = displayName.trim(),
                action = action,
                haptics = haptics,
                sound = sound,
                photoCountdown = photoCountdown,
            ).also {
                slots[index] = it
                save()
            }
        }
    }

    fun remove(name: String): Boolean {
        val removed = slots.removeAll { it.name == name }
        if (removed) save()
        return removed
    }

    /** Forgets every slot — the gesture half of "Reset everything". */
    fun clear() {
        slots.clear()
        loadError = null
        file.delete()
    }

    /**
     * A stored name no live slot is using.
     *
     * Only reachable when a user renames a gesture and then creates a new one
     * with the old word: the display names are distinct, but both slugify the
     * same. The suffix is invisible — it is a directory name — and the
     * alternative is refusing a name that is not on screen anywhere.
     */
    private fun nameFor(slug: String): String {
        if (slots.none { it.name == slug }) return slug
        var n = 2
        while (slots.any { it.name == "${slug}_$n" }) n++
        return "${slug}_$n"
    }

    private fun load() {
        slots.clear()
        loadError = null
        if (!file.exists()) return
        // Deliberately tolerant: a corrupt registry costs the user their slot
        // names, and crashing on launch would cost them the app. But it is *not*
        // silent — see [loadError]. This swallowed a total parse failure for one
        // release, and "every gesture you created is gone" looked like the app
        // simply not saving anything.
        runCatching {
            val text = file.readText()
            for (entry in objects(text)) {
                val name = entry["name"] ?: continue
                val display = entry["display_name"] ?: name
                // An action this build dropped leaves the slot bound to *nothing*,
                // holding on to the id it was saved with.
                //
                // This used to fall back to "Take a photo". That is the one
                // outcome worse than doing nothing: the gesture kept firing, but
                // a different shortcut, and no screen anywhere said so — a user
                // who had mapped a gesture to "Mark a highlight" would find it
                // silently taking photos after an update. Now the slot reports
                // itself as needing a new action and fires none until it has one.
                val storedAction = entry["action"]
                if (slots.size < MAX_SLOTS && slots.none { it.name == name }) {
                    slots.add(
                        GestureSlot(
                            name = name,
                            displayName = display,
                            action = CreatorAction.fromId(storedAction),
                            storedActionId = storedAction,
                            haptics = entry["haptics"] != "false",
                            sound = entry["sound"] != "false",
                            // Absent in registries written before the countdown
                            // existed, and those slots should get the default
                            // rather than the off state — hence != "false"
                            // rather than == "true".
                            photoCountdown = entry["photo_countdown"] != "false",
                        )
                    )
                }
            }
        }.onFailure { failure ->
            loadError = failure.message ?: failure::class.java.simpleName
        }
    }

    private fun save() {
        file.parentFile?.mkdirs()
        val body = slots.joinToString(",\n") { slot ->
            // The stored id verbatim, so a slot whose action was removed still
            // knows which one to name after a restart — and an unrelated edit
            // (a rename, a haptic toggle) cannot quietly overwrite it.
            """  {"name": ${quote(slot.name)}, "display_name": ${quote(slot.displayName)}, """ +
                """"action": ${quote(slot.storedActionId ?: CreatorAction.UNMAPPED_ID)}, """ +
                """"haptics": ${quote(slot.haptics.toString())}, """ +
                """"sound": ${quote(slot.sound.toString())}, """ +
                """"photo_countdown": ${quote(slot.photoCountdown.toString())}}"""
        }
        file.writeText("[\n$body\n]\n")
    }

    private class NameErrorException(val error: NameError) : Exception(error.toString())

    companion object {
        const val MAX_SLOTS = 3
        const val BACKGROUND_NAME = "_background"

        /**
         * What the user sees for the system-managed class. [BACKGROUND_NAME] is
         * the wire name and never appears in the interface: users were told "No
         * command" and had no idea what to record, so the class is presented as
         * the everyday movements that must *not* fire an action. Mirrors
         * `BACKGROUND_DISPLAY_NAME` in data.py, which writes it into labels.json.
         */
        const val BACKGROUND_DISPLAY_NAME = "Everyday movements"

        /** Mirrors `RESERVED_NAMES` in trainer/motionkey_trainer/data.py. */
        private val RESERVED = setOf(
            BACKGROUND_NAME, "background", "no_command", "nocommand", "none", "unmapped",
            "everyday_movements", "everydaymovements",
        )
        private val RESERVED_DISPLAY = setOf(
            "no command", "no-command", "none", "background", "everyday movements",
        )
        private val SLUG = Regex("^[a-z0-9][a-z0-9_]{0,39}$")

        /**
         * "Wave hello!" → "wave_hello". Users type a label; the pipeline needs a
         * directory name. Must agree with `GESTURE_NAME_RE` in data.py.
         *
         * Only ever applied to a *new* slot's first name: after that the result
         * is frozen on the slot and this is not consulted again.
         */
        fun slugify(displayName: String): String = displayName
            .trim()
            .lowercase()
            // ASCII only: `isLetterOrDigit` would keep "ü", which the trainer's
            // name pattern rejects.
            .map { if (it in 'a'..'z' || it in '0'..'9') it else '_' }
            .joinToString("")
            .trim('_')
            .replace(Regex("_+"), "_")
            .take(40)
            .trimEnd('_')

        /** The [NameError] behind a failed [validate]/[add]/[update], if any. */
        fun errorOf(throwable: Throwable): NameError? =
            (throwable as? NameErrorException)?.error

        private fun quote(value: String): String =
            "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

        /**
         * Minimal reader for the flat `[{"k": "v", ...}, ...]` this class writes.
         * `org.json` is stubbed in JVM unit tests, and the format is ours, so a
         * dozen lines here buys testability without a dependency.
         *
         * **Both braces are escaped.** Android's regex engine is ICU, not the
         * JVM's, and ICU rejects a bare `}` as a literal — so `\{[^}]*}` compiles
         * happily in a unit test and throws `PatternSyntaxException` on every
         * phone. That is what silently wiped the user's slots on restart, and it
         * is why `GestureRegistryDeviceTest` round-trips this on a real device.
         */
        private fun objects(text: String): List<Map<String, String>> =
            Regex("\\{[^}]*\\}").findAll(text).map { match ->
                Regex("\"((?:[^\"\\\\]|\\\\.)*)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
                    .findAll(match.value)
                    .associate { pair ->
                        unquote(pair.groupValues[1]) to unquote(pair.groupValues[2])
                    }
            }.toList()

        private fun unquote(value: String): String =
            value.replace("\\\"", "\"").replace("\\\\", "\\")
    }
}
