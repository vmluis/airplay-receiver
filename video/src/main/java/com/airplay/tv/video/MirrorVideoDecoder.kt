package com.airplay.tv.video

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Process as AndroidProcess
import android.view.Surface
import com.airplay.tv.core.Logs
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

private const val TAG = "VideoDecoder"
private const val MIME_TYPE = "video/avc"

/**
 * Hard cap of the pending input queue: 64 access units is roughly one second at 60 fps. It is
 * deliberately large so the burst a sender produces while MediaCodec is being created (and the
 * initial IDR is being fed) survives without dropping anything.
 */
private const val MAX_PENDING_FRAMES = 64

/** Maximum time the worker sleeps when there is nothing to do, in milliseconds. */
private const val IDLE_WAIT_MS = 2L

/** Timeout used by the worker when asking MediaCodec for an input buffer (avoids busy churn). */
private const val INPUT_TIMEOUT_US = 3_000L

/** Maximum time submitAnnexB() blocks the caller waiting for room when the queue is full. */
private const val SUBMIT_WAIT_NANOS = 200_000_000L

private const val STATS_INTERVAL_MS = 1000L
private const val FPS_WINDOW_NS = 1_000_000_000L
private const val MAX_FPS_SAMPLES = 240
private const val DROP_LOG_INTERVAL_NS = 1_000_000_000L
private const val DIAG_LOG_EVERY_TICKS = 5
private const val BACKPRESSURE_LOG_INTERVAL_NS = 1_000_000_000L
private const val MIN_DIMENSION = 16
private const val MAX_DIMENSION = 4096
private const val DEFAULT_WIDTH = 1920
private const val DEFAULT_HEIGHT = 1080

// MediaFormat keys referenced as strings so this code never touches fields that only exist on
// newer API levels when running on minSdk 23 devices.
private const val KEY_LOW_LATENCY = "low-latency" // MediaFormat.KEY_LOW_LATENCY (API 30)
private const val KEY_PRIORITY = "priority" // MediaFormat.KEY_PRIORITY (API 28)
private const val KEY_CSD_0 = "csd-0"
private const val KEY_CSD_1 = "csd-1"
private const val KEY_CROP_LEFT = "crop-left" // MediaFormat.KEY_CROP_LEFT (API 33)
private const val KEY_CROP_RIGHT = "crop-right"
private const val KEY_CROP_TOP = "crop-top"
private const val KEY_CROP_BOTTOM = "crop-bottom"

private const val NAL_TYPE_SPS = 7
private const val NAL_TYPE_PPS = 8

/** True when the buffer begins with an Annex-B start code (3 or 4 bytes). */
private fun hasStartCodePrefix(data: ByteArray): Boolean {
    if (data.size >= 3 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 1.toByte()) return true
    return data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
        data[2] == 0.toByte() && data[3] == 1.toByte()
}

/** NAL unit type of an Annex-B NAL unit (with or without start code); -1 when empty. */
private fun nalUnitType(nalUnit: ByteArray): Int {
    val header = when {
        nalUnit.size >= 3 && nalUnit[0] == 0.toByte() && nalUnit[1] == 0.toByte() && nalUnit[2] == 1.toByte() -> 3
        nalUnit.size >= 4 && nalUnit[0] == 0.toByte() && nalUnit[1] == 0.toByte() &&
            nalUnit[2] == 0.toByte() && nalUnit[3] == 1.toByte() -> 4
        else -> 0
    }
    if (header >= nalUnit.size) return -1
    return nalUnit[header].toInt() and 0x1F
}

/**
 * Hardware H.264 decoder that renders AirPlay mirroring frames into a [Surface].
 *
 * Design notes:
 *
 *  - MediaCodec runs in synchronous mode on a dedicated thread ("worker") that owns the codec.
 *    The thread drains output buffers first (to keep the pipeline short) and then submits one
 *    access unit at a time. This keeps the decoder independent from the network thread and gives
 *    precise control over `flush()`/`release()`/reconfiguration.
 *  - [submitAnnexB] is called from the network thread. It validates/copies the payload into a
 *    bounded queue (64 access units, ~1 s at 60 fps). When that queue is full it blocks the
 *    caller for at most 200 ms (TCP back-pressure) waiting for the decoder to catch up; only if
 *    no room appears in that window is that single frame discarded and counted in
 *    [VideoDecoderStats.droppedFrames]. Frames are never reordered or mass-discarded: the decoder
 *    always keeps feeding the stream so the reference chain stays intact.
 *  - Frames may be submitted before [configure]: they are kept in the same queue (the burst that
 *    arrives while MediaCodec is being created) and fed in order as soon as the codec is ready.
 *  - A dedicated stats thread pushes a [VideoDecoderStats] snapshot to the listener once per
 *    second. FPS is measured over a trailing 1 s window with [System.nanoTime].
 *  - [configure] is idempotent, [release] is safe to call repeatedly and [configure] can be
 *    called again after [release] to handle reconnections. Resolution changes trigger a full
 *    codec recreation (MediaCodec reconfiguration mid-stream is unreliable across vendors).
 *
 * Threading contract:
 *  - [configure], [flush] and [release] must be driven from a single control thread (typically
 *    the renderer/UI thread). Internal locks also make them safe against the decoder thread but
 *    they can block for the duration of a MediaCodec (re)creation.
 *  - [submitAnnexB] is safe to call from the network thread and never blocks on codec work.
 *    [statsSnapshot] and [setStatsListener] are safe from any thread.
 */
class MirrorVideoDecoder {

    private data class EncodedFrame(
        val data: ByteArray,
        val presentationTimeUs: Long,
        val keyFrame: Boolean,
    )

    // Control lock serialises configure/flush/release. Lock order everywhere:
    // controlLock -> codecLock -> queueLock (and codecLock -> fpsLock from the worker).
    private val controlLock = Any()
    private val codecLock = Any()
    private val queueLock = ReentrantLock()
    private val queueSignal = queueLock.newCondition()
    private val queueNotFull = queueLock.newCondition()
    private val fpsLock = Any()

    // ---- codec session state, guarded by codecLock ----
    private var codec: MediaCodec? = null
    private var codecName: String = ""
    private var worker: Thread? = null
    @Volatile private var workerRunning = false
    private var sessionId = 0
    private var configuredSurface: Surface? = null
    // ---- output surface switching without recreating the codec (app closed/reopened) ----
    // When the activity goes away the codec output is switched to a 1x1 dummy surface and
    // rendering is disabled, but decoding keeps running so the reference frames stay intact.
    // Swapping back to the real surface (MediaCodec.setOutputSurface) resumes instantly instead
    // of waiting for the sender's next keyframe (which showed up as a black screen after
    // closing/reopening the app).
    @Volatile private var renderOutput = true
    @Volatile private var requestedOutputSurface: Surface? = null
    private var appliedOutputSurface: Surface? = null
    private var dummySurfaceTexture: SurfaceTexture? = null
    private var dummySurface: Surface? = null
    private var pendingOutputSurface = false
    private var configuredWidth = 0
    private var configuredHeight = 0
    private var csd0: ByteArray? = null
    private var csd1: ByteArray? = null
    private var inputCapacity = 0
    private var outputWidth = 0
    private var outputHeight = 0
    private var firstInputLogged = false
    private var firstOutputLogged = false

    // ---- bounded input queue, guarded by queueLock ----
    private val pending = ArrayDeque<EncodedFrame>()

    // ---- counters ----
    private val decodedFrames = AtomicLong(0)
    private val droppedFrames = AtomicLong(0)
    private val frameTimestamps = ArrayDeque<Long>()

    // Input is accepted from construction so the initial burst is not lost while the decoder is
    // being configured. release()/fatal errors set it to false until the next configure().
    @Volatile private var acceptInput = true
    @Volatile private var lastDropLogNanos = 0L
    @Volatile private var lastBackpressureLogNanos = 0L

    // ---- stats listener/thread ----
    @Volatile private var statsListener: ((VideoDecoderStats) -> Unit)? = null
    @Volatile private var statsThreadRunning = false
    private var statsThread: Thread? = null

    /**
     * Creates (or reuses) a hardware H.264 decoder that renders into [surface].
     *
     * @param surface output surface owned by the caller; it must stay valid until [release].
     * @param width coded width hint for the first frame, used for `KEY_WIDTH` and CSD validation.
     * @param height coded height hint for the first frame.
     * @param spsPpsAnnexB optional Annex-B buffer carrying SPS/PPS NAL units. When present they
     *   are passed as `csd-0`/`csd-1`; SPS/PPS sent in-band are always tolerated as well.
     * @return true when the decoder is running and ready for [submitAnnexB].
     */
    fun configure(surface: Surface, width: Int, height: Int, spsPpsAnnexB: ByteArray? = null): Boolean {
        if (!surface.isValid) {
            Logs.e(TAG, "configure() rejected: Surface is no longer valid")
            return false
        }
        val requestedWidth = if (width > 0) width.coerceIn(MIN_DIMENSION, MAX_DIMENSION) else DEFAULT_WIDTH
        val requestedHeight = if (height > 0) height.coerceIn(MIN_DIMENSION, MAX_DIMENSION) else DEFAULT_HEIGHT
        if (requestedWidth != width || requestedHeight != height) {
            Logs.w(TAG, "configure(): size hints ${width}x${height} clamped/replaced by ${requestedWidth}x${requestedHeight}")
        }
        val parsedCsd = extractCsd(spsPpsAnnexB)
        val spsDimensions = H264SpsParser.parseDimensions(parsedCsd.first ?: ByteArray(0))
        if (spsDimensions != null &&
            (spsDimensions.first != requestedWidth || spsDimensions.second != requestedHeight)
        ) {
            Logs.w(
                TAG,
                "SPS is ${spsDimensions.first}x${spsDimensions.second} but configure() was called " +
                    "with ${requestedWidth}x${requestedHeight}; using the configure hint for KEY_WIDTH/KEY_HEIGHT",
            )
        }

        synchronized(controlLock) {
            // Accept and queue frames during codec creation/reconfiguration: the burst that
            // arrives between stream start and "codec ready" must not be lost.
            acceptInput = true
            synchronized(codecLock) {
                val active = codec != null && workerRunning
                val csdMatches = spsPpsAnnexB == null ||
                    sameCsd(parsedCsd.first, parsedCsd.second, csd0, csd1)
                if (active &&
                    configuredSurface === surface &&
                    configuredWidth == requestedWidth &&
                    configuredHeight == requestedHeight &&
                    csdMatches
                ) {
                    return true
                }
                if (spsPpsAnnexB != null && parsedCsd.first != null && parsedCsd.second != null) {
                    csd0 = parsedCsd.first
                    csd1 = parsedCsd.second
                }
            }

            val wasActive = synchronized(codecLock) { codec != null || workerRunning }
            Logs.i(
                TAG,
                "configure(): ${requestedWidth}x${requestedHeight}, surface=${surface.hashCode()}, " +
                    "spsPps=${spsPpsAnnexB?.size ?: 0} B",
            )

            stopCodecSession()
            if (wasActive) {
                // Mid-stream reconfigure (resolution/surface change): the queued frames belong to
                // the previous codec/stream, restart from what the sender sends next.
                discardPending("reconfigure")
            } else {
                val preQueued = withQueueLock { pending.size }
                if (preQueued > 0) {
                    Logs.i(TAG, "configure(): keeping $preQueued pre-queued frame(s) for the new codec")
                }
            }
            synchronized(fpsLock) { frameTimestamps.clear() }

            val currentCsd: Pair<ByteArray?, ByteArray?>
            synchronized(codecLock) { currentCsd = csd0 to csd1 }

            val started = startCodecSession(
                surface = surface,
                width = requestedWidth,
                height = requestedHeight,
                sps = currentCsd.first,
                pps = currentCsd.second,
            )
            if (started) startStatsThread()
            return started
        }
    }

    /**
     * Queues one Annex-B access unit (may contain several NAL units: SPS + PPS + SEI + IDR...).
     *
     * Safe to call from the network thread. When the bounded queue is full this method blocks the
     * caller for at most 200 ms (back-pressure on the TCP reader); if no room is freed in that
     * window only this frame is discarded and counted in [VideoDecoderStats.droppedFrames].
     * Frames submitted before [configure] are kept and fed once the codec is ready.
     *
     * @param data Annex-B elementary stream data beginning with a start code.
     * @param presentationTimeUs presentation timestamp in microseconds.
     */
    /**
     * Keeps the decoder (and its reference frames) alive while the UI surface is gone and swaps
     * the codec output back when it returns.
     *
     * - `null`: switch the codec output to a tiny dummy surface and stop rendering frames. The
     *   worker keeps decoding/dropping frames, so the H.264 reference chain is preserved.
     * - real surface: request a swap to that surface and re-enable rendering. The next decoded
     *   frame can be displayed immediately (no decoder recreation, no keyframe wait).
     *
     * Only meaningful while a codec session is running ([configure] was called, no [release]).
     * Safe from the UI thread, serialised with configure/flush/release.
     */
    fun setOutputSurface(surface: Surface?) {
        synchronized(controlLock) {
            if (surface == null) {
                renderOutput = false
                requestedOutputSurface = obtainDummySurface()
                pendingOutputSurface = true
                Logs.i(TAG, "Output surface detached: decoding continues, rendering paused")
            } else {
                if (!surface.isValid) {
                    Logs.w(TAG, "setOutputSurface ignored: Surface is no longer valid")
                    return
                }
                renderOutput = true
                requestedOutputSurface = surface
                pendingOutputSurface = true
                Logs.i(TAG, "Output surface requested for attach: ${surface.hashCode()}")
            }
        }
    }

    /** Lazily creates the 1x1 surface used while the UI surface is detached. */
    private fun obtainDummySurface(): Surface {
        dummySurface?.let { return it }
        val texture = SurfaceTexture(0)
        texture.setDefaultBufferSize(1, 1)
        val surface = Surface(texture)
        dummySurfaceTexture = texture
        dummySurface = surface
        return surface
    }

    private fun releaseDummySurface() {
        requestedOutputSurface = null
        appliedOutputSurface = null
        pendingOutputSurface = false
        renderOutput = true
        runCatching { dummySurface?.release() }
        dummySurface = null
        runCatching { dummySurfaceTexture?.release() }
        dummySurfaceTexture = null
    }

    fun submitAnnexB(data: ByteArray, presentationTimeUs: Long) {
        if (data.isEmpty()) return
        if (!acceptInput) {
            droppedFrames.incrementAndGet()
            maybeLogDrops()
            return
        }
        // Defensive: the protocol layer converts AVCC to Annex-B, but if a raw NAL unit or an
        // AVCC payload slips through, normalise it here instead of feeding garbage to the codec.
        val annexB = if (hasStartCodePrefix(data)) data else NalUnits.avccToAnnexB(data)
        val frame = EncodedFrame(
            data = annexB.copyOf(),
            presentationTimeUs = presentationTimeUs.coerceAtLeast(0L),
            keyFrame = NalUnits.isKeyFrame(annexB),
        )
        var accepted = false
        withQueueLock {
            if (pending.size >= MAX_PENDING_FRAMES) {
                maybeLogBackpressure()
                var remaining = SUBMIT_WAIT_NANOS
                while (pending.size >= MAX_PENDING_FRAMES && remaining > 0L && acceptInput) {
                    remaining = try {
                        queueNotFull.awaitNanos(remaining)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        0L
                    }
                }
            }
            if (acceptInput && pending.size < MAX_PENDING_FRAMES) {
                pending.addLast(frame)
                queueSignal.signalAll()
                accepted = true
            }
        }
        if (!accepted) {
            droppedFrames.incrementAndGet()
            maybeLogDrops()
        }
    }

    /**
     * Drops every queued access unit and resets the codec pipeline. Called when the sender seeks,
     * reconnects or changes parameters; the codec itself is kept configured.
     */
    fun flush() {
        synchronized(controlLock) {
            discardPending("flush")
            synchronized(codecLock) {
                val activeCodec = codec
                if (activeCodec != null) {
                    try {
                        activeCodec.flush()
                        // Synchronous codecs return to the Flushed sub-state and must be started
                        // again before new input buffers are queued.
                        activeCodec.start()
                        Logs.i(TAG, "Decoder flushed")
                    } catch (t: Throwable) {
                        Logs.w(TAG, "flush() failed: ${t.javaClass.simpleName}: ${t.message}")
                    }
                }
            }
            synchronized(fpsLock) { frameTimestamps.clear() }
        }
    }

    /**
     * Stops the decode thread and releases the MediaCodec. Counters are preserved, and
     * [configure] can be called again afterwards to open a new streaming session.
     */
    fun release() {
        renderOutput = false
        synchronized(controlLock) {
            val hadSession: Boolean
            synchronized(codecLock) { hadSession = codec != null }
            acceptInput = false
            signalQueueWaiters()
            stopCodecSession()
            discardPending("release")
            stopStatsThread()
            synchronized(codecLock) {
                configuredSurface = null
                configuredWidth = 0
                configuredHeight = 0
                csd0 = null
                csd1 = null
                codecName = ""
                outputWidth = 0
                outputHeight = 0
                inputCapacity = 0
            }
            synchronized(fpsLock) { frameTimestamps.clear() }
            if (hadSession) {
                Logs.i(
                    TAG,
                    "release(): decoder released (decoded=${decodedFrames.get()}, dropped=${droppedFrames.get()})",
                )
            } else {
                Logs.d(TAG, "release(): no active decoder")
            }
        }
    }

    /** Returns a consistent snapshot of the decoder counters; safe to call from any thread. */
    fun statsSnapshot(): VideoDecoderStats {
        val width: Int
        val height: Int
        synchronized(codecLock) {
            width = if (outputWidth > 0) outputWidth else configuredWidth
            height = if (outputHeight > 0) outputHeight else configuredHeight
        }
        return VideoDecoderStats(
            fps = currentFps(),
            decodedFrames = decodedFrames.get(),
            droppedFrames = droppedFrames.get(),
            width = width,
            height = height,
            mime = MIME_TYPE,
        )
    }

    /**
     * Installs a listener invoked roughly once per second from a dedicated stats thread. Pass
     * `null` to remove it. The listener runs on the stats thread: it must be quick and must not
     * call [release] or [configure].
     */
    fun setStatsListener(listener: ((VideoDecoderStats) -> Unit)?) {
        statsListener = listener
    }

    // ---------------------------------------------------------------------------------------
    // Codec session lifecycle
    // ---------------------------------------------------------------------------------------

    /** Tears down the current MediaCodec + worker. Caller must hold [controlLock]. */
    private fun stopCodecSession() {
        val workerToJoin: Thread?
        synchronized(codecLock) {
            workerRunning = false
            sessionId++
            workerToJoin = worker
            worker = null
            val activeCodec = codec
            codec = null
            if (activeCodec != null) {
                runCatching { activeCodec.stop() }.onFailure {
                    Logs.w(TAG, "codec.stop() failed: ${it.javaClass.simpleName}: ${it.message}")
                }
                runCatching { activeCodec.release() }.onFailure {
                    Logs.w(TAG, "codec.release() failed: ${it.javaClass.simpleName}: ${it.message}")
                }
            }
            configuredSurface = null
            appliedOutputSurface = null
            requestedOutputSurface = null
            pendingOutputSurface = false
            renderOutput = true
            configuredWidth = 0
            configuredHeight = 0
            inputCapacity = 0
        }
        signalQueueWaiters()
        if (workerToJoin != null) {
            workerToJoin.interrupt()
            try {
                workerToJoin.join(500)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (workerToJoin.isAlive) Logs.w(TAG, "Decoder worker did not stop within 500 ms")
        }
        releaseDummySurface()
    }

    /** Creates, configures and starts a fresh MediaCodec + worker. Caller holds [controlLock]. */
    private fun startCodecSession(
        surface: Surface,
        width: Int,
        height: Int,
        sps: ByteArray?,
        pps: ByteArray?,
    ): Boolean {
        val startNanos = System.nanoTime()
        var newCodec: MediaCodec? = null
        var lastError: Throwable? = null
        // First attempt requests low latency/realtime hints; some vendor codecs reject them, in
        // which case we retry with a plain video/avc format.
        for (withLatencyTuning in booleanArrayOf(true, false)) {
            var candidate: MediaCodec? = null
            try {
                val created = createAvcDecoder()
                candidate = created
                val format = buildFormat(width, height, sps, pps, withLatencyTuning)
                created.configure(format, surface, null, 0)
                created.start()
                newCodec = created
                break
            } catch (t: Throwable) {
                lastError = t
                if (withLatencyTuning) {
                    Logs.w(
                        TAG,
                        "First MediaCodec configuration attempt failed " +
                            "(${t.javaClass.simpleName}: ${t.message}); retrying without latency tuning",
                    )
                }
                candidate?.let { failed ->
                    runCatching { failed.stop() }
                    runCatching { failed.release() }
                }
            }
        }
        val startedCodec = newCodec
        if (startedCodec == null) {
            val cause = lastError
            if (cause != null) {
                Logs.e(TAG, "Failed to initialise H.264 MediaCodec", cause)
            } else {
                Logs.e(TAG, "Failed to initialise H.264 MediaCodec")
            }
            return false
        }

        synchronized(codecLock) {
            codec = startedCodec
            codecName = startedCodec.name ?: "unknown"
            configuredSurface = surface
            appliedOutputSurface = surface
            requestedOutputSurface = null
            pendingOutputSurface = false
            renderOutput = true
            configuredWidth = width
            configuredHeight = height
            outputWidth = width
            outputHeight = height
            inputCapacity = 0
            firstInputLogged = false
            firstOutputLogged = false
            sessionId++
            val currentSession = sessionId
            val workerThread = Thread(
                { codecLoop(currentSession, startedCodec) },
                "MirrorVideoDecoder-codec",
            )
            workerThread.isDaemon = true
            worker = workerThread
            workerRunning = true
            acceptInput = true
            workerThread.start()
        }
        val startupMs = (System.nanoTime() - startNanos) / 1_000_000.0
        Logs.i(
            TAG,
            "H.264 decoder ready: $codecName ${width}x${height} " +
                "csd0=${sps?.size ?: 0} B csd1=${pps?.size ?: 0} B " +
                "startup=${String.format(Locale.US, "%.0f", startupMs)} ms",
        )
        return true
    }

    private fun createAvcDecoder(): MediaCodec {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                val hardware = codecList.codecInfos.firstOrNull { info ->
                    !info.isEncoder &&
                        !info.name.contains(".secure", ignoreCase = true) &&
                        info.isHardwareAccelerated &&
                        info.supportedTypes.any { it.equals(MIME_TYPE, ignoreCase = true) }
                }
                if (hardware != null) return MediaCodec.createByCodecName(hardware.name)
            } catch (t: Throwable) {
                Logs.w(
                    TAG,
                    "Hardware decoder selection failed (${t.javaClass.simpleName}: ${t.message}); using default",
                )
            }
        }
        return MediaCodec.createDecoderByType(MIME_TYPE)
    }

    private fun buildFormat(
        width: Int,
        height: Int,
        sps: ByteArray?,
        pps: ByteArray?,
        withLatencyTuning: Boolean,
    ): MediaFormat {
        val format = MediaFormat.createVideoFormat(MIME_TYPE, width, height)
        if (sps != null) format.setByteBuffer(KEY_CSD_0, ByteBuffer.wrap(sps))
        if (pps != null) format.setByteBuffer(KEY_CSD_1, ByteBuffer.wrap(pps))
        if (withLatencyTuning) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { format.setInteger(KEY_LOW_LATENCY, 1) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { format.setInteger(KEY_PRIORITY, 0) }
            }
        }
        return format
    }

    /** Marks the session as unusable after a fatal MediaCodec error; caller must reconfigure. */
    private fun markSessionFailed(session: Int, failedCodec: MediaCodec) {
        synchronized(codecLock) {
            if (sessionId != session || codec !== failedCodec) return
            acceptInput = false
            workerRunning = false
            runCatching { failedCodec.stop() }
            runCatching { failedCodec.release() }
            codec = null
            worker = null
            configuredSurface = null
            inputCapacity = 0
        }
        signalQueueWaiters()
        Logs.e(TAG, "Decoder session stopped after a fatal error; call configure() to recover")
    }

    // ---------------------------------------------------------------------------------------
    // Decode thread
    // ---------------------------------------------------------------------------------------

    private fun codecLoop(session: Int, activeCodec: MediaCodec) {
        runCatching { AndroidProcess.setThreadPriority(AndroidProcess.THREAD_PRIORITY_DISPLAY) }
        val bufferInfo = MediaCodec.BufferInfo()
        while (true) {
            if (!workerRunning) return
            var worked = false
            try {
                synchronized(codecLock) {
                    if (!workerRunning || sessionId != session || codec !== activeCodec) return
                    applyRequestedOutputSurface(activeCodec, session)
                    worked = drainOutputLocked(activeCodec, bufferInfo)
                    if (feedOneLocked(activeCodec)) worked = true
                }
            } catch (t: IllegalStateException) {
                Logs.e(TAG, "MediaCodec state error in decode loop", t)
                markSessionFailed(session, activeCodec)
                return
            } catch (t: Throwable) {
                Logs.e(TAG, "Decode loop failure", t)
                markSessionFailed(session, activeCodec)
                return
            }
            if (!worked) {
                queueLock.lock()
                try {
                    if (workerRunning) {
                        try {
                            queueSignal.await(IDLE_WAIT_MS, TimeUnit.MILLISECONDS)
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return
                        }
                    }
                } finally {
                    queueLock.unlock()
                }
            }
        }
    }

    /** Applies a surface swap requested by the UI thread between two output buffers. */
    private fun applyRequestedOutputSurface(activeCodec: MediaCodec, session: Int) {
        if (!pendingOutputSurface) return
        pendingOutputSurface = false
        val requested = requestedOutputSurface ?: return
        if (requested === appliedOutputSurface) return
        try {
            activeCodec.setOutputSurface(requested)
            appliedOutputSurface = requested
            Logs.i(TAG, "Output surface switched (${if (renderOutput) "screen" else "detached"})")
        } catch (t: Throwable) {
            Logs.e(TAG, "setOutputSurface failed; disabling rendering", t)
            renderOutput = false
            pendingOutputSurface = false
            if (t is IllegalStateException) markSessionFailed(session, activeCodec)
        }
    }

    /** Releases every pending output buffer. Returns true when at least one buffer was handled. */
    @Suppress("DEPRECATION")
    private fun drainOutputLocked(activeCodec: MediaCodec, info: MediaCodec.BufferInfo): Boolean {
        var worked = false
        while (true) {
            val outputIndex = activeCodec.dequeueOutputBuffer(info, 0)
            when {
                outputIndex >= 0 -> {
                    // CSD buffers must never be rendered; every other buffer is a frame and is
                    // released with render=true immediately (no extra queueing: lowest latency).
                    val isCodecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val isEndOfStream = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val render = !isCodecConfig && renderOutput
                    val released = runCatching { activeCodec.releaseOutputBuffer(outputIndex, render) }
                    if (released.isFailure) {
                        // The UI surface may be destroyed a few ms before the controller calls
                        // setOutputSurface(null): drop frames until the dummy surface is applied.
                        renderOutput = false
                        Logs.w(TAG, "releaseOutputBuffer failed; rendering paused until surface swap")
                    } else if (render) {
                        onFrameRenderedLocked()
                    }
                    if (isEndOfStream) Logs.i(TAG, "Decoder reported end of stream")
                    worked = true
                }
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    applyOutputFormatLocked(activeCodec.outputFormat)
                    worked = true
                }
                outputIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                    // Deprecated since API 21; keep draining.
                }
                else -> return worked // INFO_TRY_AGAIN_LATER
            }
        }
    }

    /** Submits at most one queued access unit. Returns true when the queue/codec made progress. */
    private fun feedOneLocked(activeCodec: MediaCodec): Boolean {
        val frame = takeFrame() ?: return false
        if (inputCapacity in 1 until frame.data.size) {
            // Known codec limitation: this access unit can never fit, drop it before dequeuing.
            droppedFrames.incrementAndGet()
            maybeLogDrops()
            return true
        }
        // Small timeout instead of 0: gives the codec a chance to recycle an input buffer without
        // burning CPU spinning, still well below one frame interval.
        val inputIndex = activeCodec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (inputIndex < 0) {
            // No free input buffer right now: preserve ordering and try again shortly.
            withQueueLock { pending.addFirst(frame) }
            return false
        }
        val inputBuffer = activeCodec.getInputBuffer(inputIndex)
        if (inputBuffer == null) {
            withQueueLock { pending.addFirst(frame) }
            return false
        }
        inputBuffer.clear()
        val capacity = inputBuffer.remaining()
        if (capacity < frame.data.size) {
            inputCapacity = capacity
            droppedFrames.incrementAndGet()
            maybeLogDrops()
            Logs.w(TAG, "Access unit of ${frame.data.size} B does not fit in a $capacity B input buffer; dropped")
            runCatching { activeCodec.queueInputBuffer(inputIndex, 0, 0, frame.presentationTimeUs, 0) }
            return true
        }
        inputBuffer.put(frame.data)
        activeCodec.queueInputBuffer(inputIndex, 0, frame.data.size, frame.presentationTimeUs, 0)
        if (inputCapacity == 0 || capacity < inputCapacity) inputCapacity = capacity
        if (!firstInputLogged) {
            firstInputLogged = true
            Logs.i(
                TAG,
                "First access unit queued: ${frame.data.size} B key=${frame.keyFrame} " +
                    "ptsUs=${frame.presentationTimeUs}",
            )
        }
        return true
    }

    private fun onFrameRenderedLocked() {
        decodedFrames.incrementAndGet()
        synchronized(fpsLock) {
            val now = System.nanoTime()
            frameTimestamps.addLast(now)
            while (frameTimestamps.isNotEmpty() && now - frameTimestamps.first() > FPS_WINDOW_NS) {
                frameTimestamps.removeFirst()
            }
            while (frameTimestamps.size > MAX_FPS_SAMPLES) frameTimestamps.removeFirst()
        }
        if (!firstOutputLogged) {
            firstOutputLogged = true
            Logs.i(TAG, "First frame decoded and rendered (output ${outputWidth}x${outputHeight})")
        }
    }

    private fun applyOutputFormatLocked(format: MediaFormat?) {
        if (format == null) return
        val rawWidth = format.intOrNull(MediaFormat.KEY_WIDTH) ?: return
        val rawHeight = format.intOrNull(MediaFormat.KEY_HEIGHT) ?: return
        if (rawWidth <= 0 || rawHeight <= 0) return
        var width = rawWidth
        var height = rawHeight
        val cropLeft = format.intOrNull(KEY_CROP_LEFT)
        val cropRight = format.intOrNull(KEY_CROP_RIGHT)
        val cropTop = format.intOrNull(KEY_CROP_TOP)
        val cropBottom = format.intOrNull(KEY_CROP_BOTTOM)
        if (cropLeft != null && cropRight != null && cropTop != null && cropBottom != null &&
            cropRight >= cropLeft && cropBottom >= cropTop
        ) {
            width = cropRight - cropLeft + 1
            height = cropBottom - cropTop + 1
        }
        if (width <= 0 || height <= 0) return
        if (width != outputWidth || height != outputHeight) {
            outputWidth = width
            outputHeight = height
            Logs.i(TAG, "Output format changed: ${width}x${height}")
        }
    }

    private fun MediaFormat.intOrNull(key: String): Int? = try {
        if (containsKey(key)) getInteger(key) else null
    } catch (t: Throwable) {
        null
    }

    // ---------------------------------------------------------------------------------------
    // Input queue helpers
    // ---------------------------------------------------------------------------------------

    /** Pops the next frame in decode order, waking any producer blocked on a full queue. */
    private fun takeFrame(): EncodedFrame? = withQueueLock {
        val frame = pending.removeFirstOrNull()
        if (frame != null) queueNotFull.signalAll()
        frame
    }

    /** Runs [block] under the input queue lock. The block may return non locally. */
    private inline fun <T> withQueueLock(block: () -> T): T {
        queueLock.lock()
        try {
            return block()
        } finally {
            queueLock.unlock()
        }
    }

    private fun signalQueueWaiters() {
        queueLock.lock()
        try {
            queueSignal.signalAll()
            queueNotFull.signalAll()
        } finally {
            queueLock.unlock()
        }
    }

    private fun discardPending(reason: String) {
        var discarded = 0
        withQueueLock {
            discarded = pending.size
            pending.clear()
            queueSignal.signalAll()
            queueNotFull.signalAll()
        }
        if (discarded > 0) {
            droppedFrames.addAndGet(discarded.toLong())
            Logs.d(TAG, "Discarded $discarded queued frame(s): $reason")
        }
    }

    private fun maybeLogBackpressure() {
        val now = System.nanoTime()
        if (now - lastBackpressureLogNanos >= BACKPRESSURE_LOG_INTERVAL_NS) {
            lastBackpressureLogNanos = now
            Logs.w(
                TAG,
                "Input queue full (${MAX_PENDING_FRAMES} frames); back-pressuring the stream reader",
            )
        }
    }

    private fun maybeLogDrops() {
        val now = System.nanoTime()
        if (now - lastDropLogNanos >= DROP_LOG_INTERVAL_NS) {
            lastDropLogNanos = now
            Logs.w(TAG, "Dropping mirroring frames; total dropped=${droppedFrames.get()}")
        }
    }

    // ---------------------------------------------------------------------------------------
    // Statistics
    // ---------------------------------------------------------------------------------------

    private fun currentFps(): Double = synchronized(fpsLock) {
        val now = System.nanoTime()
        while (frameTimestamps.isNotEmpty() && now - frameTimestamps.first() > FPS_WINDOW_NS) {
            frameTimestamps.removeFirst()
        }
        frameTimestamps.size.toDouble()
    }

    /** Starts the 1 Hz stats thread. Caller must hold [controlLock]. */
    private fun startStatsThread() {
        if (statsThread?.isAlive == true) return
        statsThreadRunning = true
        val thread = Thread(
            Runnable {
                var ticks = 0
                while (statsThreadRunning) {
                    try {
                        Thread.sleep(STATS_INTERVAL_MS)
                    } catch (e: InterruptedException) {
                        break
                    }
                    if (!statsThreadRunning) break
                    ticks++
                    val snapshot = statsSnapshot()
                    if (ticks % DIAG_LOG_EVERY_TICKS == 0) logDiagnostics(snapshot)
                    val listener = statsListener ?: continue
                    try {
                        listener(snapshot)
                    } catch (t: Throwable) {
                        Logs.w(TAG, "Stats listener failed: ${t.javaClass.simpleName}: ${t.message}")
                    }
                }
            },
            "MirrorVideoDecoder-stats",
        )
        thread.isDaemon = true
        statsThread = thread
        thread.start()
    }

    /**
     * Emits a compact health line every 5 s: decoded FPS, cumulative counters, queue depth,
     * MediaCodec input buffer size and the current output resolution. Used to diagnose real
     * device sessions from `adb logcat` / the in-app log ring.
     */
    private fun logDiagnostics(snapshot: VideoDecoderStats) {
        // Note: read each guarded block sequentially (never nest queueLock with codecLock).
        val queueDepth = withQueueLock { pending.size }
        val capacity: Int
        val width: Int
        val height: Int
        synchronized(codecLock) {
            capacity = inputCapacity
            width = outputWidth
            height = outputHeight
        }
        Logs.i(
            TAG,
            "diag decodedFps=${String.format(Locale.US, "%.1f", snapshot.fps)} " +
                "decodedFrames=${snapshot.decodedFrames} droppedFrames=${snapshot.droppedFrames} " +
                "queueDepth=$queueDepth/$MAX_PENDING_FRAMES inputCapacity=$capacity " +
                "output=${width}x$height",
        )
    }

    /** Stops the stats thread. Caller must hold [controlLock]. */
    private fun stopStatsThread() {
        statsThreadRunning = false
        val thread = statsThread
        statsThread = null
        if (thread != null) {
            thread.interrupt()
            try {
                thread.join(500)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // CSD handling
    // ---------------------------------------------------------------------------------------

    /**
     * Extracts the SPS/PPS pair from the optional Annex-B [spsPpsAnnexB] buffer and builds the
     * `csd-0`/`csd-1` payloads expected by MediaCodec (start code prefixed NAL units).
     */
    private fun extractCsd(spsPpsAnnexB: ByteArray?): Pair<ByteArray?, ByteArray?> {
        if (spsPpsAnnexB == null || spsPpsAnnexB.isEmpty()) return null to null
        val annexB = if (hasStartCodePrefix(spsPpsAnnexB)) {
            spsPpsAnnexB
        } else {
            NalUnits.avccToAnnexB(spsPpsAnnexB)
        }
        val spsUnits = ArrayList<ByteArray>(1)
        val ppsUnits = ArrayList<ByteArray>(1)
        for (nalUnit in NalUnits.split(annexB)) {
            when (nalUnitType(nalUnit)) {
                NAL_TYPE_SPS -> spsUnits.add(nalUnit)
                NAL_TYPE_PPS -> ppsUnits.add(nalUnit)
            }
        }
        if (spsUnits.isEmpty() || ppsUnits.isEmpty()) {
            Logs.w(TAG, "spsPpsAnnexB provided (${spsPpsAnnexB.size} B) but no SPS/PPS pair found; relying on in-band NAL units")
            return null to null
        }
        // The most recent parameter set wins: a reconnecting sender may put several SPS/PPS
        // pairs in the same buffer and only the last one describes the new stream.
        val sps = spsUnits.last()
        val pps = ppsUnits.last()
        if (spsUnits.size > 1 || ppsUnits.size > 1) {
            Logs.i(TAG, "CSD buffer carried ${spsUnits.size} SPS / ${ppsUnits.size} PPS; using the most recent pair")
        }
        H264SpsParser.parseProfileLevel(sps)?.let { (profile, compatibility, level) ->
            val dimensions = H264SpsParser.parseDimensions(sps)
            Logs.i(
                TAG,
                "CSD: profile=$profile compat=$compatibility level=$level " +
                    "dims=${dimensions?.first ?: 0}x${dimensions?.second ?: 0} " +
                    "sps=${sps.size} B pps=${pps.size} B",
            )
        }
        return sps to pps
    }

    private fun sameCsd(a0: ByteArray?, a1: ByteArray?, b0: ByteArray?, b1: ByteArray?): Boolean {
        if (a0 == null && a1 == null && b0 == null && b1 == null) return true
        if (a0 == null || a1 == null || b0 == null || b1 == null) return false
        return a0.contentEquals(b0) && a1.contentEquals(b1)
    }
}
