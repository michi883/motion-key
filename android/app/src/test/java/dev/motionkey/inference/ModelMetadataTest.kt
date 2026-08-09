package dev.motionkey.inference

import dev.motionkey.actions.CreatorAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The device end of the "custom names survive" contract: whatever the user
 * called their gestures, and whatever actions they bound, must come back out of
 * labels.json intact and drive the right dispatch.
 *
 * `trainer/tests/test_pipeline.py` proves the same metadata comes out of a real
 * training run; these fixtures are that file's output shape.
 */
class ModelMetadataTest {

    private fun labelsJson(
        classes: String,
        format: String = ModelMetadata.FORMAT,
        channels: Int = LandmarkFormat.CHANNELS,
    ): String {
        val zeros = List(channels) { "0.0" }.joinToString(",")
        val ones = List(channels) { "1.0" }.joinToString(",")
        return """
            {
              "format": "$format",
              "classes": [$classes],
              "fps": 15,
              "sequence_frames": 24,
              "stride_frames": 5,
              "channels": $channels,
              "mean": [$zeros],
              "std": [$ones]
            }
        """.trimIndent()
    }

    private fun classEntry(index: Int, name: String, display: String, action: String?) =
        """{"index": $index, "name": "$name", "display_name": "$display", """ +
            """"action": ${if (action == null) "null" else "\"$action\""}}"""

    private val noCommand = classEntry(0, "_background", "No command", null)

    @Test
    fun `arbitrary gesture names and actions survive parsing`() {
        val meta = ModelMetadata.parse(
            labelsJson(
                listOf(
                    noCommand,
                    classEntry(1, "banana_twist", "Banana twist 🍌", "TOGGLE_RECORDING"),
                    classEntry(2, "zzz_secret_sign", "zzz SECRET sign", "TELEPROMPTER_NEXT"),
                    classEntry(3, "q", "Q", "TELEPROMPTER_NEXT"),
                ).joinToString(",")
            )
        )
        assertEquals(4, meta.classes.size)
        assertEquals(
            listOf("_background", "banana_twist", "zzz_secret_sign", "q"),
            meta.labels,
        )
        assertEquals("Banana twist 🍌", meta.displayNameOf(1))
        assertEquals("zzz SECRET sign", meta.displayNameOf(2))
        assertEquals("Q", meta.displayNameOf(3))
        assertEquals("TOGGLE_RECORDING", meta.actionOf(1))
        assertEquals("TELEPROMPTER_NEXT", meta.actionOf(2))
        assertEquals("TELEPROMPTER_NEXT", meta.actionOf(3))
    }

    @Test
    fun `every action id maps to something the app can perform`() {
        val classes = CreatorAction.entries.mapIndexed { i, action ->
            classEntry(i + 1, "g${i + 1}", "Gesture ${i + 1}", action.id)
        }
        val meta = ModelMetadata.parse(labelsJson((listOf(noCommand) + classes).joinToString(",")))
        for ((i, action) in CreatorAction.entries.withIndex()) {
            assertEquals(action, CreatorAction.fromId(meta.actionOf(i + 1)))
        }
    }

    @Test
    fun `class index is what identifies a gesture, not its name`() {
        val meta = ModelMetadata.parse(
            labelsJson(
                listOf(
                    noCommand,
                    classEntry(1, "aaa", "First", "RESTART_TAKE"),
                    classEntry(2, "bbb", "Second", "TELEPROMPTER_NEXT"),
                ).joinToString(",")
            )
        )
        assertEquals("First", meta.classAt(1)?.displayName)
        assertEquals("Second", meta.classAt(2)?.displayName)
        assertNull(meta.classAt(3))
        assertTrue(meta.classAt(0)!!.isNoCommand)
        assertTrue(!meta.classAt(1)!!.isNoCommand)
    }

    @Test
    fun `no-command class carries no action`() {
        val meta = ModelMetadata.parse(
            labelsJson("$noCommand,${classEntry(1, "x", "X", "RESTART_TAKE")}")
        )
        assertNull(meta.actionOf(0))
        assertEquals("No command", meta.displayNameOf(0))
    }

    @Test
    fun `an unknown action id degrades instead of crashing`() {
        val meta = ModelMetadata.parse(
            labelsJson("$noCommand,${classEntry(1, "x", "X", "FUTURE_ACTION")}")
        )
        // The id survives the round trip — the trainer and the server never
        // interpret it, so a build that does not know it must not lose it.
        assertEquals("FUTURE_ACTION", meta.actionOf(1))
        assertNull(CreatorAction.fromId(meta.actionOf(1)))
        // But what the *user* is shown is the one sentence that helps, not the
        // raw id: an internal string on screen reads as a fault they caused.
        assertEquals(CreatorAction.UNAVAILABLE, CreatorAction.labelFor(meta.actionOf(1)))
    }

    @Test
    fun `falls back to the machine name when there is no display name`() {
        val meta = ModelMetadata.parse(
            labelsJson("""$noCommand,{"index": 1, "name": "raw_name", "action": "RESTART_TAKE"}""")
        )
        assertEquals("raw_name", meta.displayNameOf(1))
    }

    @Test
    fun `preprocessing parameters come along`() {
        val meta = ModelMetadata.parse(labelsJson(noCommand))
        assertEquals(15, meta.fps)
        assertEquals(24, meta.sequenceFrames)
        assertEquals(5, meta.strideFrames)
        assertEquals(LandmarkFormat.CHANNELS, meta.channels)
        assertEquals(LandmarkFormat.CHANNELS, meta.mean.size)
        assertEquals(LandmarkFormat.CHANNELS, meta.std.size)
    }

    @Test
    fun `rejects a model from an older format`() {
        val error = runCatching {
            ModelMetadata.parse(labelsJson(noCommand, format = "landmarks_v1"))
        }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("landmarks_v1"))
        assertTrue(error.message!!.contains(ModelMetadata.FORMAT))
    }

    @Test
    fun `rejects a channel count the app cannot produce`() {
        val error = runCatching {
            ModelMetadata.parse(labelsJson(noCommand, channels = 6))
        }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("6 channels"))
    }

    @Test
    fun `rejects a class table whose indices do not line up with the outputs`() {
        val error = runCatching {
            ModelMetadata.parse(
                labelsJson("$noCommand,${classEntry(2, "gap", "Gap", "RESTART_TAKE")}")
            )
        }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("index 2"))
    }

    @Test
    fun `rejects a model whose class 0 is not the no-command class`() {
        val error = runCatching {
            ModelMetadata.parse(labelsJson(classEntry(0, "wave", "Wave", "RESTART_TAKE")))
        }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("_background"))
    }
}
