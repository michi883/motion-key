package dev.motionkey.inference

import org.json.JSONObject

/** What one output neuron of the personalized model means. */
data class GestureClass(
    val index: Int,
    val name: String,
    val displayName: String,
    val action: String?,
) {
    val isNoCommand: Boolean get() = index == ModelMetadata.NO_COMMAND_INDEX
}

/**
 * Everything in labels.json: how to preprocess a sequence, and what each class
 * means.
 *
 * The class table is why the app needs no gesture vocabulary of its own. The
 * user's names and their chosen actions are written by the trainer
 * (`data.save_metadata`) and read back here, so a model trained on gestures
 * this build has never heard of still displays the right name and fires the
 * right action.
 *
 * Parsing is separated from [GestureClassifier] so it can be tested on the JVM
 * without a LiteRT interpreter.
 */
class ModelMetadata(
    val classes: List<GestureClass>,
    val fps: Int,
    val sequenceFrames: Int,
    val strideFrames: Int,
    val channels: Int,
    val mean: FloatArray,
    val std: FloatArray,
) {

    val labels: List<String> get() = classes.map { it.name }

    fun classAt(index: Int): GestureClass? = classes.getOrNull(index)

    /** The user's own name for a class, for display. */
    fun displayNameOf(index: Int): String = classAt(index)?.displayName ?: "class $index"

    /**
     * The class's *wire* name — the slug the model trained under.
     *
     * Diagnostics only, and deliberately not the display name: a
     * [RecognitionTrace] is diffed against the trainer's own per-window output,
     * and the trainer only ever knows a class by its directory name. A rename
     * would otherwise make two records of the same window look like a
     * disagreement.
     */
    fun wireNameOf(index: Int): String = classAt(index)?.name ?: "class_$index"

    /** The action id a class should fire, or null for the no-command class. */
    fun actionOf(index: Int): String? = classAt(index)?.action

    companion object {
        /** Bumped when the contract changes, so an old model fails loudly. */
        const val FORMAT = "landmarks_v2"
        const val NO_COMMAND_INDEX = 0
        const val NO_COMMAND_NAME = "_background"

        fun parse(json: String): ModelMetadata {
            val root = JSONObject(json)
            val format = root.optString("format")
            require(format == FORMAT) {
                "labels.json is format '$format', this build needs '$FORMAT'. " +
                    "Retrain with the current trainer and fetch the model again."
            }
            val array = root.getJSONArray("classes")
            val classes = (0 until array.length()).map { i ->
                val entry = array.getJSONObject(i)
                val name = entry.getString("name")
                // optString turns a JSON null into the string "null", and the
                // no-command class is written with a null action.
                fun text(key: String): String? =
                    if (entry.isNull(key)) null else entry.optString(key).ifBlank { null }
                GestureClass(
                    index = entry.optInt("index", i),
                    name = name,
                    displayName = text("display_name") ?: name,
                    action = text("action"),
                )
            }
            require(classes.isNotEmpty()) { "labels.json has no classes" }
            classes.forEachIndexed { i, c ->
                require(c.index == i) { "class ${c.name} has index ${c.index}, expected $i" }
            }
            require(classes[NO_COMMAND_INDEX].name == NO_COMMAND_NAME) {
                "class 0 must be $NO_COMMAND_NAME, got ${classes[NO_COMMAND_INDEX].name}"
            }

            val channels = root.optInt("channels", LandmarkFormat.CHANNELS)
            require(channels == LandmarkFormat.CHANNELS) {
                "model expects $channels channels per frame, app produces ${LandmarkFormat.CHANNELS}"
            }
            val mean = root.getJSONArray("mean").let { a ->
                FloatArray(a.length()) { a.getDouble(it).toFloat() }
            }
            val std = root.getJSONArray("std").let { a ->
                FloatArray(a.length()) { a.getDouble(it).toFloat() }
            }
            require(mean.size == channels && std.size == channels) {
                "labels.json mean/std do not match $channels channels"
            }
            return ModelMetadata(
                classes = classes,
                fps = root.getInt("fps"),
                sequenceFrames = root.getInt("sequence_frames"),
                strideFrames = root.getInt("stride_frames"),
                channels = channels,
                mean = mean,
                std = std,
            )
        }
    }
}
