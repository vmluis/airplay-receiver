package com.airplay.tv.app

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.KeyEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import com.airplay.tv.app.playback.PlaybackState
import com.airplay.tv.app.settings.FramePacingStore
import com.airplay.tv.settings.ReceiverPreferences
import com.airplay.tv.app.settings.ImageSettingsStore
import com.airplay.tv.app.settings.QuickSettingsController
import com.airplay.tv.app.settings.SettingsActivity
import com.airplay.tv.app.settings.SettingsLabels
import com.airplay.tv.app.settings.StreamStatsStore
import com.airplay.tv.core.Logs
import com.airplay.tv.core.NominalFrameRate
import com.airplay.tv.core.ReceiverStatus
import com.airplay.tv.imageprocessing.ImageConfig
import com.airplay.tv.renderer.AirPlayVideoView
import kotlin.math.abs

/**
 * Receiver home / playback screen. Shows availability and diagnostics when idle and switches to
 * a fullscreen video surface while an AirPlay mirroring session is active.
 */
class MainActivity : Activity() {

    private lateinit var nameView: TextView
    private lateinit var statusView: TextView
    private lateinit var ipView: TextView
    private lateinit var discoveryView: TextView
    private lateinit var sessionView: TextView
    private lateinit var sessionDetailView: TextView
    private lateinit var logView: TextView
    private lateinit var videoView: AirPlayVideoView
    private lateinit var statusContainer: View
    private lateinit var streamOverlay: View
    private lateinit var streamTitle: TextView
    private lateinit var streamStats: TextView
    private lateinit var streamMode: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var logsVisible = false
    private var bound = false
    /** True from bindService() until unbindService(); guarantees a symmetric unbind (V-19). */
    private var bindRequested = false
    private var service: AirPlayService? = null
    private var imageConfig = ImageConfig.DEFAULT
    private var renderFps = 0.0
    private var active = false
    private lateinit var quickSettings: QuickSettingsController
    @Volatile private var decoderSurface: Surface? = null

    /** Last FPS passed to the renderer as a frame-rate hint (0 = none yet). */
    private var lastFrameRateHint = 0.0

    /** Stabilises noisy measured FPS into the nominal source cadence (V-10). */
    private val nominalFps = NominalFrameRate()

    /** Hides the top playback HUD after a few seconds of no interaction. */
    private val hudAutoHide = Runnable { hideStreamHud() }

    private val statusListener: (ReceiverStatus.State) -> Unit = { state -> handler.post { renderStatus(state) } }
    private val playbackListener: (PlaybackState.State) -> Unit = { state -> handler.post { renderPlayback(state) } }
    private val logListener: (Logs.Entry) -> Unit = {
        if (logsVisible) handler.post { refreshLogs() }
    }

    /** Last applied frame pacing state, so preference-only changes can reuse it. */
    @Volatile private var lastFramePacingState: FramePacingStore.State = FramePacingStore.State()

    /** Applies frame pacing / display frame-rate matching changes from the settings screen. */
    private val framePacingListener: (FramePacingStore.State) -> Unit = { state ->
        lastFramePacingState = state
        handler.post { applyFramePacing(state) }
    }

    /**
     * Re-applies frame pacing when the latency profile changes: "Ultra baja latencia" disables
     * the vsync pacing (immediate render + swapInterval 0, ~10 ms pipeline latency), while the
     * balanced/quality profiles keep the vsync-paced, lowest-judder mode.
     */
    private val preferenceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "latency_profile" || key == "frame_pacing" || key == "match_display_frame_rate") {
            handler.post { applyFramePacing(lastFramePacingState) }
        }
    }

    private fun latencyProfile(): String =
        runCatching { ReceiverPreferences(applicationContext).latencyProfile }.getOrDefault("balanced")

    /** Applies every image change (from this screen, the settings screen or the quick panel). */
    private val imageSettingsListener: (ImageConfig) -> Unit = { config ->
        handler.post {
            imageConfig = config
            videoView.updateImageConfig(config)
            if (active) updateStreamOverlay()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as? AirPlayService.LocalBinder)?.service()
            bound = true
            decoderSurface?.let { service?.setDecoderSurface(it) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        nameView = findViewById(R.id.receiver_name)
        statusView = findViewById(R.id.receiver_status)
        ipView = findViewById(R.id.ip_address)
        discoveryView = findViewById(R.id.discovery_state)
        sessionView = findViewById(R.id.session_state)
        sessionDetailView = findViewById(R.id.session_detail)
        logView = findViewById(R.id.log_text)
        videoView = findViewById(R.id.video_view)
        statusContainer = findViewById(R.id.status_container)
        streamOverlay = findViewById(R.id.stream_overlay)
        streamTitle = findViewById(R.id.stream_title)
        streamStats = findViewById(R.id.stream_stats)
        streamMode = findViewById(R.id.stream_mode)

        ImageSettingsStore.initialize(applicationContext)
        FramePacingStore.initialize(applicationContext)
        imageConfig = ImageSettingsStore.current
        videoView.updateImageConfig(imageConfig)
        applyFramePacing(FramePacingStore.current)
        videoView.setDecoderSurfaceListener { surface ->
            decoderSurface = surface
            service?.setDecoderSurface(surface)
        }
        videoView.setSurfaceTeardownListener {
            decoderSurface = null
            service?.setDecoderSurface(null)
        }
        videoView.setStatsListener { stats ->
            StreamStatsStore.setRendererStats(
                fps = stats.fps,
                renderedFrames = stats.renderedFrames,
                droppedFrames = stats.droppedFrames,
                lastFrameIntervalMs = stats.lastFrameIntervalMs,
                pipelineLatencyMs = stats.pipelineLatencyMs,
                expectedFrameIntervalMs = stats.expectedFrameIntervalMs,
                frameIntervalJitterMs = stats.frameIntervalJitterMs,
                lateFrames = stats.lateFrames,
                smoothnessPercent = stats.smoothnessPercent,
            )
            // Publish the renderer-side metrics into the process wide playback state so the
            // settings UI, the quick overlay and the playback HUD read the same numbers.
            PlaybackState.update { playback ->
                val bitrate = ReceiverStatus.current.bitrateKbps
                playback.copy(
                    renderFps = stats.fps,
                    pipelineLatencyMs = stats.pipelineLatencyMs,
                    bitrateKbps = if (bitrate > 0) bitrate else playback.bitrateKbps,
                )
            }
            handler.post {
                renderFps = stats.fps
                updateStreamOverlay()
            }
        }

        findViewById<Button>(R.id.button_restart).setOnClickListener {
            AirPlayService.start(this)
            service?.restartReceiver()
        }
        findViewById<Button>(R.id.button_image).setOnClickListener { cycleImageMode() }
        findViewById<Button>(R.id.button_logs).setOnClickListener { toggleLogs() }
        findViewById<Button>(R.id.button_settings).setOnClickListener { SettingsActivity.start(this) }
        findViewById<Button>(R.id.button_exit).setOnClickListener { finish() }
        findViewById<Button>(R.id.button_stop).setOnClickListener {
            Logs.i("UI", "Stopping receiver from the home screen")
            AirPlayService.stop(this)
        }

        requestNotificationPermissionIfNeeded()

        quickSettings = QuickSettingsController(
            activity = this,
            overlay = findViewById(R.id.quick_overlay),
            onApply = { config -> videoView.updateImageConfig(config) },
            onClosed = { videoView.requestFocus() },
            onModeHint = { hint -> renderModeHint(hint) },
        )
    }

    override fun onStart() {
        super.onStart()
        AirPlayService.start(this)
        bindRequested = true
        bindService(Intent(this, AirPlayService::class.java), connection, Context.BIND_AUTO_CREATE)
        ReceiverStatus.addListener(statusListener)
        PlaybackState.addListener(playbackListener)
        Logs.addListener(logListener)
        ImageSettingsStore.addListener(imageSettingsListener)
        FramePacingStore.addListener(framePacingListener)
        runCatching {
            ReceiverPreferences(applicationContext).addChangeListener(preferenceListener)
        }
        quickSettings.attach()
        renderStatus(ReceiverStatus.current)
        renderPlayback(PlaybackState.current)
        if (active) {
            // Returning from another screen: re-apply live options and show the HUD briefly.
            applyFramePacing(FramePacingStore.current)
            applyFrameRateHint(currentSourceFps())
            showStreamHud()
        }
    }

    override fun onStop() {
        ReceiverStatus.removeListener(statusListener)
        PlaybackState.removeListener(playbackListener)
        Logs.removeListener(logListener)
        ImageSettingsStore.removeListener(imageSettingsListener)
        FramePacingStore.removeListener(framePacingListener)
        runCatching {
            ReceiverPreferences(applicationContext).removeChangeListener(preferenceListener)
        }
        quickSettings.detach()
        handler.removeCallbacks(hudAutoHide)
        if (bindRequested) {
            // Unbind whenever bindService() was called, even if onServiceConnected never ran
            // (the old `bound`-only guard leaked the connection on fast start/stop, V-19).
            bindRequested = false
            runCatching { unbindService(connection) }
            bound = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        runCatching { videoView.release() }
        super.onDestroy()
    }

    /**
     * Any key/touch is a user interaction: it reveals the playback HUD again, postpones the
     * quick-panel auto-hide and, when the HUD was hidden, BACK only reveals it instead of leaving
     * the playback screen.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && active) {
            quickSettings.noteInteraction()
            if (event.keyCode == KeyEvent.KEYCODE_BACK &&
                !quickSettings.isVisible() &&
                !quickSettings.isInteractionMode() &&
                streamOverlay.visibility != View.VISIBLE
            ) {
                showStreamHud()
                return true
            }
            showStreamHud()
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (active) {
            quickSettings.noteInteraction()
            showStreamHud()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (quickSettings.handleKey(keyCode, event, active)) return true
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (quickSettings.handleBack()) return
        super.onBackPressed()
    }

    private fun renderStatus(state: ReceiverStatus.State) {
        StreamStatsStore.refresh()
        // The protocol layer publishes the received bitrate in ReceiverStatus; mirror it into the
        // playback state so every screen reads the same value.
        if (PlaybackState.current.bitrateKbps != state.bitrateKbps) {
            PlaybackState.update { it.copy(bitrateKbps = state.bitrateKbps) }
        }
        if (active) applyFrameRateHint(currentSourceFps())
        statusView.text = when {
            state.lastError != null && !state.serverRunning -> "Error: ${state.lastError}"
            state.session.mirroring -> "Recibiendo: ${state.session.clientAddress ?: "cliente AirPlay"}"
            state.advertising && state.serverRunning -> "Disponible como destino AirPlay"
            !state.serviceRunning -> "Receptor detenido"
            else -> "Iniciando…"
        }
        ipView.text = "IP: ${state.localIp}  ·  puerto ${state.port}"
        discoveryView.text = "Bonjour: ${if (state.advertising) "anunciado" else "no anunciado"} — ${state.advertisementDetail}"
        sessionView.text = "Sesión: ${if (state.session.connected) "activa" else "inactiva"} (${state.session.phase})"
        sessionDetailView.text = buildString {
            state.session.clientAddress?.let { append("Cliente: $it  ") }
            if (state.session.sourceWidth > 0) append("Origen: ${state.session.sourceWidth}x${state.session.sourceHeight}  ")
            if (state.fps > 0.0) append("FPS: ${"%.1f".format(state.fps)}")
        }
        if (active) updateStreamOverlay()
    }

    private fun renderPlayback(state: PlaybackState.State) {
        val nowActive = state.active
        if (nowActive != active) {
            active = nowActive
            statusContainer.visibility = if (active) View.GONE else View.VISIBLE
            if (active) {
                videoView.requestFocus()
                showStreamHud()
            } else {
                handler.removeCallbacks(hudAutoHide)
                streamOverlay.animate().cancel()
                streamOverlay.alpha = 1f
                streamOverlay.visibility = View.GONE
                // The session ended: never leave the D-pad captured by the MOVE/ZOOM mode.
                quickSettings.exitInteractionMode(announce = false)
                streamMode.visibility = View.GONE
                streamMode.text = ""
                lastFrameRateHint = 0.0
                nominalFps.reset()
                // The session ended: drop the TV display-mode override and stale geometry, so
                // the next Surface recreation does not keep a frame-rate hint or fake size.
                runCatching { videoView.setFrameRateHint(0f) }
                runCatching { videoView.setVideoSize(0, 0) }
            }
        }
        if (active && state.width > 0 && state.height > 0) {
            videoView.setVideoSize(state.width, state.height)
        }
        if (active) {
            applyFrameRateHint(currentSourceFps())
        }
        updateStreamOverlay()
    }

    /**
     * Nominal source frame rate: the protocol reports a stabilised cadence derived from the
     * measured FPS; noisy per-second samples are filtered with hysteresis so the display hint
     * is not re-applied every second (V-10).
     */
    private fun currentSourceFps(): Double {
        val nominal = ReceiverStatus.current.session.sourceFps
        if (nominal > 0) return nominal.toDouble()
        val playback = PlaybackState.current
        val measured = when {
            playback.decoderFps > 0 -> playback.decoderFps
            ReceiverStatus.current.fps > 0 -> ReceiverStatus.current.fps
            else -> 0.0
        }
        if (measured <= 0.0) return 0.0
        val stable = nominalFps.update(measured)
        return if (stable > 0) stable.toDouble() else 0.0
    }

    /** Applies the frame-pacing / display frame-rate preferences to the renderer. Idempotent. */
    private fun applyFramePacing(state: FramePacingStore.State) {
        lastFramePacingState = state
        // Latency profile "ultra" is a global low-latency override: pacing off (measured ~10 ms
        // decoder→present vs ~27 ms with vsync pacing).
        val pacing = state.framePacing && latencyProfile() != "ultra"
        runCatching { videoView.setFramePacing(pacing, state.matchDisplayFrameRate) }
            .onFailure { Logs.w("UI", "setFramePacing failed: ${it.message}") }
        Logs.i("UI", "Frame pacing applied: enabled=$pacing (profile=${latencyProfile()}), matchRate=${state.matchDisplayFrameRate}")
    }

    /** Sends the source frame rate hint to the renderer only when it really changes. */
    private fun applyFrameRateHint(fps: Double) {
        if (!active || fps <= 0.0) return
        val rounded = Math.round(fps * 100.0) / 100.0
        // Nominal cadence only: ignore sub-FPS noise (< 1 fps) and repeated values.
        if (abs(rounded - lastFrameRateHint) < 1.0) return
        lastFrameRateHint = rounded
        runCatching { videoView.setFrameRateHint(rounded.toFloat()) }
            .onFailure { Logs.w("UI", "setFrameRateHint failed: ${it.message}") }
    }

    /** Shows the top HUD and (re)starts the 5 s auto-hide timer. */
    private fun showStreamHud() {
        if (!active) return
        handler.removeCallbacks(hudAutoHide)
        streamOverlay.animate().cancel()
        streamOverlay.alpha = 1f
        streamOverlay.visibility = View.VISIBLE
        handler.postDelayed(hudAutoHide, HUD_AUTO_HIDE_MS)
    }

    /** Fades the top HUD out; called by the auto-hide timer. */
    private fun hideStreamHud() {
        handler.removeCallbacks(hudAutoHide)
        if (!active || streamOverlay.visibility != View.VISIBLE) return
        if (quickSettings.isInteractionMode()) {
            // While the user is moving/zooming the image the hint must stay on screen; it will be
            // cleared (and the HUD auto-hidden again) when the mode is left.
            handler.postDelayed(hudAutoHide, HUD_AUTO_HIDE_MS)
            return
        }
        streamOverlay.animate()
            .alpha(0f)
            .setDuration(180L)
            .withEndAction {
                if (!active || streamOverlay.alpha < 0.5f) {
                    streamOverlay.visibility = View.GONE
                    streamOverlay.alpha = 1f
                }
            }
            .start()
    }

    /**
     * Shows or clears the interaction-mode line of the playback HUD ("MOVER · X … · OK zoom ·
     * MENU salir"). The line lives inside the existing top HUD, so it is only visible while the
     * HUD is (it is kept on screen for as long as MOVE/ZOOM is active).
     */
    private fun renderModeHint(hint: String?) {
        if (hint.isNullOrEmpty()) {
            streamMode.text = ""
            streamMode.visibility = View.GONE
            if (!active) return
            // Leaving the mode lets the HUD auto-hide again after the usual delay.
            handler.removeCallbacks(hudAutoHide)
            if (streamOverlay.visibility == View.VISIBLE) {
                handler.postDelayed(hudAutoHide, HUD_AUTO_HIDE_MS)
            }
            return
        }
        streamMode.text = hint
        streamMode.visibility = View.VISIBLE
        showStreamHud()
    }

    private fun updateStreamOverlay() {
        if (!active) return
        StreamStatsStore.refresh()
        val receiver = ReceiverStatus.current
        val playback = PlaybackState.current
        val stats = StreamStatsStore.current
        streamTitle.text = "AirPlay · ${receiver.session.clientAddress ?: "conectado"}"
        streamStats.text = buildString {
            if (receiver.session.sourceWidth > 0) {
                append("${receiver.session.sourceWidth}x${receiver.session.sourceHeight}")
            }
            if (stats.expectedFrameIntervalMs > 0.0) {
                append("  ·  smoothness ${SettingsLabels.smoothnessPercent(stats.smoothnessPercent)}")
            }
            val fps = if (playback.renderFps > 0) playback.renderFps else renderFps
            if (fps > 0) append("  ·  ${"%.1f".format(fps)} fps")
            append("  ·  latencia ${SettingsLabels.latencyMs(playback.pipelineLatencyMs)}")
            val bitrateKbps = if (receiver.bitrateKbps > 0) receiver.bitrateKbps else playback.bitrateKbps
            append("  ·  ${SettingsLabels.bitrateMbpsShort(bitrateKbps)}")
            if (playback.droppedFrames > 0) append("  ·  drop ${playback.droppedFrames}")
            val orientation = buildString {
                append(SettingsLabels.cardinalRotation(imageConfig.rotationDegrees))
                if (imageConfig.flipHorizontal || imageConfig.flipVertical) {
                    append(" ").append(SettingsLabels.mirror(imageConfig.flipHorizontal, imageConfig.flipVertical))
                }
            }
            append("  ·  modo ${SettingsLabels.scaleMode(imageConfig.mode)} · $orientation")
            append("  ·  OK/MENU: ajustes rápidos")
        }
    }

    private fun cycleImageMode() {
        val next = SettingsLabels.nextScaleMode(imageConfig.mode)
        ImageSettingsStore.update { it.copy(mode = next) }
        Logs.i("UI", "Image mode -> $next")
    }

    private fun toggleLogs() {
        logsVisible = !logsVisible
        logView.visibility = if (logsVisible) View.VISIBLE else View.GONE
        if (logsVisible) refreshLogs()
    }

    private fun refreshLogs() {
        logView.text = Logs.recent(200).joinToString("\n") { it.formatted() }
    }

    /**
     * Android 13+ requires POST_NOTIFICATIONS to show the foreground notification. The
     * permission is requested once per installation; if the user denies it, the receiver keeps
     * working (only the notification is hidden), which is the documented behaviour (V-15).
     */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val prefs = runCatching { ReceiverPreferences(applicationContext) }.getOrNull() ?: return
        if (prefs.notificationPermissionRequested) return
        val granted = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) return
        prefs.notificationPermissionRequested = true
        runCatching {
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                NOTIFICATION_PERMISSION_REQUEST,
            )
        }.onFailure { Logs.w("UI", "POST_NOTIFICATIONS request failed: ${it.message}") }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != NOTIFICATION_PERMISSION_REQUEST) return
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        Logs.i("UI", "POST_NOTIFICATIONS granted=$granted")
        if (granted) {
            // The foreground notification posted before the grant was suppressed by the system;
            // restarting the service makes it post the live notification again.
            runCatching { AirPlayService.start(this) }
        }
    }

    private companion object {
        /** Time the playback HUD stays visible after the last interaction. */
        const val HUD_AUTO_HIDE_MS = 5_000L
        const val NOTIFICATION_PERMISSION_REQUEST = 1001
    }
}
