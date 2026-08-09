package dev.motionkey.inference

import dev.motionkey.inference.LandmarkFormat.CHANNELS
import dev.motionkey.inference.LandmarkFormat.NUM_LANDMARKS
import dev.motionkey.inference.LandmarkFormat.PRESENT_CHANNEL
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The device half of the normalization contract. `trainer/tests/test_data.py`
 * asserts the same properties on the same fixtures — if these two ever
 * disagree, the model is fed something it was not trained on.
 */
class LandmarkNormalizerTest {

    /** A fan of landmarks around [wrist], scaled by [size]: a stand-in hand. */
    private fun frame(
        wristX: Float = 0.5f,
        wristY: Float = 0.5f,
        wristZ: Float = 0f,
        size: Float = 0.2f,
        present: Boolean = true,
    ): FloatArray {
        val out = FloatArray(CHANNELS)
        if (!present) return out
        out[PRESENT_CHANNEL] = 1f
        for (l in 0 until NUM_LANDMARKS) {
            val c = LandmarkFormat.channel(l, 0)
            if (l == 0) {
                out[c] = wristX
                out[c + 1] = wristY
                out[c + 2] = wristZ
                continue
            }
            val angle = 2.0 * Math.PI * l / (NUM_LANDMARKS - 1)
            val radius = size * (0.4f + 0.6f * l / NUM_LANDMARKS)
            out[c] = wristX + radius * cos(angle).toFloat()
            out[c + 1] = wristY + radius * sin(angle).toFloat()
            out[c + 2] = wristZ + 0.2f * radius
        }
        return out
    }

    private fun sequence(vararg frames: FloatArray): FloatArray {
        val out = FloatArray(frames.size * CHANNELS)
        frames.forEachIndexed { i, f -> f.copyInto(out, i * CHANNELS) }
        return out
    }

    private fun normalize(sequence: FloatArray, frames: Int): FloatArray {
        val out = FloatArray(frames * CHANNELS)
        LandmarkNormalizer.normalizeInto(sequence, out, frames)
        return out
    }

    private fun wristX(normalized: FloatArray, frame: Int) =
        normalized[frame * CHANNELS + LandmarkFormat.channel(LandmarkFormat.WRIST, 0)]

    @Test
    fun `is invariant to hand position and distance`() {
        val near = sequence(*Array(6) { frame(0.5f, 0.5f, 0f, size = 0.30f) })
        val far = sequence(*Array(6) { frame(0.2f, 0.8f, 0.1f, size = 0.09f) })
        val a = normalize(near, 6)
        val b = normalize(far, 6)
        for (i in a.indices) {
            assertEquals("channel $i", a[i], b[i], 1e-4f)
        }
    }

    @Test
    fun `puts the reference wrist at the origin at unit scale`() {
        val normalized = normalize(sequence(*Array(4) { frame(size = 0.25f) }), 4)
        // Static hand: every frame's wrist is the reference.
        for (f in 0 until 4) assertEquals(0f, wristX(normalized, f), 1e-5f)
        var maxSpan = 0f
        for (f in 0 until 4) {
            val base = f * CHANNELS
            for (l in 0 until NUM_LANDMARKS) {
                val c = base + LandmarkFormat.channel(l, 0)
                val d = sqrt(
                    normalized[c] * normalized[c] +
                        normalized[c + 1] * normalized[c + 1] +
                        normalized[c + 2] * normalized[c + 2]
                )
                if (d > maxSpan) maxSpan = d
            }
        }
        assertEquals("scaled by mean hand size", 1f, maxSpan, 0.05f)
    }

    @Test
    fun `preserves motion within the sequence`() {
        // Position invariance must not erase the hand's travel: a swipe stays a swipe.
        val frames = 12
        val seq = sequence(
            *Array(frames) { i -> frame(wristX = 0.2f + 0.6f * i / (frames - 1), size = 0.2f) }
        )
        val normalized = normalize(seq, frames)
        for (f in 1 until frames) {
            assertTrue("wrist keeps travelling", wristX(normalized, f) > wristX(normalized, f - 1))
        }
        assertTrue(wristX(normalized, 0) < 0f)
        assertTrue(wristX(normalized, frames - 1) > 0f)
        assertTrue(
            "travel is large in hand-size units",
            wristX(normalized, frames - 1) - wristX(normalized, 0) > 1f,
        )
    }

    @Test
    fun `zeroes frames with no hand and keeps the rest`() {
        val seq = sequence(frame(), frame(present = false), frame())
        val normalized = normalize(seq, 3)
        val absent = CHANNELS
        assertEquals(0f, normalized[absent + PRESENT_CHANNEL], 0f)
        for (c in 1 until CHANNELS) assertEquals(0f, normalized[absent + c], 0f)
        assertEquals(1f, normalized[PRESENT_CHANNEL], 0f)
        // Landmark 10 sits off to one side of the wrist, so it must stay non-zero.
        assertTrue(normalized[LandmarkFormat.channel(10, 0)] != 0f)
    }

    @Test
    fun `a sequence with no hand at all normalizes to zeros`() {
        val normalized = normalize(FloatArray(4 * CHANNELS), 4)
        assertTrue(normalized.all { it == 0f })
    }

    @Test
    fun `does not read or write past the sequence`() {
        val frames = 3
        val seq = FloatArray(frames * CHANNELS + 7) { 99f }
        sequence(frame(), frame(), frame()).copyInto(seq)
        val out = FloatArray(frames * CHANNELS + 7) { 99f }
        LandmarkNormalizer.normalizeInto(seq, out, frames)
        for (i in frames * CHANNELS until out.size) {
            assertEquals("tail untouched at $i", 99f, out[i], 0f)
        }
    }

    /**
     * Shared numeric fixture, mirrored by
     * `test_data.py::test_normalization_pins_shared_fixture`. Landmark l sits at
     * x = 0.1*l + offset, y = 0.2, so hand size is exactly 2.0 and the mean
     * wrist over the two frames is x = 0.2.
     */
    @Test
    fun `pins the shared cross-language fixture`() {
        val frames = 2
        val seq = FloatArray(frames * CHANNELS)
        for ((f, offset) in listOf(0.0f, 0.4f).withIndex()) {
            val base = f * CHANNELS
            seq[base + PRESENT_CHANNEL] = 1f
            for (l in 0 until NUM_LANDMARKS) {
                val c = base + LandmarkFormat.channel(l, 0)
                seq[c] = 0.1f * l + offset
                seq[c + 1] = 0.2f
                seq[c + 2] = 0f
            }
        }
        val normalized = normalize(seq, frames)

        assertEquals(-0.1f, wristX(normalized, 0), 1e-6f)
        assertEquals(0.1f, wristX(normalized, 1), 1e-6f)
        assertEquals(0.9f, normalized[LandmarkFormat.channel(20, 0)], 1e-6f)
        assertEquals(0f, normalized[LandmarkFormat.channel(20, 1)], 1e-6f)
        assertEquals(1.1f, normalized[CHANNELS + LandmarkFormat.channel(20, 0)], 1e-6f)
    }
}
