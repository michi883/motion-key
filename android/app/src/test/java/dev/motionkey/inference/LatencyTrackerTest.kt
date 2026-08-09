package dev.motionkey.inference

import org.junit.Assert.assertEquals
import org.junit.Test

class LatencyTrackerTest {

    @Test
    fun `empty tracker reports zero`() {
        assertEquals(0.0, LatencyTracker().percentile(0.5), 0.0)
        assertEquals(0L, LatencyTracker().count)
    }

    @Test
    fun `percentiles come from the sorted window`() {
        val tracker = LatencyTracker(capacity = 100)
        for (i in 1..100) tracker.add(i.toDouble())
        assertEquals(50.0, tracker.percentile(0.50), 1.0)
        assertEquals(95.0, tracker.percentile(0.95), 1.0)
        assertEquals(100.0, tracker.percentile(1.0), 0.0)
        assertEquals(100L, tracker.count)
    }

    @Test
    fun `window keeps only the most recent samples`() {
        val tracker = LatencyTracker(capacity = 4)
        for (i in 1..10) tracker.add(i.toDouble())
        // Old outliers age out, so a slow start does not skew a long session.
        assertEquals(7.0, tracker.percentile(0.0), 0.0)
        assertEquals(10.0, tracker.percentile(1.0), 0.0)
        assertEquals(10L, tracker.count) // count is lifetime, not window
    }

    @Test
    fun `out of order input still sorts`() {
        val tracker = LatencyTracker(capacity = 8)
        listOf(9.0, 1.0, 5.0, 3.0).forEach { tracker.add(it) }
        assertEquals(1.0, tracker.percentile(0.0), 0.0)
        assertEquals(9.0, tracker.percentile(1.0), 0.0)
    }

    @Test
    fun `reset clears the window`() {
        val tracker = LatencyTracker(capacity = 4)
        tracker.add(5.0)
        tracker.reset()
        assertEquals(0.0, tracker.percentile(0.5), 0.0)
        assertEquals(0L, tracker.count)
    }
}
