package dev.motionkey.inference

/**
 * Fixed-size ring buffer of landmark frames backing the sliding inference
 * sequence, resampled onto a fixed-rate grid.
 *
 * The camera does not deliver frames at a constant rate — MediaPipe detection
 * time varies and CameraX drops frames under load — but the model was trained
 * on a uniform [periodMs] grid, so [add] repeats the latest frame into every
 * grid slot that has elapsed. That is the device-side equivalent of the
 * trainer's `resample`.
 *
 * Allocation-free after construction: [snapshotInto] copies the sequence in
 * chronological order into a caller-owned array.
 */
class SequenceBuffer(val frames: Int, val channels: Int, val periodMs: Long) {

    private val data = FloatArray(frames * channels)
    private var head = 0 // next row to write
    private var filled = 0
    private var nextSlotMs = UNSET

    val isFull: Boolean get() = filled == frames

    /** How full the window is, 0..1 — drives the "collecting movement" indicator. */
    val fillRatio: Float get() = filled.toFloat() / frames

    /**
     * Places [frame] on the grid at [timestampMs] (monotonic, milliseconds) and
     * returns how many grid slots it filled — 0 when the next slot is not due
     * yet. A backwards clock or a gap longer than the whole sequence restarts
     * the grid, so a stall can never leave a half-stale sequence in place.
     */
    fun add(frame: FloatArray, timestampMs: Long): Int {
        require(frame.size >= channels) { "frame too small: ${frame.size} < $channels" }
        val stalled = nextSlotMs != UNSET &&
            (timestampMs < nextSlotMs - periodMs || timestampMs - nextSlotMs > frames * periodMs)
        if (nextSlotMs == UNSET || stalled) {
            reset()
            nextSlotMs = timestampMs
        }
        var pushed = 0
        while (timestampMs >= nextSlotMs && pushed < frames) {
            frame.copyInto(data, head * channels, 0, channels)
            head = (head + 1) % frames
            if (filled < frames) filled++
            nextSlotMs += periodMs
            pushed++
        }
        return pushed
    }

    /** Copies the sequence (oldest → newest) into [out], sized frames*channels. */
    fun snapshotInto(out: FloatArray) {
        check(isFull) { "sequence not full yet" }
        require(out.size >= data.size) { "output too small: ${out.size} < ${data.size}" }
        val tailRows = frames - head
        data.copyInto(out, 0, head * channels, frames * channels)
        data.copyInto(out, tailRows * channels, 0, head * channels)
    }

    fun reset() {
        head = 0
        filled = 0
        nextSlotMs = UNSET
    }

    private companion object {
        const val UNSET = Long.MIN_VALUE
    }
}
