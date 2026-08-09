package dev.motionkey.inference

import dev.motionkey.inference.LandmarkFormat.CHANNELS
import dev.motionkey.inference.LandmarkFormat.NUM_COORDS
import dev.motionkey.inference.LandmarkFormat.NUM_LANDMARKS
import dev.motionkey.inference.LandmarkFormat.PRESENT_CHANNEL
import dev.motionkey.inference.LandmarkFormat.WRIST
import kotlin.math.sqrt

/**
 * Makes a landmark sequence invariant to where the hand is, how far away it is,
 * and how the shot is framed.
 *
 * This is the exact counterpart of `data.normalize_sequence` in the trainer —
 * if one changes, both change, or the model sees different inputs than it was
 * trained on. `LandmarkNormalizerTest` pins the numbers both sides must produce.
 *
 * The reference position and hand size are computed over the *whole sequence*,
 * not per frame. Normalizing each frame by its own wrist would delete the
 * hand's motion, flattening a swipe into a constant sequence.
 *
 * Allocation-free: the caller owns both buffers.
 */
object LandmarkNormalizer {

    private const val EPS = 1e-6f

    init {
        // The loops below unroll x/y/z explicitly.
        check(NUM_COORDS == 3) { "LandmarkNormalizer assumes 3 coordinates per landmark" }
    }

    /**
     * Normalizes [frames] frames of [sequence] (frame-major, [CHANNELS] each)
     * into [out]. Absent frames stay zero; a sequence with no hand at all
     * normalizes to all zeros.
     */
    fun normalizeInto(sequence: FloatArray, out: FloatArray, frames: Int) {
        val size = frames * CHANNELS
        require(sequence.size >= size) { "sequence too small: ${sequence.size} < $size" }
        require(out.size >= size) { "output too small: ${out.size} < $size" }

        var present = 0
        var refX = 0f
        var refY = 0f
        var refZ = 0f
        for (f in 0 until frames) {
            val base = f * CHANNELS
            if (sequence[base + PRESENT_CHANNEL] < 0.5f) continue
            present++
            val wrist = base + LandmarkFormat.channel(WRIST, 0)
            refX += sequence[wrist]
            refY += sequence[wrist + 1]
            refZ += sequence[wrist + 2]
        }
        if (present == 0) {
            out.fill(0f, 0, size)
            return
        }
        refX /= present
        refY /= present
        refZ /= present

        // Hand size: mean over present frames of the farthest landmark from
        // *that frame's* wrist. Independent of where the hand travels.
        var spanSum = 0f
        for (f in 0 until frames) {
            val base = f * CHANNELS
            if (sequence[base + PRESENT_CHANNEL] < 0.5f) continue
            val wrist = base + LandmarkFormat.channel(WRIST, 0)
            val wx = sequence[wrist]
            val wy = sequence[wrist + 1]
            val wz = sequence[wrist + 2]
            var maxSq = 0f
            for (l in 0 until NUM_LANDMARKS) {
                val c = base + LandmarkFormat.channel(l, 0)
                val dx = sequence[c] - wx
                val dy = sequence[c + 1] - wy
                val dz = sequence[c + 2] - wz
                val sq = dx * dx + dy * dy + dz * dz
                if (sq > maxSq) maxSq = sq
            }
            spanSum += sqrt(maxSq)
        }
        val scale = (spanSum / present).let { if (it < EPS) 1f else it }

        for (f in 0 until frames) {
            val base = f * CHANNELS
            val isPresent = sequence[base + PRESENT_CHANNEL] >= 0.5f
            out[base + PRESENT_CHANNEL] = if (isPresent) 1f else 0f
            if (!isPresent) {
                out.fill(0f, base + 1, base + CHANNELS)
                continue
            }
            for (l in 0 until NUM_LANDMARKS) {
                val c = base + LandmarkFormat.channel(l, 0)
                out[c] = (sequence[c] - refX) / scale
                out[c + 1] = (sequence[c + 1] - refY) / scale
                out[c + 2] = (sequence[c + 2] - refZ) / scale
            }
        }
    }
}
