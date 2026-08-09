package dev.motionkey.inference

/**
 * Rolling latency percentiles over the last [capacity] measurements.
 *
 * Used to report the *end-to-end* on-device pipeline cost (camera frame →
 * MediaPipe landmarks → LiteRT classification), which is the number that
 * matters to a user and the one benchmarks/run_device_pipeline.sh scrapes.
 * Allocation-free per sample; sorting only happens when a percentile is read.
 */
class LatencyTracker(private val capacity: Int = 120) {

    private val samples = DoubleArray(capacity)
    private val sorted = DoubleArray(capacity)
    private var head = 0
    private var size = 0
    private var total = 0L

    /** Total samples ever recorded (not just the ones still in the window). */
    val count: Long get() = total

    fun add(millis: Double) {
        samples[head] = millis
        head = (head + 1) % capacity
        if (size < capacity) size++
        total++
    }

    /** Percentile in 0..1 over the current window, or 0.0 when empty. */
    fun percentile(p: Double): Double {
        if (size == 0) return 0.0
        samples.copyInto(sorted, 0, 0, size)
        java.util.Arrays.sort(sorted, 0, size)
        val index = ((size - 1) * p).toInt().coerceIn(0, size - 1)
        return sorted[index]
    }

    fun reset() {
        head = 0
        size = 0
        total = 0
    }
}
