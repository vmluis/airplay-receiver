package com.airplay.tv.app.settings

import com.airplay.tv.app.playback.PlaybackState
import com.airplay.tv.core.ReceiverStatus
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Aggregated, observable stream statistics for the performance section, the video section and
 * the quick overlay. It composes:
 *
 *  - [ReceiverStatus] / [PlaybackState]: session geometry, decoder FPS, frames, bitrate.
 *  - The OpenGL renderer statistics pushed by `MainActivity` through [setRendererStats]
 *    (render FPS, presented frames, dropped frames, real pipeline latency and the frame-pacing
 *    fluidity counters: expected interval, jitter, late frames and smoothness).
 *
 * [State.latencyMs] is -1.0 while nothing has been measured so the UI can render "—" instead of
 * a fake number; [State.bitrateKbps] comes from the protocol layer and is 0 until a mirroring
 * stream delivers video.
 */
object StreamStatsStore {

    data class State(
        val active: Boolean = false,
        val sourceWidth: Int = 0,
        val sourceHeight: Int = 0,
        val decoderFps: Double = 0.0,
        val renderFps: Double = 0.0,
        val decodedFrames: Long = 0,
        val droppedFrames: Long = 0,
        val renderedFrames: Long = 0,
        val bitrateKbps: Long = 0,
        val latencyMs: Double = -1.0,
        val lastFrameIntervalMs: Double = 0.0,
        val expectedFrameIntervalMs: Double = 0.0,
        val frameIntervalJitterMs: Double = 0.0,
        val lateFrames: Long = 0,
        val smoothnessPercent: Double = 100.0,
    ) {
        /** Human readable bitrate (megabits per second); "—" when the protocol layer has no data. */
        fun bitrateLabel(): String = if (bitrateKbps > 0L) "%.2f Mbps".format(bitrateKbps / 1000.0) else "—"

        /** Human readable pipeline latency; "—" while it has not been measured. */
        fun latencyLabel(): String = if (latencyMs >= 0.0) "%.1f ms".format(latencyMs) else "—"

        /** Compact smoothness·latency·bitrate·fps summary for the quick overlay and the HUD. */
        fun metricsLabel(): String = SettingsLabels.liveMetrics(
            smoothnessPercent = if (expectedFrameIntervalMs > 0.0) smoothnessPercent else -1.0,
            latencyMs = latencyMs,
            bitrateKbps = bitrateKbps,
            fps = renderFps,
        )
    }

    @Volatile
    private var renderFps = 0.0

    @Volatile
    private var renderedFrames = 0L

    @Volatile
    private var renderDroppedFrames = 0L

    @Volatile
    private var lastFrameIntervalMs = 0.0

    @Volatile
    private var pipelineLatencyMs = 0.0

    @Volatile
    private var expectedFrameIntervalMs = 0.0

    @Volatile
    private var frameIntervalJitterMs = 0.0

    @Volatile
    private var lateFrames = 0L

    @Volatile
    private var smoothnessPercent = 100.0

    /** True once the renderer has reported at least one stats snapshot in this process. */
    @Volatile
    private var hasRenderStats = false

    @Volatile
    var current: State = State()
        private set

    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()

    /**
     * Called by the playback screen with every `AirPlayVideoView` stats callback. The fluidity
     * parameters keep source-compatible defaults (renderer not reporting them yet → smoothness
     * stays 100 % and the rest 0, which the UI renders as "—").
     */
    fun setRendererStats(
        fps: Double,
        renderedFrames: Long,
        droppedFrames: Long,
        lastFrameIntervalMs: Double = 0.0,
        pipelineLatencyMs: Double = 0.0,
        expectedFrameIntervalMs: Double = 0.0,
        frameIntervalJitterMs: Double = 0.0,
        lateFrames: Long = 0L,
        smoothnessPercent: Double = 100.0,
    ) {
        this.renderFps = fps
        this.renderedFrames = renderedFrames
        this.renderDroppedFrames = droppedFrames
        this.lastFrameIntervalMs = lastFrameIntervalMs
        this.pipelineLatencyMs = pipelineLatencyMs
        this.expectedFrameIntervalMs = expectedFrameIntervalMs
        this.frameIntervalJitterMs = frameIntervalJitterMs
        this.lateFrames = lateFrames
        this.smoothnessPercent = smoothnessPercent.coerceIn(0.0, 100.0)
        this.hasRenderStats = true
        refresh()
    }

    /** Recomposes the snapshot from the process wide observable sources. */
    fun refresh() {
        val playback = PlaybackState.current
        val receiver = ReceiverStatus.current
        val latency = when {
            pipelineLatencyMs > 0.0 -> pipelineLatencyMs
            playback.pipelineLatencyMs > 0.0 -> playback.pipelineLatencyMs
            else -> -1.0
        }
        val updated = State(
            active = playback.active,
            sourceWidth = if (playback.width > 0) playback.width else receiver.session.sourceWidth,
            sourceHeight = if (playback.height > 0) playback.height else receiver.session.sourceHeight,
            decoderFps = if (playback.decoderFps > 0) playback.decoderFps else receiver.fps,
            renderFps = if (hasRenderStats) renderFps else playback.renderFps,
            decodedFrames = if (playback.decodedFrames > 0) playback.decodedFrames else receiver.decodedFrames,
            droppedFrames = if (playback.droppedFrames > 0) playback.droppedFrames else receiver.droppedFrames,
            renderedFrames = renderedFrames,
            bitrateKbps = if (receiver.bitrateKbps > 0) receiver.bitrateKbps else playback.bitrateKbps,
            latencyMs = latency,
            lastFrameIntervalMs = lastFrameIntervalMs,
            expectedFrameIntervalMs = expectedFrameIntervalMs,
            frameIntervalJitterMs = frameIntervalJitterMs,
            lateFrames = lateFrames,
            smoothnessPercent = smoothnessPercent,
        )
        if (updated == current) return
        current = updated
        for (listener in listeners) runCatching { listener(updated) }
    }

    fun addListener(listener: (State) -> Unit) {
        listeners.addIfAbsent(listener)
        listener(current)
    }

    fun removeListener(listener: (State) -> Unit) {
        listeners.remove(listener)
    }
}
