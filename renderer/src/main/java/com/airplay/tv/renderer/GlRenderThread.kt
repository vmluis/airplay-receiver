package com.airplay.tv.renderer

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.Choreographer
import android.view.Surface
import com.airplay.tv.core.Logs
import com.airplay.tv.imageprocessing.ImageConfig
import com.airplay.tv.imageprocessing.ImageTransform

/**
 * Pacing strategies selectable at runtime (A/B measurement + fallback). The default is
 * [CONTINUOUS_VSYNC]; the legacy blocking strategy reproduces the pre-Choreographer behaviour.
 */
internal object RenderPacingMode {
    /** Continuous Choreographer vsync chain, `eglSwapBuffers` with swap interval 0. */
    const val CONTINUOUS_VSYNC = 0

    /** Legacy: render immediately on every frame arrival, blocking swap interval 1. */
    const val LEGACY_BLOCKING = 1

    /** Continuous Choreographer vsync chain but blocking swap interval 1 (variant A). */
    const val CONTINUOUS_VSYNC_BLOCKING_SWAP = 2

    /** Render immediately on every frame arrival with swap interval 0 (variant C). */
    const val IMMEDIATE_NON_BLOCKING = 3

    /** One vsync callback per frame arrival (the first Choreographer implementation). */
    const val ONE_SHOT_VSYNC = 4

    /**
     * Acquire the newest frame as soon as the decoder delivers it (keeps the codec surface queue
     * empty, no decoder frame drops) and present it at the next vsync (vsync aligned cadence).
     */
    const val EAGER_ACQUIRE_VSYNC_PRESENT = 5

    fun isValid(mode: Int): Boolean = mode in CONTINUOUS_VSYNC..EAGER_ACQUIRE_VSYNC_PRESENT

    fun sanitize(mode: Int): Int = if (isValid(mode)) mode else CONTINUOUS_VSYNC

    fun describe(mode: Int): String = when (mode) {
        CONTINUOUS_VSYNC -> "experimental continuous vsync chain, swapInterval=0"
        LEGACY_BLOCKING -> "vsync paced (blocking swapInterval=1)"
        CONTINUOUS_VSYNC_BLOCKING_SWAP -> "experimental continuous vsync chain, blocking swapInterval=1"
        IMMEDIATE_NON_BLOCKING -> "unpaced low latency (immediate render, swapInterval=0)"
        ONE_SHOT_VSYNC -> "experimental one-shot vsync per frame, swapInterval=0"
        EAGER_ACQUIRE_VSYNC_PRESENT -> "experimental eager acquire + vsync presentation, swapInterval=0"
        else -> "unknown($mode)"
    }
}

/**
 * State supplied by [AirPlayVideoView] to the render thread. Everything except the callbacks is
 * read from the render thread on every frame, so the implementation must use volatile fields
 * (no locks, no allocations).
 */
internal interface RendererHost {
    val imageConfig: ImageConfig
    val videoWidth: Int
    val videoHeight: Int

    /** Delivered on the render thread; the view forwards it to the main thread. */
    fun onDecoderSurfaceReady(thread: GlRenderThread, surface: Surface)

    /** The render thread hit an unrecoverable EGL/GL error. Delivered on the render thread. */
    fun onRendererFailed(thread: GlRenderThread, error: Throwable)
}

/**
 * Dedicated OpenGL ES render thread with vsync aligned frame pacing.
 *
 * The thread owns a [Looper]; EGL, the external OES texture, the decoder [SurfaceTexture] and the
 * full-screen quad all live on it. Default pacing ([RenderPacingMode.CONTINUOUS_VSYNC]):
 *
 *  - a continuous [Choreographer] vsync chain is kept alive while frames are flowing. The next
 *    vsync callback is re-posted **before** drawing, so a slow draw/swap can never make the chain
 *    miss a vsync (that was the frame-rate loss of the first one-shot implementation);
 *  - at every vsync the SurfaceTexture is drained (`updateTexImage()` until the timestamp stops
 *    changing), the newest frame is drawn once and `eglSwapBuffers()` is called with **swap
 *    interval 0**, so the swap never blocks waiting for vsync;
 *  - frames drained but superseded by a newer one are counted as coalesced/dropped, and every
 *    frame arrival is counted so the diagnostics can compare arrivals vs presented frames;
 *  - when no frame arrives for [MAX_IDLE_VSYNCS] vsyncs the chain stops (idle: no wake-ups, no
 *    polling); the next frame arrival re-arms it.
 *
 * Device note (Amlogic S4 / Mali-G31 / Android 14): draining the decoder SurfaceTexture only in
 * the vsync callback makes the hardware H.264 decoder drop frames (its output surface queue gets
 * full in bursts), which measured 47-57 fps while the decoder reported 60 fps. The vsync-paced
 * **blocking** swap ([RenderPacingMode.LEGACY_BLOCKING]) was the only strategy that measured
 * ~59.9 fps with 0 late frames and 100% smoothness in 3 repetitions, so it is the default;
 * [RenderPacingMode.IMMEDIATE_NON_BLOCKING] is the low-latency alternative exposed through
 * [setPacing]/`setFramePacing(false)`. The Choreographer chain modes are kept as measured
 * alternatives for other devices ([RenderPacingMode.CONTINUOUS_VSYNC], `..._BLOCKING_SWAP`,
 * `ONE_SHOT_VSYNC`, `EAGER_ACQUIRE_VSYNC_PRESENT`) and are not selected by the UI.
 *
 * Performance notes (phase 2): three pre-compiled programs (copy/color/sharp), full-screen clear
 * skipped while the video covers the whole surface, VBO + cached attribute/viewport/program state,
 * uniforms only when they change, and a CPU-baked quad→texture affine for rotation/mirror/zoom.
 *
 * Steady state per vsync: drain calls, one draw call, one non-blocking swap, plus volatile counter
 * updates. The vsync callback does **no allocation and no logging**; diagnostics are emitted from
 * the statistics thread (see [AirPlayVideoView]).
 */
internal class GlRenderThread(
    private val windowSurface: Surface,
    initialViewWidth: Int,
    initialViewHeight: Int,
    private val counters: FrameCounters,
    private val host: RendererHost,
    private val mainHandler: Handler,
    initialFramePacingEnabled: Boolean = true,
    initialPacingMode: Int = RenderPacingMode.LEGACY_BLOCKING,
) : Thread(THREAD_NAME), SurfaceTexture.OnFrameAvailableListener {

    @Volatile
    private var running = true

    /** Set on the render thread's own [Looper]; thread-safe entry point for wake-ups. */
    @Volatile
    private var renderHandler: Handler? = null

    /** True while Choreographer vsync pacing is enabled (vs legacy blocking). */
    @Volatile
    private var framePacingEnabled = initialFramePacingEnabled

    /** Active pacing strategy ([RenderPacingMode]); readable by the view for diagnostics. */
    @Volatile
    private var pacingMode: Int = RenderPacingMode.sanitize(initialPacingMode)

    @Volatile
    private var viewWidth = initialViewWidth.coerceAtLeast(1)

    @Volatile
    private var viewHeight = initialViewHeight.coerceAtLeast(1)

    private var choreographer: Choreographer? = null

    /** A vsync callback is already scheduled. Render thread only. */
    private var vsyncScheduled = false

    /** Continuous chain armed. Render thread only. */
    private var chainActive = false

    /** Consecutive vsyncs rendered without new input; stops the chain when idle. */
    private var idleVsyncs = 0

    /** A decoded frame is queued in the SurfaceTexture. Render thread only. */
    private var frameAvailable = false

    /** A redraw without a new frame was requested (config/view size change). Render thread only. */
    private var redrawRequested = false

    /** Immediate-render message already queued (fallback / non-Choreographer modes). */
    private var immediateRenderScheduled = false

    /** Last vsync frame timestamp, used for the callback interval histogram. */
    private var lastVsyncFrameTimeNanos = 0L

    /** Newest frame already acquired (updateTexImage done) and waiting for its vsync to present. */
    private var presentPending = false

    /** Lightweight vsync clock (independent of the pacing strategy) for display-time estimation. */
    private var clockActive = false
    private var clockIdleVsyncs = 0
    private var lastClockVsyncNanos = 0L
    private var vsyncPeriodNanos = NOMINAL_VSYNC_NANOS

    private var egl: EglCore? = null
    private var programs: Programs? = null
    private var activeProgram: VideoShaderProgram? = null
    private var textureId = 0
    private var quadBufferId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var decoderSurface: Surface? = null

    private val stMatrix = GlUtil.identityMatrix()
    private val cachedSTMatrix = FloatArray(16)

    // ---------------------------------------------------------------------------------------
    // Cached geometry: ImageTransform.compute() only runs when one of its inputs changes, so
    // the steady state frame loop does not allocate. The geometry carries the quad→canonical
    // texture affine (rotation/flip/crop/zoom/pan already baked into it).
    // ---------------------------------------------------------------------------------------
    private var cachedConfig: ImageConfig? = null
    private var cachedSourceWidth = -1
    private var cachedSourceHeight = -1
    private var cachedViewWidth = -1
    private var cachedViewHeight = -1

    private var viewportX = 0
    private var viewportY = 0
    private var viewportWidth = 1
    private var viewportHeight = 1
    private var uvU0 = 0f
    private var uvU1 = 1f
    private var uvU2 = 0f
    private var uvV0 = 0f
    private var uvV1 = 0f
    private var uvV2 = 1f
    private var geometryIsPixelExact = false
    private var geometryIsFullViewport = false

    // Cached uniform values: uniforms are only uploaded when they really change.
    private var uniformsDirty = true
    private var cachedBrightness = Float.NaN
    private var cachedContrast = Float.NaN
    private var cachedSaturation = Float.NaN
    private var cachedSharpness = Float.NaN

    // The external texture keeps GL_LINEAR filtering: the decoder exposes a YUV texture, and the
    // bilinear tap is what performs the (correct) chroma upsampling.

    @Volatile
    private var diagnosticGeometry = "viewport=unset uv=(0,0,1,1)"

    @Volatile
    private var diagnosticGl = "GL not initialised"

    @Volatile
    private var diagnosticPacing = "not started"

    @Volatile
    private var framesPerDrainLast = 0

    @Volatile
    private var framesPerDrainMax = 0

    // Per render-pass timing accumulators (nanoseconds). Written only by the render thread,
    // read by the statistics thread to expose where a stutter comes from.
    @Volatile
    private var timingDrainNanos = 0L

    @Volatile
    private var timingDrawNanos = 0L

    @Volatile
    private var timingSwapNanos = 0L

    @Volatile
    private var timingRenderPasses = 0L

    // ---------------------------------------------------------------- pacing instrumentation
    // Monotonic totals written by the render thread; the statistics thread computes deltas per
    // 5 s diagnostic window. Used to tell "the callback never fired" from "no frame arrived".
    @Volatile
    private var totalVsyncCallbacks = 0L

    @Volatile
    private var totalVsyncPosts = 0L

    @Volatile
    private var totalVsyncIntervalNanos = 0L

    @Volatile
    private var totalVsyncMaxIntervalNanos = 0L

    @Volatile
    private var totalVsyncLateIntervals = 0L

    @Volatile
    private var totalVsyncVeryLateIntervals = 0L

    @Volatile
    private var totalFrameArrivals = 0L

    @Volatile
    private var totalIdleVsyncs = 0L

    @Volatile
    private var totalSwapSlowCount = 0L

    @Volatile
    private var totalSwapMaxNanos = 0L

    private var hasTextureContent = false
    private var firstFramePresented = false
    private var frameErrorCount = 0
    private var swapErrorCount = 0

    /** SurfaceTexture timestamp of the most recently drained (presented) frame. Render thread. */
    private var latestFrameTimestampNanos = 0L

    // --------------------------------------------------------------------------------- callbacks

    private val vsyncCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            vsyncScheduled = false
            if (!running) return
            totalVsyncCallbacks++
            recordVsyncInterval(frameTimeNanos)
            val hasWork = hasPendingWork()
            if (hasWork) {
                idleVsyncs = 0
            } else {
                idleVsyncs++
                totalIdleVsyncs++
            }
            // Keep the chain alive *before* drawing: a long draw/swap must not be able to lose
            // the next vsync callback (that was the first implementation's frame-rate loss).
            if (usesContinuousChain()) {
                if (hasWork || idleVsyncs < MAX_IDLE_VSYNCS) {
                    scheduleVsync()
                } else {
                    chainActive = false
                }
            }
            if (hasWork) {
                if (pacingMode == RenderPacingMode.EAGER_ACQUIRE_VSYNC_PRESENT) {
                    presentAcquiredFrame()
                } else {
                    renderPendingFrame()
                }
            }
        }
    }

    /**
     * Lightweight Choreographer clock used only to timestamp display vsyncs. It runs while frames
     * are flowing regardless of the pacing mode, so the fluidity metrics can estimate when a frame
     * queued between two vsyncs is actually shown (and to pace the eager-acquire mode).
     */
    private val vsyncClockCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            clockActive = false
            if (!running) return
            val previous = lastClockVsyncNanos
            if (previous != 0L && frameTimeNanos > previous) {
                val interval = frameTimeNanos - previous
                if (interval in MIN_VSYNC_INTERVAL_NANOS..MAX_VSYNC_INTERVAL_NANOS) {
                    // Exponential average: follows a display mode change in a few frames.
                    vsyncPeriodNanos = (vsyncPeriodNanos * 7 + interval) / 8
                }
            }
            lastClockVsyncNanos = frameTimeNanos
            if (frameAvailable || presentPending || redrawRequested) {
                clockIdleVsyncs = 0
            } else {
                clockIdleVsyncs++
            }
            if (clockIdleVsyncs < MAX_IDLE_VSYNCS * 2) {
                scheduleClock()
            }
        }
    }

    private val messageCallback = Handler.Callback { message ->
        when (message.what) {
            MSG_WAKE -> {
                redrawRequested = true
                armRenderer()
                true
            }
            MSG_SET_PACING -> {
                framePacingEnabled = message.arg1 != 0
                pacingMode = RenderPacingMode.sanitize(
                    if (framePacingEnabled) message.arg2 else RenderPacingMode.LEGACY_BLOCKING,
                )
                applyPacingChange()
                true
            }
            MSG_RENDER_NOW -> {
                immediateRenderScheduled = false
                if (running) {
                    renderPendingFrame()
                    if (running && (frameAvailable || redrawRequested)) {
                        scheduleImmediateRender()
                    }
                }
                true
            }
            MSG_QUIT -> {
                running = false
                Looper.myLooper()?.quitSafely()
                true
            }
            else -> false
        }
    }

    // ----------------------------------------------------------------------------------- public

    /** Wakes the render thread up because the view size, video size or config changed. */
    fun wakeUp() {
        renderHandler?.sendEmptyMessage(MSG_WAKE)
    }

    /** Called from the main thread when the SurfaceView is resized. */
    fun onViewSizeChanged(width: Int, height: Int) {
        val newWidth = width.coerceAtLeast(1)
        val newHeight = height.coerceAtLeast(1)
        if (viewWidth == newWidth && viewHeight == newHeight) return
        viewWidth = newWidth
        viewHeight = newHeight
        wakeUp()
    }

    /**
     * Enables/disables vsync pacing and selects the strategy. Thread-safe; the change is applied
     * on the render thread at its next iteration. [mode] is one of [RenderPacingMode]; when
     * [enabled] is false the legacy blocking strategy is used regardless of [mode].
     */
    fun setPacing(enabled: Boolean, mode: Int) {
        val handler = renderHandler
        if (handler == null) {
            framePacingEnabled = enabled
            if (enabled) pacingMode = RenderPacingMode.sanitize(mode)
            return
        }
        handler.obtainMessage(
            MSG_SET_PACING,
            if (enabled) 1 else 0,
            RenderPacingMode.sanitize(mode),
        ).let(handler::sendMessage)
    }

    // -------------------------------------------------------------------- diagnostic snapshots
    // Read from the statistics thread (never from the frame loop). Values are volatile snapshots
    // refreshed only when something actually changes.

    val diagnosticViewWidth: Int get() = viewWidth
    val diagnosticViewHeight: Int get() = viewHeight
    val diagnosticGeometrySummary: String get() = diagnosticGeometry
    val diagnosticGlDescription: String get() = diagnosticGl
    val diagnosticPacingDescription: String get() = diagnosticPacing
    val diagnosticFramesPerDrain: Int get() = framesPerDrainLast
    val diagnosticMaxFramesPerDrain: Int get() = framesPerDrainMax
    val diagnosticDrainNanos: Long get() = timingDrainNanos
    val diagnosticDrawNanos: Long get() = timingDrawNanos
    val diagnosticSwapNanos: Long get() = timingSwapNanos
    val diagnosticRenderPasses: Long get() = timingRenderPasses
    val diagnosticVsyncCallbacks: Long get() = totalVsyncCallbacks
    val diagnosticVsyncPosts: Long get() = totalVsyncPosts
    val diagnosticVsyncIntervalNanos: Long get() = totalVsyncIntervalNanos
    val diagnosticVsyncMaxIntervalNanos: Long get() = totalVsyncMaxIntervalNanos
    val diagnosticVsyncLateIntervals: Long get() = totalVsyncLateIntervals
    val diagnosticVsyncVeryLateIntervals: Long get() = totalVsyncVeryLateIntervals
    val diagnosticFrameArrivals: Long get() = totalFrameArrivals
    val diagnosticIdleVsyncs: Long get() = totalIdleVsyncs
    val diagnosticSwapSlowCount: Long get() = totalSwapSlowCount
    val diagnosticSwapMaxNanos: Long get() = totalSwapMaxNanos

    /**
     * Asks the render thread to stop and waits (briefly) for it, so the EGL surface is destroyed
     * before the Android Surface goes away. Safe to call more than once.
     */
    fun shutdown() {
        running = false
        renderHandler?.sendEmptyMessage(MSG_QUIT)
        if (Thread.currentThread() === this) return
        try {
            join(JOIN_TIMEOUT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (isAlive) {
            Logs.w(TAG, "render thread did not stop within ${JOIN_TIMEOUT_MS}ms")
        }
    }

    // ------------------------------------------------------------------------------- lifecycle

    override fun run() {
        // Choreographer needs a Looper on this thread; the whole render loop is driven by it.
        Looper.prepare()
        val prioritySet = try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            true
        } catch (_: Throwable) {
            false
        }
        if (!prioritySet) {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            } catch (_: Throwable) {
                // Not fatal: just keep the default priority.
            }
        }
        val handler = Handler(Looper.myLooper()!!, messageCallback)
        renderHandler = handler
        Logs.d(TAG, "render thread started (${viewWidth}x$viewHeight, urgentDisplay=$prioritySet)")

        var eglCore: EglCore? = null
        try {
            val core = EglCore()
            eglCore = core
            if (!core.create(windowSurface)) {
                throw IllegalStateException("unable to create the EGL window surface")
            }
            if (!core.makeCurrent()) {
                throw IllegalStateException("eglMakeCurrent failed")
            }
            core.refreshSize()
            if (core.surfaceWidth > 0 && core.surfaceHeight > 0) {
                viewWidth = core.surfaceWidth
                viewHeight = core.surfaceHeight
            }
            choreographer = try {
                Choreographer.getInstance()
            } catch (t: Throwable) {
                Logs.w(TAG, "Choreographer unavailable (${t.javaClass.simpleName}), using legacy pacing")
                null
            }
            if (choreographer == null) {
                pacingMode = RenderPacingMode.LEGACY_BLOCKING
            }
            initGl(core)
            egl = core
            updateSwapInterval()
            diagnosticPacing =
                "${RenderPacingMode.describe(pacingMode)}, swapInterval=${if (desiredSwapInterval() == 0) 0 else 1}"
            Logs.i(TAG, "pacing: $diagnosticPacing")
            deliverDecoderSurface()
            if (!running) {
                handler.sendEmptyMessage(MSG_QUIT)
            } else {
                redrawRequested = true
                scheduleClock()
                armRenderer()
            }
            Looper.loop()
        } catch (t: Throwable) {
            if (running) {
                Logs.e(TAG, "fatal renderer error", t)
                notifyRendererFailed(t)
            } else {
                Logs.d(TAG, "render thread stopped: ${t.javaClass.simpleName}: ${t.message}")
            }
        } finally {
            try {
                choreographer?.removeFrameCallback(vsyncCallback)
            } catch (_: Throwable) {
                // The looper may already be quitting.
            }
            choreographer = null
            renderHandler = null
            releaseGlResources()
            eglCore?.release()
            egl = null
            Logs.d(TAG, "render thread exited")
        }
    }

    private fun usesChoreographer(): Boolean = pacingMode != RenderPacingMode.LEGACY_BLOCKING &&
        pacingMode != RenderPacingMode.IMMEDIATE_NON_BLOCKING

    private fun usesContinuousChain(): Boolean = pacingMode == RenderPacingMode.CONTINUOUS_VSYNC ||
        pacingMode == RenderPacingMode.CONTINUOUS_VSYNC_BLOCKING_SWAP ||
        pacingMode == RenderPacingMode.EAGER_ACQUIRE_VSYNC_PRESENT

    private fun desiredSwapInterval(): Int =
        when (pacingMode) {
            RenderPacingMode.CONTINUOUS_VSYNC,
            RenderPacingMode.IMMEDIATE_NON_BLOCKING,
            RenderPacingMode.ONE_SHOT_VSYNC,
            RenderPacingMode.EAGER_ACQUIRE_VSYNC_PRESENT,
            -> 0
            else -> 1
        }

    /** Applies the EGL swap interval matching the active pacing mode. */
    private fun updateSwapInterval() {
        val core = egl ?: return
        val desired = desiredSwapInterval()
        if (core.setSwapInterval(desired)) {
            diagnosticPacing = "${RenderPacingMode.describe(pacingMode)}, swapInterval=$desired"
        }
    }

    /** Schedules the renderer according to the active pacing mode (called after state changes). */
    private fun armRenderer() {
        if (!running) return
        if (usesChoreographer() && choreographer != null) {
            chainActive = true
            idleVsyncs = 0
            scheduleVsync()
        } else {
            scheduleImmediateRender()
        }
    }

    /** Re-arms the pacing after a mode/pacing change. Render thread only. */
    private fun applyPacingChange() {
        val ch = choreographer
        if (ch != null) {
            try {
                ch.removeFrameCallback(vsyncCallback)
            } catch (_: Throwable) {
                // Nothing scheduled.
            }
        }
        vsyncScheduled = false
        chainActive = false
        idleVsyncs = 0
        updateSwapInterval()
        diagnosticPacing = "${RenderPacingMode.describe(pacingMode)}, swapInterval=${desiredSwapInterval()}"
        Logs.i(TAG, "pacing changed: $diagnosticPacing")
        armRenderer()
    }

    /** Requests the next vsync callback (paced modes). Does nothing on the immediate modes. */
    private fun scheduleVsync() {
        if (!running) return
        if (!usesChoreographer()) return
        if (vsyncScheduled) return
        val ch = choreographer ?: return
        vsyncScheduled = true
        totalVsyncPosts++
        ch.postFrameCallback(vsyncCallback)
    }

    private fun scheduleImmediateRender() {
        if (!running || immediateRenderScheduled) return
        val handler = renderHandler ?: return
        immediateRenderScheduled = true
        handler.sendEmptyMessage(MSG_RENDER_NOW)
    }

    /** The pre-compiled program set plus their locations; released together with the context. */
    private class Programs(
        val copy: VideoShaderProgram,
        val color: VideoShaderProgram,
        val sharp: VideoShaderProgram,
    ) {
        fun release() {
            copy.release()
            color.release()
            sharp.release()
        }
    }

    private fun initGl(eglCore: EglCore) {
        // Fixed pipeline state, configured once for the whole thread lifetime.
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DITHER)
        GLES20.glDisable(GLES20.GL_STENCIL_TEST)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glClearColor(0f, 0f, 0f, 1f)

        programs = Programs(
            copy = VideoShaderProgram.create(VideoShaderProgram.Kind.COPY),
            color = VideoShaderProgram.create(VideoShaderProgram.Kind.COLOR),
            sharp = VideoShaderProgram.create(VideoShaderProgram.Kind.SHARP),
        )

        val textureIds = IntArray(1)
        GLES20.glGenTextures(1, textureIds, 0)
        textureId = textureIds[0]
        if (textureId == 0) {
            throw IllegalStateException("glGenTextures returned 0")
        }
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE,
        )

        // Static quad in a VBO; the attribute pointers (and the 4 vertex attribute arrays) stay
        // valid for the whole thread life, so the frame loop only binds the program and draws.
        quadBufferId = GlUtil.createVertexBuffer(QUAD_DATA)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBufferId)
        GLES20.glEnableVertexAttribArray(GlUtil.ATTRIB_POSITION)
        GLES20.glVertexAttribPointer(
            GlUtil.ATTRIB_POSITION,
            2,
            GLES20.GL_FLOAT,
            false,
            VERTEX_STRIDE_BYTES,
            0,
        )
        GLES20.glEnableVertexAttribArray(GlUtil.ATTRIB_TEX_COORD)
        GLES20.glVertexAttribPointer(
            GlUtil.ATTRIB_TEX_COORD,
            2,
            GLES20.GL_FLOAT,
            false,
            VERTEX_STRIDE_BYTES,
            TEX_COORD_OFFSET_BYTES,
        )
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)

        // Frame notifications are dispatched on this thread's looper: the callback only counts
        // the arrival and (re)arms the pacing, it never does GL work.
        val texture = SurfaceTexture(textureId)
        texture.setOnFrameAvailableListener(this, renderHandler ?: mainHandler)
        surfaceTexture = texture

        diagnosticGl = describeGl(eglCore)
        Logs.i(TAG, "GL initialised: $diagnosticGl")
    }

    private fun describeGl(eglCore: EglCore): String {
        val maxTextureSize = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTextureSize, 0)
        val extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS)
        val externalOes = extensions?.contains("GL_OES_EGL_image_external") == true
        return "ES${eglCore.glVersion} ${eglCore.configDescription} " +
            "vendor=${GLES20.glGetString(GLES20.GL_VENDOR)} " +
            "renderer=${GLES20.glGetString(GLES20.GL_RENDERER)} " +
            "version=${GLES20.glGetString(GLES20.GL_VERSION)} " +
            "maxTexture=${maxTextureSize[0]} externalOes=$externalOes " +
            "window=${eglCore.surfaceWidth}x${eglCore.surfaceHeight} " +
            "programs=copy/color/sharp vbo=true"
    }

    private fun deliverDecoderSurface() {
        if (!running) return
        val texture = surfaceTexture ?: return
        val newSurface = Surface(texture)
        decoderSurface = newSurface
        try {
            host.onDecoderSurfaceReady(this, newSurface)
        } catch (t: Throwable) {
            Logs.e(TAG, "decoder surface callback failed", t)
        }
    }

    private fun releaseGlResources() {
        running = false
        val contextCurrent = egl?.isCurrent == true

        val surface = decoderSurface
        decoderSurface = null
        try {
            surface?.release()
        } catch (t: Throwable) {
            Logs.w(TAG, "decoder Surface release failed: ${t.message}")
        }

        val texture = surfaceTexture
        surfaceTexture = null
        try {
            texture?.setOnFrameAvailableListener(null)
            texture?.release()
        } catch (t: Throwable) {
            Logs.w(TAG, "SurfaceTexture release failed: ${t.message}")
        }

        val programSet = programs
        programs = null
        activeProgram = null
        if (contextCurrent) {
            try {
                programSet?.release()
            } catch (t: Throwable) {
                Logs.w(TAG, "GL program release failed: ${t.message}")
            }
            if (quadBufferId != 0) {
                try {
                    GlUtil.deleteVertexBuffer(quadBufferId)
                } catch (t: Throwable) {
                    Logs.w(TAG, "VBO delete failed: ${t.message}")
                }
            }
            if (textureId != 0) {
                try {
                    val ids = intArrayOf(textureId)
                    GLES20.glDeleteTextures(1, ids, 0)
                } catch (t: Throwable) {
                    Logs.w(TAG, "glDeleteTextures failed: ${t.message}")
                }
            }
        }
        quadBufferId = 0
        textureId = 0
        hasTextureContent = false
        frameAvailable = false
        redrawRequested = false
        vsyncScheduled = false
        chainActive = false
        immediateRenderScheduled = false
    }

    private fun notifyRendererFailed(error: Throwable) {
        mainHandler.post {
            host.onRendererFailed(this, error)
        }
    }

    // ------------------------------------------------------------------------------ frame loop

    /**
     * Renders at most one frame for the current vsync: drains every decoded buffer queued in the
     * SurfaceTexture (only the newest one is presented) and swaps. Must run on the render thread
     * with the EGL context current.
     */
    private fun renderPendingFrame() {
        val hasNewFrame = frameAvailable
        val needsRedraw = redrawRequested
        if (!hasNewFrame && !needsRedraw) return
        frameAvailable = false
        redrawRequested = false

        val passStartNanos = System.nanoTime()
        var consumedFrames = 0
        if (hasNewFrame) {
            consumedFrames = drainFrames()
            if (consumedFrames > 1) {
                // Frames that were queued but replaced by the newest one: never presented.
                counters.onFramesDropped(consumedFrames - 1)
            }
            if (consumedFrames >= MAX_FRAMES_PER_DRAIN) {
                // There may be more buffers still queued: come back immediately.
                frameAvailable = true
            }
        }
        val drainEndNanos = System.nanoTime()
        renderFramePass(presentNewFrame = consumedFrames > 0, passStartNanos = passStartNanos, drainEndNanos = drainEndNanos)
    }

    /**
     * Draws and swaps the current frame. [presentNewFrame] tells the counters whether a decoded
     * frame is actually being shown (vs a redraw of the previous one after a geometry change).
     */
    private fun renderFramePass(
        presentNewFrame: Boolean,
        passStartNanos: Long = System.nanoTime(),
        drainEndNanos: Long = passStartNanos,
    ) {
        try {
            drawFrame()
            val drawEndNanos = System.nanoTime()

            val eglCore = egl ?: return
            val swapped = eglCore.swapBuffers()
            val swapEndNanos = System.nanoTime()
            timingDrainNanos += drainEndNanos - passStartNanos
            timingDrawNanos += drawEndNanos - drainEndNanos
            timingSwapNanos += swapEndNanos - drawEndNanos
            timingRenderPasses++
            val swapNanos = swapEndNanos - drawEndNanos
            if (swapNanos > totalSwapMaxNanos) totalSwapMaxNanos = swapNanos
            if (swapNanos > SWAP_SLOW_NANOS) totalSwapSlowCount++

            if (swapped) {
                swapErrorCount = 0
                if (presentNewFrame) {
                    counters.onFramePresented(
                        swapEndNanos,
                        latestFrameTimestampNanos,
                        estimateDisplayTime(swapEndNanos),
                    )
                    if (!firstFramePresented) {
                        firstFramePresented = true
                        Logs.i(
                            TAG,
                            "first frame presented: view=${viewWidth}x$viewHeight " +
                                "source=${host.videoWidth}x${host.videoHeight} " +
                                "geometry=$diagnosticGeometry pacing=$diagnosticPacing",
                        )
                    }
                }
            } else {
                swapErrorCount++
                Logs.w(TAG, "eglSwapBuffers failed (#$swapErrorCount, ${eglCore.lastError()})")
                if (swapErrorCount >= MAX_CONSECUTIVE_SWAP_ERRORS) {
                    throw IllegalStateException("repeated eglSwapBuffers failures")
                }
            }
            frameErrorCount = 0
        } catch (t: Throwable) {
            if (!running) return
            frameErrorCount++
            Logs.e(TAG, "frame render failed (#$frameErrorCount)", t)
            if (frameErrorCount >= MAX_CONSECUTIVE_FRAME_ERRORS) {
                running = false
                notifyRendererFailed(t)
                renderHandler?.sendEmptyMessage(MSG_QUIT)
            }
        }
    }

    /**
     * Consumes every buffer currently queued in the SurfaceTexture and returns how many were
     * consumed. [SurfaceTexture.getTimestamp] changes on every successful `updateTexImage()` and an
     * update with an empty queue is a harmless no-op that keeps the previous timestamp, so the loop
     * stops as soon as the timestamp stops changing. This keeps the decoder BufferQueue drained and
     * never leaves the last frame queued.
     */
    private fun drainFrames(): Int {
        val texture = surfaceTexture ?: return 0
        var consumed = 0
        try {
            val firstBefore = texture.timestamp
            texture.updateTexImage()
            val firstAfter = texture.timestamp
            if (firstAfter != firstBefore) {
                // Normal case: drain until the timestamp stops changing (one extra no-op probe).
                var previousTimestamp = firstAfter
                consumed = 1
                while (consumed < MAX_FRAMES_PER_DRAIN) {
                    texture.updateTexImage()
                    val timestamp = texture.timestamp
                    if (timestamp == previousTimestamp) break // no queued buffer left
                    previousTimestamp = timestamp
                    consumed++
                }
            } else {
                // Timestamps are unusable (equal PTS): flush a bounded number of buffers blindly.
                repeat(MAX_FRAMES_PER_DRAIN - 1) { texture.updateTexImage() }
                consumed = 1
            }
            texture.getTransformMatrix(stMatrix)
            if (!GlUtil.sameMatrix(stMatrix, cachedSTMatrix)) {
                stMatrix.copyInto(cachedSTMatrix)
                uniformsDirty = true
            }
            latestFrameTimestampNanos = texture.timestamp
            hasTextureContent = true
            counters.onFramesConsumed(consumed)
            framesPerDrainLast = consumed
            if (consumed > framesPerDrainMax) {
                framesPerDrainMax = consumed
            }
        } catch (t: Throwable) {
            hasTextureContent = false
            Logs.w(TAG, "updateTexImage failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        return consumed
    }

    /**
     * Optimized draw path. Everything that can be configured once (blend/depth/stencil state,
     * clear colour, quad VBO, texture binding) already is; per frame this only:
     *  - recomputes the geometry when its inputs changed (and then applies the viewport),
     *  - optionally clears the surface (only when the image does not cover it fully),
     *  - selects one of the three pre-compiled programs,
     *  - uploads uniforms only when their values changed,
     *  - issues a single `glDrawArrays`.
     */
    private fun drawFrame() {
        val programSet = programs ?: return
        if (!hasTextureContent) {
            // No decoded frame yet: keep the surface black until the first frame arrives.
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            return
        }
        val config = host.imageConfig
        val sourceWidth = host.videoWidth
        val sourceHeight = host.videoHeight
        updateGeometry(config, sourceWidth, sourceHeight)

        // The quad writes every pixel of the viewport with an opaque colour, so the full-screen
        // clear is only needed when the image does not cover the whole surface.
        if (!geometryIsFullViewport) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        }

        val brightness = config.brightness.coerceIn(-1f, 1f)
        val contrast = config.contrast.coerceIn(0f, 2f)
        val saturation = config.saturation.coerceIn(0f, 2f)
        val sharpness = config.sharpness.coerceIn(0f, 2f)
        if (brightness != cachedBrightness || contrast != cachedContrast ||
            saturation != cachedSaturation || sharpness != cachedSharpness
        ) {
            cachedBrightness = brightness
            cachedContrast = contrast
            cachedSaturation = saturation
            cachedSharpness = sharpness
            uniformsDirty = true
        }

        // Default settings take the single-fetch copy program; the colour maths and the four
        // unsharp samples only cost anything while the user enables those adjustments.
        val program = when {
            sharpness > 0f -> programSet.sharp
            brightness == 0f && contrast == 1f && saturation == 1f -> programSet.copy
            else -> programSet.color
        }
        if (program !== activeProgram) {
            GLES20.glUseProgram(program.programId)
            activeProgram = program
            uniformsDirty = true
        }
        if (uniformsDirty) {
            applyUniforms(program, brightness, contrast, saturation, sharpness, sourceWidth, sourceHeight)
            uniformsDirty = false
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, QUAD_VERTEX_COUNT)
    }

    private fun applyUniforms(
        program: VideoShaderProgram,
        brightness: Float,
        contrast: Float,
        saturation: Float,
        sharpness: Float,
        sourceWidth: Int,
        sourceHeight: Int,
    ) {
        GLES20.glUniformMatrix4fv(program.uSTMatrix, 1, false, stMatrix, 0)
        GLES20.glUniform3f(program.uUvU, uvU0, uvU1, uvU2)
        GLES20.glUniform3f(program.uUvV, uvV0, uvV1, uvV2)
        GLES20.glUniform1i(program.uTexture, 0)
        if (program.kind != VideoShaderProgram.Kind.COPY) {
            GLES20.glUniform1f(program.uBrightness, brightness)
            GLES20.glUniform1f(program.uContrast, contrast)
            GLES20.glUniform1f(program.uSaturation, saturation)
        }
        if (program.kind == VideoShaderProgram.Kind.SHARP) {
            GLES20.glUniform1f(program.uSharpness, sharpness)
            // One source pixel, mapped into final texture coordinates: the SurfaceTexture
            // transform matrix is affine, so `ST * (base + step) == ST * base + ST * step` and the
            // deltas can be premultiplied on the CPU instead of doing four mat4*vec4 per pixel.
            if (sourceWidth > 0 && sourceHeight > 0) {
                val stepU = 1f / sourceWidth.toFloat()
                val stepV = 1f / sourceHeight.toFloat()
                GLES20.glUniform2f(
                    program.uTexelStepU,
                    stMatrix[0] * stepU,
                    stMatrix[1] * stepU,
                )
                GLES20.glUniform2f(
                    program.uTexelStepV,
                    stMatrix[4] * stepV,
                    stMatrix[5] * stepV,
                )
            } else {
                GLES20.glUniform2f(program.uTexelStepU, 0f, 0f)
                GLES20.glUniform2f(program.uTexelStepV, 0f, 0f)
            }
        }
    }

    private fun updateGeometry(config: ImageConfig, sourceWidth: Int, sourceHeight: Int) {
        if (cachedConfig == config &&
            cachedSourceWidth == sourceWidth &&
            cachedSourceHeight == sourceHeight &&
            cachedViewWidth == viewWidth &&
            cachedViewHeight == viewHeight
        ) {
            return
        }
        val geometry = ImageTransform.compute(config, sourceWidth, sourceHeight, viewWidth, viewHeight)
        viewportX = geometry.viewportX
        viewportY = geometry.viewportY
        viewportWidth = geometry.viewportWidth
        viewportHeight = geometry.viewportHeight
        uvU0 = geometry.uv.uOffset
        uvU1 = geometry.uv.uPerX
        uvU2 = geometry.uv.uPerY
        uvV0 = geometry.uv.vOffset
        uvV1 = geometry.uv.vPerX
        uvV2 = geometry.uv.vPerY

        // ImageTransform works in view pixels with a top-down origin; glViewport is bottom-up.
        val glViewportY = viewHeight - viewportY - viewportHeight
        GLES20.glViewport(viewportX, glViewportY, viewportWidth, viewportHeight)
        geometryIsFullViewport = viewportX == 0 && viewportY == 0 &&
            viewportWidth == viewWidth && viewportHeight == viewHeight

        // Source size as displayed: a quarter turn swaps width and height.
        val quarterTurn = geometry.rotationDegrees == 90 || geometry.rotationDegrees == 270
        val orientedWidth = if (quarterTurn) sourceHeight else sourceWidth
        val orientedHeight = if (quarterTurn) sourceWidth else sourceHeight
        // True when the video is mapped 1:1 to the surface (e.g. 1920x1080 padded on a 1920x1080
        // SurfaceView): viewport covers the whole surface and the full texture is sampled, so no
        // extra scaling/filtering is introduced. Checked in the periodic diagnostics.
        geometryIsPixelExact = orientedWidth > 0 && orientedHeight > 0 &&
            orientedWidth == viewWidth && orientedHeight == viewHeight &&
            geometryIsFullViewport &&
            geometry.u0 == 0f && geometry.v0 == 0f &&
            geometry.u1 == 1f && geometry.v1 == 1f

        cachedConfig = config
        cachedSourceWidth = sourceWidth
        cachedSourceHeight = sourceHeight
        cachedViewWidth = viewWidth
        cachedViewHeight = viewHeight
        uniformsDirty = true

        diagnosticGeometry = "viewport=$viewportX,$viewportY ${viewportWidth}x$viewportHeight " +
            "uv=(${geometry.u0},${geometry.v0},${geometry.u1},${geometry.v1}) " +
            "rotation=${geometry.rotationDegrees} flipH=${geometry.flipHorizontal} " +
            "flipV=${geometry.flipVertical} pixelExact=$geometryIsPixelExact " +
            "fullViewport=$geometryIsFullViewport"
    }

    // ---------------------------------------------------------------------------- frame source

    override fun onFrameAvailable(surfaceTexture: SurfaceTexture?) {
        if (!running) return
        totalFrameArrivals++
        // SurfaceTexture may coalesce this callback when several buffers are already queued; the
        // vsync drain handles that (presenting only the newest buffer).
        frameAvailable = true
        if (pacingMode == RenderPacingMode.EAGER_ACQUIRE_VSYNC_PRESENT) {
            acquireFramesEagerly()
        }
        if (usesChoreographer()) {
            if (usesContinuousChain()) {
                chainActive = true
            }
            scheduleVsync()
        } else {
            scheduleImmediateRender()
        }
    }

    private fun hasPendingWork(): Boolean =
        if (pacingMode == RenderPacingMode.EAGER_ACQUIRE_VSYNC_PRESENT) {
            presentPending || redrawRequested
        } else {
            frameAvailable || redrawRequested
        }

    /**
     * Eager-acquire mode: consumes the queued decoder buffers as soon as the frame available
     * callback fires (releasing the codec output buffers immediately, which is what prevents the
     * Amlogic decoder from dropping frames when the render thread presents only at vsync).
     * Acquiring several frames in a row keeps only the newest one, so the superseded ones are
     * counted as coalesced/dropped.
     */
    private fun acquireFramesEagerly() {
        val hadPending = presentPending
        frameAvailable = false
        val consumed = drainFrames()
        // A callback without a new buffer (SurfaceTexture may dispatch a late/coalesced one) must
        // not discard the frame that is already waiting for its vsync.
        if (consumed <= 0) return
        if (hadPending) {
            // The previous acquired frame is replaced by a newer one before being presented.
            counters.onFramesDropped(1)
        }
        if (consumed > 1) {
            counters.onFramesDropped(consumed - 1)
        }
        presentPending = true
        if (consumed >= MAX_FRAMES_PER_DRAIN) {
            // More buffers may still be queued; request another acquisition pass soon.
            frameAvailable = true
        }
    }

    /** Eager-acquire mode: draws and swaps the already acquired frame in the vsync callback. */
    private fun presentAcquiredFrame() {
        val presentNewFrame = presentPending
        presentPending = false
        redrawRequested = false
        renderFramePass(presentNewFrame)
    }

    private fun scheduleClock() {
        val ch = choreographer ?: return
        if (clockActive || !running) return
        clockActive = true
        ch.postFrameCallback(vsyncClockCallback)
    }

    /**
     * Estimated display time of a frame queued at [swapEndNanos]: the compositor shows it at the
     * first vsync after it was queued. Blocking-swap modes return from `eglSwapBuffers` at vsync,
     * so their swap end already is the display time.
     */
    private fun estimateDisplayTime(swapEndNanos: Long): Long {
        if (desiredSwapInterval() == 1) return swapEndNanos
        val last = lastClockVsyncNanos
        if (last <= 0L || swapEndNanos - last > 2 * vsyncPeriodNanos) return swapEndNanos
        var next = last + vsyncPeriodNanos
        while (next < swapEndNanos) next += vsyncPeriodNanos
        return next
    }

    /** Records the vsync callback cadence for the diagnostics (missed vsync detection). */
    private fun recordVsyncInterval(frameTimeNanos: Long) {
        val previous = lastVsyncFrameTimeNanos
        lastVsyncFrameTimeNanos = frameTimeNanos
        if (previous == 0L || frameTimeNanos <= previous) return
        val interval = frameTimeNanos - previous
        totalVsyncIntervalNanos += interval
        if (interval > totalVsyncMaxIntervalNanos) totalVsyncMaxIntervalNanos = interval
        if (interval > NOMINAL_VSYNC_NANOS * 3 / 2) totalVsyncLateIntervals++
        if (interval > NOMINAL_VSYNC_NANOS * 5 / 2) totalVsyncVeryLateIntervals++
    }

    private companion object {
        const val TAG = "GlRenderThread"
        const val THREAD_NAME = "AirPlay-Render"
        const val JOIN_TIMEOUT_MS = 750L
        const val MAX_CONSECUTIVE_FRAME_ERRORS = 5
        const val MAX_CONSECUTIVE_SWAP_ERRORS = 3
        const val MAX_FRAMES_PER_DRAIN = 8
        const val MAX_IDLE_VSYNCS = 45
        const val SWAP_SLOW_NANOS = 8_000_000L
        const val NOMINAL_VSYNC_NANOS = 16_683_333L
        const val MIN_VSYNC_INTERVAL_NANOS = 8_000_000L
        const val MAX_VSYNC_INTERVAL_NANOS = 25_000_000L
        const val QUAD_VERTEX_COUNT = 4
        const val FLOATS_PER_VERTEX = 4
        const val VERTEX_STRIDE_BYTES = FLOATS_PER_VERTEX * 4
        const val TEX_COORD_OFFSET_BYTES = 2 * 4

        const val MSG_WAKE = 1
        const val MSG_SET_PACING = 2
        const val MSG_RENDER_NOW = 3
        const val MSG_QUIT = 4

        /**
         * Full-screen triangle strip: x, y (clip space) + u, v (quad attribute: canonical texture
         * space, v up). Vertex 0 is the bottom-left corner of the viewport. The rotation/flip/crop
         * window is applied by the vertex shader from the uUvU/uUvV affine uniforms.
         */
        val QUAD_DATA = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
        )

        init {
            check(QUAD_DATA.size == QUAD_VERTEX_COUNT * FLOATS_PER_VERTEX)
        }
    }
}
