package com.airplay.tv.renderer

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.Display
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.airplay.tv.core.Logs
import com.airplay.tv.imageprocessing.ImageConfig
import java.util.Locale

/**
 * `SurfaceView` that displays the AirPlay video frames decoded into a [android.graphics.SurfaceTexture]
 * using a dedicated OpenGL ES 2.0 render thread, with the real time color/scaling adjustments
 * described by [ImageConfig].
 *
 * ### Integration contract
 * 1. Put the view in the layout (or attach it to a window). Its SurfaceView surface is created by
 *    the framework; the renderer then initialises EGL on its own thread.
 * 2. [setDecoderSurfaceListener] receives the [Surface] to configure `MediaCodec` with. The
 *    callback runs on the main thread, is re-delivered every time the surface is recreated, and
 *    is also invoked immediately when the listener is set after the surface is already ready.
 * 3. [setVideoSize] with the decoded video size (from the SPS / MediaFormat) as soon as it is
 *    known; the aspect/scale geometry is recomputed from it.
 * 4. [updateImageConfig] whenever the user changes a picture setting; it is applied on the next
 *    rendered frame, from any thread.
 * 5. [setStatsListener] to receive [RendererStats] about once per second from a dedicated thread.
 * 6. [setSurfaceTeardownListener] to be told that the decoder must stop using the current surface
 *    (surface destroyed, view detached, renderer failure or [release]).
 * 7. Optionally [setFrameRateHint] with the source frame rate and [setFramePacing] to tune the
 *    vsync pacing / display frame-rate matching (both are safe to call at any time).
 * 8. [release] when the view is destroyed; afterwards the instance must not be reused.
 *
 * The view never blocks the main thread except for the short, bounded join performed while the
 * GL thread is being shut down in response to `surfaceDestroyed` (the EGL surface must be
 * destroyed before the Android Surface disappears).
 */
class AirPlayVideoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : SurfaceView(context, attrs), SurfaceHolder.Callback {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameCounters = FrameCounters()

    @Volatile
    private var released = false

    @Volatile
    private var imageConfig: ImageConfig = ImageConfig.DEFAULT

    @Volatile
    private var sourceWidth = 0

    @Volatile
    private var sourceHeight = 0

    @Volatile
    private var renderThread: GlRenderThread? = null

    @Volatile
    private var decoderListener: ((Surface) -> Unit)? = null

    @Volatile
    private var teardownListener: (() -> Unit)? = null

    @Volatile
    private var statsListener: ((RendererStats) -> Unit)? = null

    @Volatile
    private var statsThread: StatsThread? = null

    /** Choreographer vsync pacing (default) vs legacy blocking-swap pacing. */
    @Volatile
    private var framePacingEnabled = true

    /** Ask the compositor to match the display refresh rate instead of the source rate. */
    @Volatile
    private var matchDisplayFrameRate = false

    /** Source frame rate hint (`0` = unknown); used for pacing metrics and Surface.setFrameRate. */
    @Volatile
    private var frameRateHint = 0f

    /** Last known display refresh rate (written on the main thread, read from any thread). */
    @Volatile
    private var displayRefreshRate = 60f

    /** Last frame-rate hint applied to the Surface, to avoid redundant compositor calls. */
    private var appliedFrameRate = 0f
    private var appliedMatchDisplayFrameRate = false
    private var frameRateHintApplied = false

    /** The Surface handed to the decoder; main thread only. */
    @Volatile
    private var decoderSurface: Surface? = null

    /** Whether a decoder surface has been delivered and not torn down yet. Main thread only. */
    @Volatile
    private var sessionActive = false

    /** Automatic renderer restarts performed for the current SurfaceView surface. */
    private var rendererRestartCount = 0

    private val rendererHost = object : RendererHost {
        override val imageConfig: ImageConfig
            get() = this@AirPlayVideoView.imageConfig

        override val videoWidth: Int
            get() = this@AirPlayVideoView.sourceWidth

        override val videoHeight: Int
            get() = this@AirPlayVideoView.sourceHeight

        override fun onDecoderSurfaceReady(thread: GlRenderThread, surface: Surface) {
            mainHandler.post { dispatchDecoderSurface(thread, surface) }
        }

        override fun onRendererFailed(thread: GlRenderThread, error: Throwable) {
            mainHandler.post { handleRendererFailure(thread, error) }
        }
    }

    init {
        holder.addCallback(this)
    }

    // -------------------------------------------------------------------------------- public API

    /**
     * Sets the listener that receives the Surface to configure the video decoder with.
     * The listener is invoked on the main thread and re-invoked whenever the underlying
     * SurfaceTexture is recreated.
     */
    fun setDecoderSurfaceListener(listener: ((Surface) -> Unit)?) {
        decoderListener = listener
        if (listener == null) return
        val surface = decoderSurface ?: return
        dispatchOnMain {
            if (!released && decoderSurface === surface && decoderListener === listener) {
                invokeCallback("decoderSurface") { listener.invoke(surface) }
            }
        }
    }

    /**
     * Sets the listener invoked when the decoder Surface becomes invalid (SurfaceView surface
     * destroyed, view detached, renderer failure, or [release]). The decoder must then stop and
     * release its codec; a new surface will be delivered later via [setDecoderSurfaceListener].
     */
    fun setSurfaceTeardownListener(listener: (() -> Unit)?) {
        teardownListener = listener
    }

    /** Thread-safe: stores the new config; it is applied on the next rendered frame. */
    fun updateImageConfig(config: ImageConfig) {
        imageConfig = config
        renderThread?.wakeUp()
    }

    /**
     * Enables/disables the Choreographer based vsync pacing and optionally asks the compositor to
     * match the display refresh rate instead of the source rate.
     *
     * With pacing enabled (default) the render thread presents at most one frame per vsync and
     * `eglSwapBuffers` never blocks waiting for vsync; disabling it restores the legacy behaviour
     * (render as soon as a frame arrives and let the blocking swap pace on vsync). Thread-safe and
     * safe to call before the renderer surface exists.
     */
    fun setFramePacing(enabled: Boolean, matchDisplayFrameRate: Boolean = false) {
        val pacingChanged = framePacingEnabled != enabled
        val matchChanged = this.matchDisplayFrameRate != matchDisplayFrameRate
        if (!pacingChanged && !matchChanged) return
        framePacingEnabled = enabled
        this.matchDisplayFrameRate = matchDisplayFrameRate
        renderThread?.setPacing(enabled, pacingModeFor(enabled))
        if (pacingChanged || matchChanged) {
            refreshFrameRateExpectation()
            dispatchOnMain { applyFrameRateHint() }
        }
    }

    /**
     * Hints the source video frame rate (e.g. `60f`). It is used to:
     *  - call `Surface.setFrameRate(fps, FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, ...)` on API 30+
     *    so the TV can switch to the 60.000 Hz display mode (removing 60/59.94 judder);
     *  - compute the frame pacing metrics exposed in [RendererStats] (late frames/smoothness).
     *
     * `fps <= 0` clears the hint. Thread-safe; safe before the renderer surface exists.
     */
    fun setFrameRateHint(fps: Float) {
        val sanitized = if (fps.isFinite() && fps > 0f) fps.coerceIn(1f, 240f) else 0f
        if (sanitized == frameRateHint) return
        frameRateHint = sanitized
        refreshFrameRateExpectation()
        dispatchOnMain { applyFrameRateHint() }
    }

    /**
     * Convenience overload for the usual "size + frame rate known together" case: sets the decoded
     * video size and, when [fps] is positive, the source frame rate hint.
     */
    fun setVideoSize(sourceWidth: Int, sourceHeight: Int, fps: Float) {
        setVideoSize(sourceWidth, sourceHeight)
        if (fps > 0f) setFrameRateHint(fps)
    }

    /** Sets the decoded video size (source/SPS size). Thread-safe; recomputes the geometry. */
    fun setVideoSize(sourceWidth: Int, sourceHeight: Int) {
        val newWidth = sourceWidth.coerceAtLeast(0)
        val newHeight = sourceHeight.coerceAtLeast(0)
        if (newWidth == this.sourceWidth && newHeight == this.sourceHeight) return
        this.sourceWidth = newWidth
        this.sourceHeight = newHeight
        Logs.d(TAG, "video size ${newWidth}x$newHeight")
        renderThread?.wakeUp()
    }

    /**
     * Sets the ~1 Hz statistics listener; it is invoked from a dedicated statistics thread.
     * [RendererStats] includes the real decoder→present latency (`pipelineLatencyMs`) and the
     * frame pacing metrics (`frameIntervalJitterMs`, `lateFrames`, `smoothnessPercent`).
     * The statistics thread also writes a diagnostic line to the log every 5 seconds, so it keeps
     * running (without calling this listener) when the listener is `null`.
     */
    fun setStatsListener(listener: ((RendererStats) -> Unit)?) {
        statsListener = listener
        if (listener != null && renderThread != null && !released) {
            startStatsThread()
        }
    }

    /** Releases the renderer and every callback. Must be called when the view is destroyed. */
    fun release() {
        if (released) return
        released = true
        Logs.i(TAG, "release()")
        // Tell the decoder to stop before the SurfaceTexture is destroyed, then join the GL
        // thread (its EGL surface must be gone before the Android Surface disappears).
        notifyTeardown()
        stopRenderer()
        stopStatsThread()
        dispatchOnMain { holder.removeCallback(this) }
        decoderListener = null
        teardownListener = null
        statsListener = null
    }

    // ------------------------------------------------------------------------------ lifecycle

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (released) return
        val frame = holder.surfaceFrame
        Logs.d(TAG, "surfaceCreated ${frame.width()}x${frame.height()}")
        // A surfaceCreated without a previous surfaceDestroyed (some vendor SurfaceView
        // implementations do this on geometry changes): recycle the old session first.
        if (sessionActive) notifyTeardown()
        stopRenderer()

        val surface = holder.surface
        if (surface == null || !surface.isValid) {
            Logs.w(TAG, "surfaceCreated without a valid Surface")
            return
        }
        rendererRestartCount = 0
        displayRefreshRate = display?.refreshRate?.takeIf { it > 0f } ?: displayRefreshRate
        refreshFrameRateExpectation()
        startRendererThread(surface, frame.width(), frame.height())
        // The Surface is new: re-apply the frame rate even if the hint value did not change.
        frameRateHintApplied = false
        applyFrameRateHint()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        Logs.d(TAG, "surfaceChanged ${width}x$height format=$format")
        renderThread?.onViewSizeChanged(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        Logs.d(TAG, "surfaceDestroyed")
        frameRateHintApplied = false
        notifyTeardown()
        stopRenderer()
        stopStatsThread()
    }

    override fun onDetachedFromWindow() {
        if (!released) {
            // Never let the GL thread outlive the window: the Surface is about to go away.
            notifyTeardown()
            stopRenderer()
            stopStatsThread()
        }
        super.onDetachedFromWindow()
    }

    // -------------------------------------------------------------------------------- internals

    private fun dispatchDecoderSurface(thread: GlRenderThread, surface: Surface) {
        if (released || renderThread !== thread) {
            // The surface was recreated or the renderer stopped before we could deliver it.
            // The render thread owns that Surface and already released it on shutdown.
            return
        }
        decoderSurface = surface
        sessionActive = true
        val listener = decoderListener
        if (listener == null) {
            Logs.d(TAG, "decoder surface ready; waiting for setDecoderSurfaceListener()")
            return
        }
        invokeCallback("decoderSurface") { listener.invoke(surface) }
    }

    private fun startRendererThread(surface: Surface, width: Int, height: Int) {
        frameCounters.startSession()
        val thread = GlRenderThread(
            windowSurface = surface,
            initialViewWidth = width,
            initialViewHeight = height,
            counters = frameCounters,
            host = rendererHost,
            mainHandler = mainHandler,
            initialFramePacingEnabled = framePacingEnabled,
            initialPacingMode = pacingModeFor(framePacingEnabled),
        )
        renderThread = thread
        thread.start()
        startStatsThread()
    }

    private fun handleRendererFailure(thread: GlRenderThread, error: Throwable) {
        if (released || renderThread !== thread) return
        Logs.e(TAG, "renderer failed, notifying teardown", error)
        renderThread = null
        thread.shutdown()
        stopStatsThread()
        notifyTeardown()

        // Retry a couple of times so a transient EGL failure (context lost...) does not kill
        // the AirPlay session; the SurfaceView surface may still be alive in that case.
        val surface = holder.surface
        if (!released && rendererRestartCount < MAX_RENDERER_RESTARTS &&
            surface != null && surface.isValid
        ) {
            rendererRestartCount++
            Logs.w(TAG, "restarting renderer (attempt $rendererRestartCount)")
            val frame = holder.surfaceFrame
            startRendererThread(surface, frame.width(), frame.height())
        }
    }

    private fun stopRenderer() {
        val thread = renderThread
        renderThread = null
        thread?.shutdown()
    }

    private fun notifyTeardown() {
        val hadSession = sessionActive
        sessionActive = false
        decoderSurface = null
        if (!hadSession) return
        val listener = teardownListener
        if (listener == null) {
            Logs.d(TAG, "decoder surface torn down without listener")
            return
        }
        dispatchOnMain {
            invokeCallback("teardown") { listener.invoke() }
        }
    }

    private fun startStatsThread() {
        if (released || statsThread != null) return
        val thread = StatsThread()
        statsThread = thread
        frameCounters.startSession()
        thread.start()
    }

    private fun stopStatsThread() {
        val thread = statsThread
        statsThread = null
        thread?.shutdown()
    }

    /**
     * Pacing strategy for the current preference: vsync paced (blocking swap, the best measured
     * on the target hardware) when enabled, low-latency unpaced rendering when disabled.
     */
    private fun pacingModeFor(enabled: Boolean): Int =
        if (enabled) RenderPacingMode.LEGACY_BLOCKING else RenderPacingMode.IMMEDIATE_NON_BLOCKING

    /**
     * Source frame rate used for the display hint and for the pacing metrics (`0` = unknown).
     *
     * The metrics always use the source rate (frames arrive at the source rate); the display hint
     * target is the source rate when `matchDisplayFrameRate` is enabled (ask the TV to switch to
     * the 60.000 Hz mode of a 60 fps stream) or the current display refresh otherwise.
     */
    private fun expectedFrameRate(): Float {
        if (frameRateHint > 0f) return frameRateHint
        if (matchDisplayFrameRate) {
            val refresh = displayRefreshRate
            return if (refresh > 0f) refresh else 60f
        }
        return 0f
    }

    /** Frame rate requested from the compositor (`0` = no preference). */
    private fun displayHintFrameRate(): Float {
        if (matchDisplayFrameRate && frameRateHint > 0f) return frameRateHint
        return 0f
    }

    /** Keeps [FrameCounters] expected interval in sync with the current frame rate hint. */
    private fun refreshFrameRateExpectation() {
        frameCounters.setExpectedFrameRate(expectedFrameRate())
    }

    /**
     * Applies the frame-rate hint to the SurfaceView surface (`Surface.setFrameRate`, API 30+),
     * asking the compositor to switch the display mode. Uses
     * `CHANGE_FRAME_RATE_ALWAYS` on API 31+ so the mode really changes (instead of only when the
     * compositor considers the switch seamless) and `FRAME_RATE_COMPATIBILITY_FIXED_SOURCE` for a
     * real source rate. Must run on the main thread; failures are logged and ignored so an exotic
     * TV compositor cannot break playback.
     */
    private fun applyFrameRateHint() {
        if (released) return
        val surface = holder.surface ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val fps = displayHintFrameRate()
        val match = matchDisplayFrameRate && frameRateHint > 0f
        if (frameRateHintApplied && fps == appliedFrameRate && match == appliedMatchDisplayFrameRate) {
            return
        }
        frameRateHintApplied = true
        appliedFrameRate = fps
        appliedMatchDisplayFrameRate = match
        val modeDescription = describeDisplayModes()
        try {
            if (fps > 0f) {
                val compatibility = if (match) {
                    Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
                } else {
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    surface.setFrameRate(fps, compatibility, Surface.CHANGE_FRAME_RATE_ALWAYS)
                } else {
                    surface.setFrameRate(fps, compatibility)
                }
                Logs.i(
                    TAG,
                    "frame rate hint: fps=${String.format(Locale.US, "%.3f", fps)} " +
                        "compatibility=${if (match) "DEFAULT" else "FIXED_SOURCE"} " +
                        "strategy=ALWAYS $modeDescription",
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                surface.setFrameRate(
                    0f,
                    Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                    Surface.CHANGE_FRAME_RATE_ALWAYS,
                )
                Logs.i(TAG, "frame rate hint cleared after session end")
            } else {
                surface.setFrameRate(0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            }
        } catch (t: Throwable) {
            Logs.w(TAG, "Surface.setFrameRate failed: ${t.message}")
            return
        }
        // The compositor applies the mode switch asynchronously: check it once and log whether
        // the display really changed (if not, the TV does not support the requested mode).
        mainHandler.postDelayed({
            if (!released) {
                Logs.i(TAG, "display mode after frame rate hint: ${describeDisplayModes()}")
            }
        }, FRAME_RATE_VERIFY_DELAY_MS)
    }

    /** Current display mode and the refresh rates the TV advertises (diagnostics only). */
    private fun describeDisplayModes(): String {
        val display: Display = try {
            this.display ?: return "display=unknown"
        } catch (_: Throwable) {
            return "display=unknown"
        }
        val currentRefresh = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                display.mode?.refreshRate
            } else {
                display.refreshRate
            }
        } catch (_: Throwable) {
            null
        }
        val supported = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                display.supportedModes
                    ?.joinToString(",") { String.format(Locale.US, "%.3f", it.refreshRate) }
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
        return "currentHz=${currentRefresh?.let { String.format(Locale.US, "%.3f", it) } ?: "?"} " +
            "supportedHz=[${supported ?: "?"}]"
    }

    private inline fun dispatchOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }

    private inline fun invokeCallback(name: String, crossinline block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Logs.e(TAG, "$name callback failed", t)
        }
    }

    /**
     * Statistics and diagnostics thread. Once per second it samples [FrameCounters] and forwards a
     * [RendererStats] snapshot to [statsListener] when one is set; every [DIAG_INTERVAL_NANOS] it
     * writes one diagnostic line (render FPS, frame counters, view/source sizes, geometry, frame
     * interval, average draw/swap/drain time and the decoder→present pipeline latency) so a
     * stutter or a latency regression can be diagnosed from logcat. It never blocks the render
     * thread nor the main thread, and the render thread itself performs no logging per frame.
     */
    private inner class StatsThread : Thread(STATS_THREAD_NAME) {

        @Volatile
        private var alive = true

        // Pacing diagnostic window start values (render thread totals, read on this thread).
        private var pacingStartVsyncCallbacks = 0L
        private var pacingStartVsyncPosts = 0L
        private var pacingStartVsyncIntervalNanos = 0L
        private var pacingStartVsyncLate = 0L
        private var pacingStartVsyncVeryLate = 0L
        private var pacingStartArrivals = 0L
        private var pacingStartIdleVsyncs = 0L
        private var pacingStartSwapSlow = 0L

        init {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }

        override fun run() {
            var nextSampleNanos = System.nanoTime() + STATS_INTERVAL_NANOS
            var diagStartNanos = 0L
            var diagStartRendered = 0L
            var diagStartDropped = 0L
            var diagStartConsumed = 0L
            var diagStartDrainNanos = 0L
            var diagStartDrawNanos = 0L
            var diagStartSwapNanos = 0L
            var diagStartPasses = 0L
            while (alive) {
                try {
                    Thread.sleep(STATS_POLL_MS)
                } catch (_: InterruptedException) {
                    // Re-check `alive` below.
                }
                if (!alive) break
                val now = System.nanoTime()
                if (now < nextSampleNanos) continue
                nextSampleNanos = now + STATS_INTERVAL_NANOS

                val stats = frameCounters.snapshot()
                val listener = statsListener
                if (listener != null) {
                    invokeCallback("stats") { listener.invoke(stats) }
                }

                val renderer = renderThread
                if (renderer == null) {
                    // Renderer stopped: restart the diagnostic window with the next session.
                    diagStartNanos = 0L
                    continue
                }
                if (diagStartNanos == 0L) {
                    diagStartNanos = now
                    diagStartRendered = stats.renderedFrames
                    diagStartDropped = stats.droppedFrames
                    diagStartConsumed = frameCounters.consumedFrames()
                    diagStartDrainNanos = renderer.diagnosticDrainNanos
                    diagStartDrawNanos = renderer.diagnosticDrawNanos
                    diagStartSwapNanos = renderer.diagnosticSwapNanos
                    diagStartPasses = renderer.diagnosticRenderPasses
                    pacingStartVsyncCallbacks = renderer.diagnosticVsyncCallbacks
                    pacingStartVsyncPosts = renderer.diagnosticVsyncPosts
                    pacingStartVsyncIntervalNanos = renderer.diagnosticVsyncIntervalNanos
                    pacingStartVsyncLate = renderer.diagnosticVsyncLateIntervals
                    pacingStartVsyncVeryLate = renderer.diagnosticVsyncVeryLateIntervals
                    pacingStartArrivals = renderer.diagnosticFrameArrivals
                    pacingStartIdleVsyncs = renderer.diagnosticIdleVsyncs
                    pacingStartSwapSlow = renderer.diagnosticSwapSlowCount
                    continue
                }
                val elapsedNanos = now - diagStartNanos
                if (elapsedNanos < DIAG_INTERVAL_NANOS) continue

                val elapsedSeconds = elapsedNanos / 1_000_000_000.0
                val renderedInWindow = stats.renderedFrames - diagStartRendered
                val droppedInWindow = stats.droppedFrames - diagStartDropped
                val consumedInWindow = frameCounters.consumedFrames() - diagStartConsumed
                // Frames drained but superseded by a newer one: the frame pacing coalescing count.
                val coalescedInWindow = (consumedInWindow - renderedInWindow).coerceAtLeast(0L)
                val renderFps = if (elapsedSeconds > 0.0) renderedInWindow / elapsedSeconds else 0.0
                val averageFrameMs = if (renderedInWindow > 0) {
                    elapsedSeconds * 1000.0 / renderedInWindow
                } else {
                    0.0
                }
                val passesInWindow = renderer.diagnosticRenderPasses - diagStartPasses
                val passDivisor = if (passesInWindow > 0) passesInWindow.toDouble() else 1.0
                val drainMs = (renderer.diagnosticDrainNanos - diagStartDrainNanos) /
                    1_000_000.0 / passDivisor
                val drawMs = (renderer.diagnosticDrawNanos - diagStartDrawNanos) /
                    1_000_000.0 / passDivisor
                val swapMs = (renderer.diagnosticSwapNanos - diagStartSwapNanos) /
                    1_000_000.0 / passDivisor
                Logs.i(
                    TAG,
                    String.format(
                        Locale.US,
                        "render diag: renderFps=%.2f renderedFrames=%d windowRendered=%d " +
                            "droppedFrames=%d windowDropped=%d consumedFrames=%d " +
                            "windowConsumed=%d view=%dx%d source=%dx%d avgFrameMs=%.2f " +
                            "lastFrameMs=%.2f passes=%d drainMs=%.2f drawMs=%.2f swapMs=%.2f " +
                            "pipelineLatencyMs=%.2f expectedMs=%.2f jitterMs=%.2f " +
                            "lateFrames=%d smoothnessPct=%.1f coalescedWin=%d pacing=%s " +
                            "maxDrain=%d lastDrain=%d geometry=%s gl=[%s]",
                        renderFps,
                        stats.renderedFrames,
                        renderedInWindow,
                        stats.droppedFrames,
                        droppedInWindow,
                        frameCounters.consumedFrames(),
                        consumedInWindow,
                        renderer.diagnosticViewWidth,
                        renderer.diagnosticViewHeight,
                        sourceWidth,
                        sourceHeight,
                        averageFrameMs,
                        stats.lastFrameIntervalMs,
                        passesInWindow,
                        drainMs,
                        drawMs,
                        swapMs,
                        stats.pipelineLatencyMs,
                        stats.expectedFrameIntervalMs,
                        stats.frameIntervalJitterMs,
                        stats.lateFrames,
                        stats.smoothnessPercent,
                        coalescedInWindow,
                        renderer.diagnosticPacingDescription,
                        renderer.diagnosticMaxFramesPerDrain,
                        renderer.diagnosticFramesPerDrain,
                        renderer.diagnosticGeometrySummary,
                        renderer.diagnosticGlDescription,
                    ),
                )
                logPacingDiagnostics(renderer, elapsedSeconds, stats)

                diagStartNanos = now
                diagStartRendered = stats.renderedFrames
                diagStartDropped = stats.droppedFrames
                diagStartConsumed = frameCounters.consumedFrames()
                diagStartDrainNanos = renderer.diagnosticDrainNanos
                diagStartDrawNanos = renderer.diagnosticDrawNanos
                diagStartSwapNanos = renderer.diagnosticSwapNanos
                diagStartPasses = renderer.diagnosticRenderPasses
                pacingStartVsyncCallbacks = renderer.diagnosticVsyncCallbacks
                pacingStartVsyncPosts = renderer.diagnosticVsyncPosts
                pacingStartVsyncIntervalNanos = renderer.diagnosticVsyncIntervalNanos
                pacingStartVsyncLate = renderer.diagnosticVsyncLateIntervals
                pacingStartVsyncVeryLate = renderer.diagnosticVsyncVeryLateIntervals
                pacingStartArrivals = renderer.diagnosticFrameArrivals
                pacingStartIdleVsyncs = renderer.diagnosticIdleVsyncs
                pacingStartSwapSlow = renderer.diagnosticSwapSlowCount
            }
        }

        /**
         * Second diagnostic line: pacing instrumentation. It answers whether the frame loss comes
         * from missing vsync callbacks ([vsyncCb/s], `vsyncLate`, `vsyncVeryLate`), from frames not
         * arriving (`frameArrivals/s`), or from the swap blocking (`swapSlow`, `swapMaxMs`).
         */
        private fun logPacingDiagnostics(renderer: GlRenderThread, elapsedSeconds: Double, stats: RendererStats) {
            val divisor = if (elapsedSeconds > 0.0) elapsedSeconds else 1.0
            val callbacks = (renderer.diagnosticVsyncCallbacks - pacingStartVsyncCallbacks).coerceAtLeast(0L)
            val posts = (renderer.diagnosticVsyncPosts - pacingStartVsyncPosts).coerceAtLeast(0L)
            val arrivals = (renderer.diagnosticFrameArrivals - pacingStartArrivals).coerceAtLeast(0L)
            val idle = (renderer.diagnosticIdleVsyncs - pacingStartIdleVsyncs).coerceAtLeast(0L)
            val late = (renderer.diagnosticVsyncLateIntervals - pacingStartVsyncLate).coerceAtLeast(0L)
            val veryLate = (renderer.diagnosticVsyncVeryLateIntervals - pacingStartVsyncVeryLate).coerceAtLeast(0L)
            val swapSlow = (renderer.diagnosticSwapSlowCount - pacingStartSwapSlow).coerceAtLeast(0L)
            val intervalNanos =
                (renderer.diagnosticVsyncIntervalNanos - pacingStartVsyncIntervalNanos).coerceAtLeast(0L)
            val avgVsyncMs = if (callbacks > 1) intervalNanos / 1_000_000.0 / (callbacks - 1) else 0.0
            Logs.i(
                TAG,
                String.format(
                    Locale.US,
                    "pacing diag: mode=[%s] renderFps=%.2f vsyncCb/s=%.1f vsyncAvgMs=%.2f " +
                        "vsyncMaxMs=%.2f vsyncLate=%d vsyncVeryLate=%d frameArrivals/s=%.1f " +
                        "vsyncPosts/s=%.1f idleVsyncs=%d swapSlow=%d swapMaxMs=%.2f " +
                        "jitterMs=%.2f lateFrames=%d smoothnessPct=%.1f",
                    renderer.diagnosticPacingDescription,
                    stats.fps,
                    callbacks / divisor,
                    avgVsyncMs,
                    renderer.diagnosticVsyncMaxIntervalNanos / 1_000_000.0,
                    late,
                    veryLate,
                    arrivals / divisor,
                    posts / divisor,
                    idle,
                    swapSlow,
                    renderer.diagnosticSwapMaxNanos / 1_000_000.0,
                    stats.frameIntervalJitterMs,
                    stats.lateFrames,
                    stats.smoothnessPercent,
                ),
            )
        }

        fun shutdown() {
            alive = false
            interrupt()
        }
    }
}

// File level (not on the public class) so the module keeps exactly the documented public API.
private const val TAG = "AirPlayVideoView"
private const val STATS_THREAD_NAME = "AirPlay-RenderStats"
private const val STATS_POLL_MS = 200L
private const val STATS_INTERVAL_NANOS = 1_000_000_000L
private const val DIAG_INTERVAL_NANOS = 5_000_000_000L
private const val MAX_RENDERER_RESTARTS = 2
private const val FRAME_RATE_VERIFY_DELAY_MS = 1500L

