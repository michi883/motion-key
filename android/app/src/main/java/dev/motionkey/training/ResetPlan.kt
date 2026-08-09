package dev.motionkey.training

/**
 * One thing a reset will remove. [present] is false when there is nothing of
 * this kind to remove, so the confirmation can still list it — greyed out —
 * rather than quietly leaving it off and making the list look different every
 * time.
 */
data class ResetItem(val label: String, val detail: String, val present: Boolean)

/**
 * A reset, described before it happens.
 *
 * Starting over was the one thing the app had no way to do: a user who created
 * the wrong gestures, or recorded a set of examples they were not happy with,
 * had to uninstall. And a destructive action that does not say what it destroys
 * is worse than no action at all — especially here, where "reset" plausibly
 * means any of five different things (the gestures, the recordings, the model,
 * the metadata, the server's copy).
 *
 * So every reset is a [ResetPlan]: a title, a confirm label, and the exact list
 * of what goes. The Activity performs it; this decides what it says.
 *
 * Pure Kotlin so `ResetPlanTest` pins the wording and the counts.
 */
data class ResetPlan(
    val title: String,
    val body: String,
    val confirmLabel: String,
    val items: List<ResetItem>,
) {
    /** True when the plan would not actually remove anything. */
    val empty: Boolean get() = items.none { it.present }

    /** Only the things that really will be removed. */
    val removed: List<ResetItem> get() = items.filter { it.present }

    companion object {

        /**
         * The full reset, back to a first-launch app.
         *
         * All five kinds are always listed. "Local metadata" and "server session"
         * are on the list because they are the two the user cannot see and would
         * otherwise have to trust us about — the server session in particular is
         * the reason there is no separate "reset server data" step any more.
         */
        fun everything(
            gestures: Int,
            examples: Int,
            captures: Int,
            modelInstalled: Boolean,
            hasFingerprint: Boolean,
            serverSession: String?,
        ): ResetPlan = ResetPlan(
            title = "Reset MotionKey?",
            // Everything the user would miss, in one sentence. The captures get
            // their own clause because they are the only thing here that has
            // value outside MotionKey — losing a model is an inconvenience,
            // losing a photo you took is a loss.
            body = buildString {
                append("This removes your gestures, examples, model and local settings.")
                when {
                    captures == 1 -> append(" The 1 photo or video you captured goes too.")
                    captures > 1 -> append(" The $captures photos and videos you captured go too.")
                }
            },
            confirmLabel = "Reset everything",
            items = listOf(
                ResetItem(
                    label = "Custom gestures",
                    detail = if (gestures > 0) {
                        "$gestures gesture${plural(gestures)} and the actions they fire"
                    } else {
                        "none created"
                    },
                    present = gestures > 0,
                ),
                ResetItem(
                    label = "Recorded examples",
                    detail = if (examples > 0) {
                        "$examples recording${plural(examples)}, including everyday movements"
                    } else {
                        "none recorded"
                    },
                    present = examples > 0,
                ),
                // The user's own photos and videos. These are the only thing a
                // reset destroys that the user might have wanted for its own
                // sake rather than as MotionKey state, so it is named plainly
                // and counted.
                ResetItem(
                    label = "Captured photos and videos",
                    detail = if (captures > 0) {
                        "$captures capture${plural(captures)} your gestures took"
                    } else {
                        "none captured"
                    },
                    present = captures > 0,
                ),
                ResetItem(
                    label = "Installed model",
                    detail = if (modelInstalled) {
                        "the model recognition is running"
                    } else {
                        "none installed"
                    },
                    present = modelInstalled,
                ),
                ResetItem(
                    label = "Local metadata",
                    detail = if (hasFingerprint) {
                        "class table and the record of what the model was trained on"
                    } else {
                        "nothing stored"
                    },
                    present = hasFingerprint || modelInstalled,
                ),
                ResetItem(
                    label = "Server training session",
                    detail = serverSession?.let { "dataset $it on the training server" }
                        ?: "no session open",
                    present = serverSession != null,
                ),
            ),
        )

        /**
         * Replace one gesture's examples, keeping the gesture itself.
         *
         * The name and the action survive — that is what makes this "re-record"
         * rather than "delete and start again", and it is why the confirmation
         * spells out what stays as well as what goes.
         */
        fun reRecord(displayName: String, action: String, examples: Int): ResetPlan = ResetPlan(
            title = "Re-record “$displayName”?",
            body = if (examples > 0) {
                "This replaces its $examples example${plural(examples)}. " +
                    "The name and the action stay the same."
            } else {
                "You will record a fresh set now. " +
                    "The name and the action stay the same."
            },
            confirmLabel = "Re-record",
            items = listOf(
                ResetItem(
                    label = "Recorded examples",
                    detail = if (examples > 0) {
                        "$examples recording${plural(examples)} replaced"
                    } else {
                        "none recorded yet"
                    },
                    present = examples > 0,
                ),
                ResetItem(
                    label = "Kept: name and action",
                    detail = "“$displayName” keeps firing $action",
                    present = false,
                ),
            ),
        )

        /**
         * Delete a gesture outright.
         *
         * Three different things go, and the old "Delete" button next to "Edit"
         * and "Clear examples" said none of them: the gesture, every example
         * recorded for it, and the shortcut it was bound to.
         */
        fun gesture(displayName: String, action: String, examples: Int): ResetPlan = ResetPlan(
            title = "Delete “$displayName”?",
            body = "This removes the gesture and its examples.",
            confirmLabel = "Delete gesture",
            items = listOf(
                ResetItem(
                    label = "The gesture",
                    detail = "“$displayName” is removed from your list",
                    present = true,
                ),
                ResetItem(
                    label = "Recorded examples",
                    detail = if (examples > 0) {
                        "$examples recording${plural(examples)}"
                    } else {
                        "none recorded"
                    },
                    present = examples > 0,
                ),
                ResetItem(
                    label = "Action mapping",
                    detail = "nothing will fire $action any more",
                    present = true,
                ),
            ),
        )

        /** Remove the installed model, leaving the dataset alone. */
        fun model(modelInstalled: Boolean, hasFingerprint: Boolean): ResetPlan = ResetPlan(
            title = "Remove the installed model?",
            body = "Your gestures and examples stay. Recognition stops until you build again.",
            confirmLabel = "Remove model",
            items = listOf(
                ResetItem(
                    label = "Installed model",
                    detail = if (modelInstalled) "model and class table" else "none installed",
                    present = modelInstalled,
                ),
                ResetItem(
                    label = "Local metadata",
                    detail = if (hasFingerprint) {
                        "the record of what it was trained on"
                    } else {
                        "nothing stored"
                    },
                    present = hasFingerprint,
                ),
            ),
        )

        private fun plural(n: Int) = if (n == 1) "" else "s"
    }
}
