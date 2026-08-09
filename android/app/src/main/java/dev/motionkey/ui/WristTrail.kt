package dev.motionkey.ui

import dev.motionkey.inference.LandmarkFormat

/**
 * The wrist's recent path, for the motion trail drawn over the preview.
 *
 * A skeleton alone does not tell a user standing across the room whether the
 * phone is *seeing their movement* or just a static hand — the trail does, and
 * it is the movement that this model classifies.
 *
 * Fixed capacity, no allocation on the camera thread: [push] writes into a ring,
 * and [snapshotInto] copies it out in chronological order for the overlay. No
 * Android imports, so `WristTrailTest` covers it on the JVM.
 */
class WristTrail(val capacity: Int = DEFAULT_CAPACITY) {

    private val points = FloatArray(capacity * 2)
    private var head = 0
    private var filled = 0

    /** How many points the trail currently holds. */
    val size: Int get() = filled

    /** Appends this frame's wrist position; a frame with no hand breaks the trail. */
    fun push(frame: FloatArray) {
        if (!LandmarkFormat.isPresent(frame)) {
            clear()
            return
        }
        val wrist = LandmarkFormat.channel(LandmarkFormat.WRIST, 0)
        points[head * 2] = frame[wrist]
        points[head * 2 + 1] = frame[wrist + 1]
        head = (head + 1) % capacity
        if (filled < capacity) filled++
    }

    fun clear() {
        head = 0
        filled = 0
    }

    /**
     * Copies the trail into [out] as x,y pairs oldest → newest, returning the
     * number of points written. [out] must hold `capacity * 2` floats.
     */
    fun snapshotInto(out: FloatArray): Int {
        require(out.size >= filled * 2) { "output too small: ${out.size} < ${filled * 2}" }
        val oldest = if (filled < capacity) 0 else head
        for (i in 0 until filled) {
            val src = ((oldest + i) % capacity) * 2
            out[i * 2] = points[src]
            out[i * 2 + 1] = points[src + 1]
        }
        return filled
    }

    /** Convenience for Compose: a right-sized copy, oldest → newest. */
    fun toFloatArray(): FloatArray {
        val out = FloatArray(filled * 2)
        snapshotInto(out)
        return out
    }

    companion object {
        /** ~1.5 s of trail at the rates a Pixel actually delivers. */
        const val DEFAULT_CAPACITY = 20
    }
}
