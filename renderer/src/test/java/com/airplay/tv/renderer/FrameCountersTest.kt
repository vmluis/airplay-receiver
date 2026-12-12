package com.airplay.tv.renderer

import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the decoder→present latency window exposed as [RendererStats.pipelineLatencyMs]:
 * the published value must be the average of the samples of the last completed 1 second window,
 * and invalid clock/timestamp combinations must never corrupt it.
 */
class FrameCountersTest {

    private val second = 1_000_000_000L
    private val base = 1_000_000_000_000L

    @Test
    fun pipelineLatencyIsAveragedOverCompletedOneSecondWindows() {
        val counters = FrameCounters()
        counters.startSession()

        // Window 1: 20 ms and 30 ms samples, then a 40 ms sample pushes past the 1 s boundary.
        counters.onFramePresented(base, base - 20_000_000L)
        counters.onFramePresented(base + second / 2, base + second / 2 - 30_000_000L)
        assertEquals("not published before a full window", 0.0, counters.pipelineLatencyMs(), 1e-9)

        counters.onFramePresented(base + 1_050_000_000L, base + 1_050_000_000L - 40_000_000L)
        assertEquals(30.0, counters.pipelineLatencyMs(), 1e-6)
        assertEquals(30.0, counters.snapshot().pipelineLatencyMs, 1e-6)

        // Window 2: only 10 ms and 20 ms samples -> a 15 ms average.
        counters.onFramePresented(base + 1_200_000_000L, base + 1_200_000_000L - 10_000_000L)
        counters.onFramePresented(base + 2_100_000_000L, base + 2_100_000_000L - 20_000_000L)
        assertEquals(15.0, counters.pipelineLatencyMs(), 1e-6)
    }

    @Test
    fun invalidSamplesAreIgnored() {
        val counters = FrameCounters()
        counters.startSession()

        // No timestamp / timestamp in the future / absurdly old timestamp: all ignored.
        counters.onFramePresented(base, 0L)
        counters.onFramePresented(base + 10_000_000L, base + 20_000_000L)
        counters.onFramePresented(base + 20_000_000L, 1L)
        assertEquals(0.0, counters.pipelineLatencyMs(), 1e-9)

        // A valid sample keeps the window consistent (10 ms average of one sample).
        counters.onFramePresented(base + 30_000_000L, base + 20_000_000L)
        counters.onFramePresented(base + second + 40_000_000L, base + second + 30_000_000L)
        assertEquals(10.0, counters.pipelineLatencyMs(), 1e-6)
    }

    @Test
    fun startSessionResetsLatencyWindow() {
        val counters = FrameCounters()
        counters.startSession()
        counters.onFramePresented(base, base - 5_000_000L)
        counters.onFramePresented(base + second + 1L, base + second + 1L - 5_000_000L)
        assertEquals(5.0, counters.pipelineLatencyMs(), 1e-6)

        counters.startSession()
        assertEquals(0.0, counters.pipelineLatencyMs(), 1e-9)
        counters.onFramePresented(base + 10 * second, base + 10 * second - 7_000_000L)
        counters.onFramePresented(base + 11 * second + 10 * second, base + 11 * second + 10 * second - 9_000_000L)
        assertEquals(8.0, counters.pipelineLatencyMs(), 1e-6)
    }

    @Test
    fun renderedFrameCountersStillWork() {
        val counters = FrameCounters()
        counters.startSession()
        counters.onFramePresented(base, base - 3_000_000L)
        counters.onFramePresented(base + 16_000_000L, base + 16_000_000L - 3_000_000L)
        val stats = counters.snapshot()
        assertEquals(2L, stats.renderedFrames)
        assertEquals(0L, stats.droppedFrames)
        assertEquals(16.0, stats.lastFrameIntervalMs, 1e-6)
    }

    // ------------------------------------------------------------------ frame pacing metrics

    @Test
    fun fluidityWindowComputesJitterLateFramesAndSmoothness() {
        val counters = FrameCounters()
        counters.setExpectedFrameRate(60f)
        counters.startSession()

        val base = 5_000_000_000_000L
        val normal = 16_666_667L
        val late = 33_333_334L
        // 61 presented frames: 59 normal intervals + one late interval; the last one crosses the
        // 1 second window boundary and publishes the fluidity stats.
        var now = base
        counters.onFrameRendered(now)
        repeat(59) {
            now += normal
            counters.onFrameRendered(now)
        }
        now += late
        counters.onFrameRendered(now)

        val stats = counters.snapshot()
        assertEquals(1000.0 / 60.0, stats.expectedFrameIntervalMs, 1e-3)
        assertEquals(1L, stats.lateFrames)
        val framesInWindow = 61.0
        assertEquals(100.0 * (1.0 - 1.0 / framesInWindow), stats.smoothnessPercent, 1e-6)

        // Independent jitter reference: standard deviation of the 60 measured intervals.
        val intervals = DoubleArray(60) { index -> if (index == 59) late.toDouble() else normal.toDouble() }
        val mean = intervals.average()
        val variance = intervals.sumOf { (it - mean) * (it - mean) } / intervals.size
        assertEquals(sqrt(variance) / 1_000_000.0, stats.frameIntervalJitterMs, 1e-6)
        // The most recent interval is the late one (33.33 ms).
        assertEquals(33_333_334.0 / 1_000_000.0, stats.lastFrameIntervalMs, 1e-3)
    }

    @Test
    fun uniformPacingHasZeroJitterAndFullSmoothness() {
        val counters = FrameCounters()
        counters.setExpectedFrameRate(60f)
        counters.startSession()

        val base = 6_000_000_000_000L
        var now = base
        counters.onFrameRendered(now)
        repeat(60) {
            now += 16_666_667L
            counters.onFrameRendered(now)
        }
        val stats = counters.snapshot()
        assertEquals(0L, stats.lateFrames)
        assertEquals(100.0, stats.smoothnessPercent, 1e-9)
        // All intervals are identical: the standard deviation must be (numerically) zero.
        assertEquals(0.0, stats.frameIntervalJitterMs, 1e-3)
    }

    @Test
    fun expectationIsDerivedFromMeasurementsWhenNoHintIsSet() {
        val counters = FrameCounters()
        // No setExpectedFrameRate call: the first window only measures, the second one can flag
        // late frames against the measured expectation.
        counters.startSession()
        val base = 7_000_000_000_000L
        val interval = 33_333_333L // 30 fps source
        var now = base
        counters.onFrameRendered(now)
        repeat(31) {
            now += interval
            counters.onFrameRendered(now)
        }
        var stats = counters.snapshot()
        assertEquals(30.0, 1000.0 / stats.expectedFrameIntervalMs, 0.01)
        assertEquals("first (measuring) window never flags late frames", 0L, stats.lateFrames)
        assertEquals(100.0, stats.smoothnessPercent, 1e-9)

        // Second window: one interval is twice the expectation -> exactly one late frame.
        repeat(30) {
            now += interval
            counters.onFrameRendered(now)
        }
        now += interval * 2
        counters.onFrameRendered(now)
        stats = counters.snapshot()
        assertEquals(1L, stats.lateFrames)
        assertTrue("smoothness must drop below 100 when a late frame is detected", stats.smoothnessPercent < 100.0)
    }

    @Test
    fun startSessionResetsFluidityWindowAndKeepsExplicitExpectation() {
        val counters = FrameCounters()
        counters.setExpectedFrameRate(60f)
        counters.startSession()
        val base = 8_000_000_000_000L
        var now = base
        counters.onFrameRendered(now)
        repeat(60) {
            now += 16_666_667L
            counters.onFrameRendered(now)
        }
        counters.startSession()
        val stats = counters.snapshot()
        assertEquals(100.0, stats.smoothnessPercent, 1e-9)
        assertEquals(0L, stats.lateFrames)
        assertEquals(1000.0 / 60.0, stats.expectedFrameIntervalMs, 1e-3)
    }
}
