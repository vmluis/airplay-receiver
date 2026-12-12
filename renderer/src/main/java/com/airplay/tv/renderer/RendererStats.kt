package com.airplay.tv.renderer

/**
 * Snapshot of the renderer statistics, emitted through
 * [AirPlayVideoView.setStatsListener] roughly once per second.
 *
 * @property fps frames actually presented during the last measurement window.
 * @property renderedFrames total number of frames presented since the view was created.
 * @property droppedFrames decoded frames that were superseded by a newer frame before they
 *   could be presented (the decoder is producing faster than the renderer can present).
 * @property lastFrameIntervalMs wall clock time between the two most recently presented frames.
 * @property pipelineLatencyMs real decoder→present latency of the frames presented during the last
 *   1 s window, computed as `(System.nanoTime() - SurfaceTexture.getTimestamp()) / 1e6` (the
 *   timestamp is the one MediaCodec queued the decoded frame with, so this covers the whole
 *   decoder output queue plus the render thread path up to `eglSwapBuffers`). It is `0.0` until
 *   the first full window has been measured, and invalid/suspicious samples (negative or wildly
 *   out of range timestamps) are ignored instead of corrupting the average.
 * @property expectedFrameIntervalMs expected presentation interval for the current source rate
 *   (e.g. `16.666` for 60 fps). It comes from [AirPlayVideoView.setFrameRateHint] when the app
 *   knows it, otherwise from the measured mean of the previous window. `0.0` until known.
 * @property frameIntervalJitterMs standard deviation of the presented frame intervals in the last
 *   1 s window (frame pacing quality indicator; lower is smoother).
 * @property lateFrames frame intervals of the last 1 s window that exceeded 1.5x
 *   [expectedFrameIntervalMs] (a late frame is perceived as a micro-stutter).
 * @property smoothnessPercent `100 * (1 - lateFrames / frames)` clamped to `0..100` for the last
 *   1 s window; `100.0` means every interval was within the expected pacing bound.
 * @property coalescedFrames total decoded frames that were drained but superseded by a newer one
 *   before presentation (same events as [droppedFrames], exposed explicitly for frame pacing).
 */
data class RendererStats(
    val fps: Double,
    val renderedFrames: Long,
    val droppedFrames: Long,
    val lastFrameIntervalMs: Double,
    val pipelineLatencyMs: Double = 0.0,
    val expectedFrameIntervalMs: Double = 0.0,
    val frameIntervalJitterMs: Double = 0.0,
    val lateFrames: Long = 0,
    val smoothnessPercent: Double = 100.0,
    val coalescedFrames: Long = 0,
)
