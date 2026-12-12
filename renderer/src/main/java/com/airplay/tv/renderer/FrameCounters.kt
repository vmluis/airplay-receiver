package com.airplay.tv.renderer

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Frame counters shared by the GL render thread (writer) and the statistics thread (reader).
 *
 * The render thread only bumps the counters (no allocation, no lock). [snapshot] allocates one
 * immutable [RendererStats] and is called about once per second by the statistics thread, never
 * from the frame loop.
 *
 * Two 1 second windows are maintained here, both written only by the render thread:
 *
 *  - **pipeline latency** ([pipelineLatencyMs]): average of
 *    `System.nanoTime() - SurfaceTexture.getTimestamp()` over the presented frames of the last
 *    completed window;
 *  - **fluidity** ([expectedFrameIntervalMs], [frameIntervalJitterMs], [lateFrames],
 *    [smoothnessPercent]): statistics of the wall clock intervals between presented frames of the
 *    last completed window. A frame interval is "late" when it exceeds 1.5x the expected interval
 *    (the expectation comes from [setExpectedFrameRate] when the app knows the source frame rate,
 *    otherwise from the previous window measure).
 */
internal class FrameCounters {

    private val renderedFrames = AtomicLong(0L)
    private val droppedFrames = AtomicLong(0L)
    private val consumedFrames = AtomicLong(0L)
    private val coalescedFrames = AtomicLong(0L)

    /** Time between the last two presented frames. Written by the render thread, read by stats. */
    @Volatile
    private var lastFrameIntervalNanos: Long = 0L

    /** Timestamp of the previous frame, used to measure the frame interval. Render thread only. */
    @Volatile
    private var lastFrameNanos: Long = 0L

    // ------------------------------------------------------------------ pipeline latency window

    /** Average decoder→present latency of the last completed 1 s window. Published for stats. */
    @Volatile
    private var pipelineLatencyMs: Double = 0.0

    /** Set by [startSession] (any thread); the render thread applies it on its next sample. */
    @Volatile
    private var latencyWindowResetRequested = false

    // Latency accumulation window; written only by the render thread once started.
    private var latencyWindowStartNanos: Long = 0L
    private var latencyWindowSumMs: Double = 0.0
    private var latencyWindowSamples: Int = 0

    // ------------------------------------------------------------------- fluidity window

    /** Expected presentation interval (ms); `0.0` while unknown. Published for stats. */
    @Volatile
    private var expectedFrameIntervalMs: Double = 0.0

    /** Standard deviation (ms) of the presented frame intervals of the last window. */
    @Volatile
    private var frameIntervalJitterMs: Double = 0.0

    /** Intervals of the last window that were longer than 1.5x the expected interval. */
    @Volatile
    private var lateFrames: Long = 0L

    /** `100 * (1 - lateFrames / frames)` of the last window, clamped to `0..100`. */
    @Volatile
    private var smoothnessPercent: Double = 100.0

    /** Explicit source frame interval (ns) from [setExpectedFrameRate]; 0 = derive from measured. */
    @Volatile
    private var expectedFrameIntervalNanos: Long = 0L

    /** Set by [startSession] (any thread); the render thread applies it on its next sample. */
    @Volatile
    private var intervalWindowResetRequested = false

    private var intervalWindowStartNanos: Long = 0L
    private var intervalWindowIntervals: Int = 0
    private var intervalWindowSumNanos: Double = 0.0
    private var intervalWindowSumSqNanos: Double = 0.0
    private var intervalWindowLateFrames: Long = 0L

    /** Expectation used while [expectedFrameIntervalNanos] is unknown (previous window mean). */
    private var measuredExpectedNanos: Long = 0L

    private val fpsLock = Any()
    private var fpsWindowStartNanos: Long = 0L
    private var fpsWindowFrames: Long = 0L

    /**
     * Sets the expected source frame rate (e.g. `60f`). Used both for the [lateFrames] threshold
     * and for `Surface.setFrameRate(...)` consumers; safe to call from any thread. `fps <= 0`
     * clears the hint and makes the fluidity window derive its expectation from the measured
     * intervals.
     */
    fun setExpectedFrameRate(fps: Float) {
        if (fps.isFinite() && fps > 0f) {
            expectedFrameIntervalNanos = (NANOS_PER_SECOND / fps).toLong()
            expectedFrameIntervalMs = MILLIS_PER_SECOND / fps
        } else {
            expectedFrameIntervalNanos = 0L
            expectedFrameIntervalMs = 0.0
        }
    }

    /** Called by the render thread right after a frame has been presented. */
    fun onFrameRendered(nowNanos: Long) {
        recordFramePresentation(nowNanos)
    }

    /**
     * Shared presentation bookkeeping: increments the rendered counter and feeds the 1 s fluidity
     * window with the interval between consecutive presentation times.
     */
    private fun recordFramePresentation(presentationTimeNanos: Long) {
        if (intervalWindowResetRequested) {
            intervalWindowResetRequested = false
            intervalWindowStartNanos = if (presentationTimeNanos > 0L) presentationTimeNanos else 0L
            intervalWindowIntervals = 0
            intervalWindowSumNanos = 0.0
            intervalWindowSumSqNanos = 0.0
            intervalWindowLateFrames = 0L
        }
        if (intervalWindowStartNanos == 0L) {
            intervalWindowStartNanos = presentationTimeNanos
        }
        val previous = lastFrameNanos
        if (previous != 0L && presentationTimeNanos > previous) {
            val intervalNanos = presentationTimeNanos - previous
            lastFrameIntervalNanos = intervalNanos
            recordFrameInterval(presentationTimeNanos, intervalNanos)
        }
        lastFrameNanos = presentationTimeNanos
        renderedFrames.incrementAndGet()
    }

    /**
     * Records a presented frame and its decoder→present latency sample.
     *
     * @param nowNanos `System.nanoTime()` right after the successful `eglSwapBuffers`.
     * @param frameTimestampNanos `SurfaceTexture.getTimestamp()` of the presented frame (0 when the
     *   producer did not provide one; such samples are ignored).
     * @param displayTimeNanos estimated time at which the frame will actually be shown by the
     *   compositor (vsync aligned). The fluidity metrics are measured on these display times, so a
     *   non-blocking swap is not mistaken for jitter: a frame queued between two vsyncs is shown at
     *   the next vsync whatever the (jittery) time the render thread queued it.
     */
    fun onFramePresented(
        nowNanos: Long,
        frameTimestampNanos: Long,
        displayTimeNanos: Long = nowNanos,
    ) {
        recordFramePresentation(displayTimeNanos)
        if (latencyWindowResetRequested) {
            latencyWindowResetRequested = false
            latencyWindowStartNanos = 0L
            latencyWindowSumMs = 0.0
            latencyWindowSamples = 0
        }
        if (frameTimestampNanos <= 0L || frameTimestampNanos >= nowNanos) return
        val latencyMs = (nowNanos - frameTimestampNanos) / NANOS_PER_MILLI
        // Defensive bounds: a wrong clock base or a leaked stale timestamp must not poison the
        // average the UI/diagnostics report.
        if (latencyMs <= 0.0 || latencyMs > MAX_PIPELINE_LATENCY_MS) return
        if (latencyWindowStartNanos == 0L) {
            latencyWindowStartNanos = nowNanos
        }
        latencyWindowSumMs += latencyMs
        latencyWindowSamples++
        if (nowNanos - latencyWindowStartNanos >= LATENCY_WINDOW_NANOS) {
            if (latencyWindowSamples > 0) {
                pipelineLatencyMs = latencyWindowSumMs / latencyWindowSamples
            }
            latencyWindowStartNanos = nowNanos
            latencyWindowSumMs = 0.0
            latencyWindowSamples = 0
        }
    }

    /**
     * The pacing loop may drain several decoded frames per vsync but presents only the newest one;
     * the superseded frames are reported both as [droppedFrames] and as coalesced frames (same
     * event, kept as an explicit counter for the frame pacing diagnostics).
     */
    fun onFramesCoalesced(count: Int) {
        if (count > 0) coalescedFrames.addAndGet(count.toLong())
    }

    /** Average decoder→present latency (ms) over the last completed 1 s window. */
    fun pipelineLatencyMs(): Double = pipelineLatencyMs

    /**
     * Called by the render thread after draining the SurfaceTexture: [count] decoded frames were
     * consumed, only the newest one is presented, the rest are superseded frames.
     */
    fun onFramesConsumed(count: Int) {
        if (count > 0) consumedFrames.addAndGet(count.toLong())
    }

    /** Called with the number of drained frames that will never be presented (count - 1). */
    fun onFramesDropped(count: Int) {
        if (count <= 0) return
        droppedFrames.addAndGet(count.toLong())
        onFramesCoalesced(count)
    }

    /** Total number of decoded frames pulled from the SurfaceTexture since the view was created. */
    fun consumedFrames(): Long = consumedFrames.get()

    /** Resets the FPS, latency and fluidity measurement windows (new session...). */
    fun startSession() {
        lastFrameNanos = 0L
        lastFrameIntervalNanos = 0L
        pipelineLatencyMs = 0.0
        latencyWindowResetRequested = true
        frameIntervalJitterMs = 0.0
        lateFrames = 0L
        smoothnessPercent = 100.0
        intervalWindowResetRequested = true
        synchronized(fpsLock) {
            fpsWindowStartNanos = 0L
            fpsWindowFrames = renderedFrames.get()
        }
    }

    /** Builds the next [RendererStats] snapshot. Allocation happens once per call (~1 Hz). */
    fun snapshot(): RendererStats {
        val now = System.nanoTime()
        val totalRendered = renderedFrames.get()
        val totalDropped = droppedFrames.get()
        val intervalMs = lastFrameIntervalNanos / NANOS_PER_MILLI
        val fps: Double
        synchronized(fpsLock) {
            if (fpsWindowStartNanos == 0L) {
                fpsWindowStartNanos = now
                fpsWindowFrames = totalRendered
                fps = 0.0
            } else {
                val elapsedSeconds = (now - fpsWindowStartNanos) / NANOS_PER_SECOND
                val framesInWindow = totalRendered - fpsWindowFrames
                fps = if (elapsedSeconds > 0.0) framesInWindow / elapsedSeconds else 0.0
                fpsWindowStartNanos = now
                fpsWindowFrames = totalRendered
            }
        }
        return RendererStats(
            fps = fps,
            renderedFrames = totalRendered,
            droppedFrames = totalDropped,
            lastFrameIntervalMs = intervalMs,
            pipelineLatencyMs = pipelineLatencyMs,
            expectedFrameIntervalMs = expectedFrameIntervalMs,
            frameIntervalJitterMs = frameIntervalJitterMs,
            lateFrames = lateFrames,
            smoothnessPercent = smoothnessPercent,
            coalescedFrames = coalescedFrames.get(),
        )
    }

    // -------------------------------------------------------------------------------- internals

    private fun recordFrameInterval(nowNanos: Long, intervalNanos: Long) {
        // A pause/session gap is not a pacing jitter sample: restart the window instead.
        if (intervalNanos <= 0L || intervalNanos > MAX_FRAME_INTERVAL_NANOS) {
            intervalWindowStartNanos = nowNanos
            intervalWindowIntervals = 0
            intervalWindowSumNanos = 0.0
            intervalWindowSumSqNanos = 0.0
            intervalWindowLateFrames = 0L
            return
        }
        val expectedNanos = expectedIntervalNanos()
        if (expectedNanos > 0L && intervalNanos > (expectedNanos * LATE_FRAME_FACTOR).toLong()) {
            intervalWindowLateFrames++
        }
        val interval = intervalNanos.toDouble()
        intervalWindowSumNanos += interval
        intervalWindowSumSqNanos += interval * interval
        intervalWindowIntervals++
        if (nowNanos - intervalWindowStartNanos < FLUIDITY_WINDOW_NANOS) return
        publishFluidityWindow()
    }

    private fun publishFluidityWindow() {
        val intervals = intervalWindowIntervals
        if (intervals > 0) {
            val mean = intervalWindowSumNanos / intervals
            var variance = intervalWindowSumSqNanos / intervals - mean * mean
            if (variance < 0.0) variance = 0.0
            frameIntervalJitterMs = sqrt(variance) / NANOS_PER_MILLI
            val framesInWindow = intervals + 1
            lateFrames = intervalWindowLateFrames
            smoothnessPercent = (100.0 * (1.0 - lateFrames.toDouble() / max(1, framesInWindow)))
                .coerceIn(0.0, 100.0)
            if (expectedFrameIntervalNanos <= 0L) {
                expectedFrameIntervalMs = mean / NANOS_PER_MILLI
                measuredExpectedNanos = mean.toLong().coerceAtLeast(1L)
            }
        }
        // Reset the window; the next interval starts a new measurement period.
        intervalWindowStartNanos = 0L
        intervalWindowIntervals = 0
        intervalWindowSumNanos = 0.0
        intervalWindowSumSqNanos = 0.0
        intervalWindowLateFrames = 0L
    }

    /** Expected interval from the explicit hint, or from the previous window measure (`0` = unknown). */
    private fun expectedIntervalNanos(): Long =
        if (expectedFrameIntervalNanos > 0L) expectedFrameIntervalNanos else measuredExpectedNanos

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000.0
        const val NANOS_PER_SECOND = 1_000_000_000.0
        const val MILLIS_PER_SECOND = 1_000.0
        const val LATENCY_WINDOW_NANOS = 1_000_000_000L
        const val FLUIDITY_WINDOW_NANOS = 1_000_000_000L
        const val MAX_FRAME_INTERVAL_NANOS = 1_000_000_000L
        const val LATE_FRAME_FACTOR = 1.5

        /** Samples above this are treated as invalid clock bases, not as real latency. */
        const val MAX_PIPELINE_LATENCY_MS = 10_000.0
    }
}
