package com.airplay.tv.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import com.airplay.tv.video.VideoDecoderStats
import android.hardware.display.DisplayManager
import com.airplay.tv.core.AirPlayConstants
import com.airplay.tv.core.Logs
import com.airplay.tv.core.NetworkUtils
import com.airplay.tv.core.ReceiverStatus
import com.airplay.tv.core.crypto.CryptoProbe
import com.airplay.tv.app.playback.MirrorPlaybackController
import com.airplay.tv.app.playback.PlaybackState
import com.airplay.tv.discovery.AirPlayAdvertiser
import com.airplay.tv.protocol.AirPlayServer
import com.airplay.tv.protocol.ReceiverInfo
import com.airplay.tv.protocol.SessionInfo
import com.airplay.tv.settings.ReceiverPreferences
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Foreground service that keeps the AirPlay receiver alive independently of the UI:
 * it advertises over Bonjour, serves the AirPlay control channel and owns the video/audio
 * pipeline. The activity only observes state.
 *
 * Session lifecycle (bug V-02): stopping/restarting the receiver always tears the AirPlay
 * session down before creating the new server (receivers, NTP, decoder, keys); and when the
 * control connection that owns the session disappears, the session is cleaned up after a short
 * grace period unless the sender reconnects first.
 */
class AirPlayService : Service() {

    inner class LocalBinder : Binder() {
        fun service(): AirPlayService = this@AirPlayService
    }

    private val binder = LocalBinder()

    private lateinit var prefs: ReceiverPreferences
    private var advertiser: AirPlayAdvertiser? = null
    private var server: AirPlayServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val controlExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "airplay-receiver-control").apply { isDaemon = true }
    }

    /** Delivers the grace-period teardown when the control channel of the owner goes away. */
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "airplay-receiver-grace").apply { isDaemon = true }
    }
    @Volatile private var pendingTeardown: ScheduledFuture<*>? = null
    @Volatile private var wakeLockRenewal: ScheduledFuture<*>? = null
    @Volatile private var pendingTeardownOwner: String? = null

    /** Watches network changes to refresh the local IP and re-announce Bonjour (V-20). */
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastNetworkRefreshMillis = 0L

    /**
     * Video decoder + AAC-ELD audio player. Created lazily because the application context is
     * only available once the service is attached (property initialisers run before that).
     */
    private val playbackController by lazy { MirrorPlaybackController(applicationContext) }

    /** Decoder output surface supplied by the OpenGL renderer view in the UI. */
    @Volatile private var decoderSurface: Surface? = null

    @Volatile private var started = false

    /** Last text pushed to the foreground notification (avoids ~1 Hz notification churn). */
    @Volatile private var lastNotificationText: String? = null

    /** Applies setting changes immediately, without restarting the receiver service. */
    private val preferenceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        controlExecutor.execute { onPreferenceChanged(key) }
    }

    private fun onPreferenceChanged(key: String?) {
        if (!started) return
        Logs.i("Service", "Setting changed live: $key")
        when (key) {
            "receiver_name" -> restartAdvertising()
            "mirror_resolution", "mirror_max_fps", "audio_enabled" -> {
                refreshReceiverInfo()
                applyLiveAudioSettings()
            }
            "volume", "audio_boost_db" -> applyLiveAudioSettings()
            "latency_profile", "frame_pacing", "match_display_frame_rate" -> {
                // Renderer side is applied by MainActivity's FramePacingStore listener; audio
                // buffer profile is picked up on the next audio stream. Log for diagnostics.
                Logs.i("Service", "Latency/fluency profile changed; applied to renderer live")
            }
            "port" -> Logs.w("Service", "Port changes require restarting the receiver service")
        }
    }

    /** Rebuilds the capability plist from the current preferences and publishes it live. */
    private fun refreshReceiverInfo() {
        val identity = prefs.identity()
        val info = buildReceiverInfo(identity)
        server?.updateReceiverInfo(info)
    }

    /** Name change: re-announce the Bonjour service with the new instance name immediately. */
    private fun restartAdvertising() {
        val currentServer = server ?: return
        val identity = prefs.identity()
        val boundPort = currentServer.boundPort
        runCatching { advertiser?.stop() }
        val advertiser = AirPlayAdvertiser(this, identity, boundPort)
        advertiser.addListener { state -> publishDiscoveryState(state) }
        advertiser.start()
        this.advertiser = advertiser
        refreshReceiverInfo()
        Logs.i("Service", "Bonjour re-announced as '${identity.normalizedName()}'")
    }

    /** Applies volume, boost and mute state to the running audio pipeline (no restart needed). */
    private fun applyLiveAudioSettings() {
        playbackController.applyLiveAudioSettings(
            volume = prefs.volume,
            boostDb = prefs.audioBoostDb,
            enabled = prefs.audioEnabled,
        )
    }

    override fun onCreate() {
        super.onCreate()
        prefs = ReceiverPreferences(this)
        prefs.addChangeListener(preferenceListener)
        createNotificationChannel()
        playbackController.setListener(object : MirrorPlaybackController.Listener {
            override fun onVideoFormatChanged(width: Int, height: Int) {
                Logs.i("Service", "Video format ${width}x$height")
            }

            override fun onPlaybackActiveChanged(active: Boolean) {
                Logs.i("Service", "Playback active=$active")
                if (!active) {
                    // No session metrics may survive the end of the pipeline (V-04).
                    ReceiverStatus.update {
                        it.copy(fps = 0.0, pipelineLatencyMs = 0.0, bitrateKbps = 0)
                    }
                }
            }

            override fun onDecoderStats(stats: VideoDecoderStats) {
                ReceiverStatus.update {
                    it.copy(fps = stats.fps, decodedFrames = stats.decodedFrames, droppedFrames = stats.droppedFrames)
                }
            }
        })
    }

    /** Called by the activity when the renderer's decoder input surface is created/destroyed. */
    fun setDecoderSurface(surface: Surface?) {
        decoderSurface = surface
        playbackController.setSurface(surface)
    }

    fun playbackSink(): com.airplay.tv.protocol.PlaybackSink = playbackController.sink

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                controlExecutor.execute { stopReceiverBlocking() }
                // The activity may keep the service bound (BIND_AUTO_CREATE), so stopSelf()
                // alone does not destroy it nor remove the foreground notification. Leave the
                // foreground state explicitly and release the notification (V-13).
                runCatching { stopForegroundCompat() }
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                startForegroundSafely()
                startReceiver()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        runCatching { prefs.removeChangeListener(preferenceListener) }
        // Bounded teardown: HttpServer/sockets/receiver threads are closed and joined with small
        // timeouts (<= 500 ms each), so this stays well below the ANR threshold (V-19).
        runCatching { stopReceiverBlocking() }
        unregisterNetworkCallback()
        scheduler.shutdownNow()
        controlExecutor.shutdownNow()
        super.onDestroy()
    }

    fun restartReceiver() {
        Logs.i("Service", "Restarting receiver")
        controlExecutor.execute {
            stopReceiverBlocking()
            startReceiverBlocking()
        }
    }

    fun isReceiverRunning(): Boolean = started

    private fun startReceiver() {
        controlExecutor.execute { startReceiverBlocking() }
    }

    @Synchronized
    private fun startReceiverBlocking() {
        if (started) return
        Logs.i("Service", "Starting AirPlay receiver service")
        CryptoProbe.report()
        var success = false
        try {
            acquireLocks()
            val identity = prefs.identity()
            val info = buildReceiverInfo(identity)
            val server = AirPlayServer(info, AirPlayConstants.AIRPLAY_PORT, playbackController.sink)
            server.addListener(object : AirPlayServer.Listener {
                override fun onServerStateChanged(running: Boolean, port: Int) {
                    ReceiverStatus.update { it.copy(serverRunning = running, port = port) }
                }

                override fun onSessionChanged(session: SessionInfo) {
                    ReceiverStatus.update {
                        it.copy(
                            bitrateKbps = session.videoBitrateKbps,
                            session = ReceiverStatus.SessionStatus(
                                connected = session.connected,
                                clientAddress = session.clientAddress,
                                clientName = session.clientName,
                                mirroring = session.mirroring,
                                phase = session.setupPhase,
                                sourceWidth = session.sourceWidth,
                                sourceHeight = session.sourceHeight,
                                sourceFps = session.sourceFps,
                            ),
                        )
                    }
                    updateNotificationForSession(session)
                }

                override fun onClientConnected(address: String) {
                    Logs.i("Service", "Client connected: $address")
                }

                override fun onClientDisconnected(address: String) {
                    Logs.i("Service", "Client disconnected: $address")
                    scheduleSessionTeardownIfOwner(address)
                }

                override fun onProtocolEvent(message: String) {
                    Logs.i("Service", message)
                }
            })

            if (!server.start()) {
                Logs.e("Service", "Control server could not start")
                ReceiverStatus.update { it.copy(serviceRunning = false, lastError = "No se pudo abrir el puerto de control") }
                return
            }
            val boundPort = server.boundPort
            val advertiser = AirPlayAdvertiser(this, identity, boundPort)
            advertiser.addListener { state -> publishDiscoveryState(state) }
            advertiser.start()
            this.advertiser = advertiser
            this.server = server
            started = true
            success = true
            ReceiverStatus.update {
                it.copy(
                    serviceRunning = true,
                    localIp = NetworkUtils.localIpv4() ?: "0.0.0.0",
                    port = boundPort,
                    lastError = null,
                )
            }
            registerNetworkCallback()
            scheduleWakeLockRenewal()
            updateNotification()
        } catch (t: Throwable) {
            Logs.e("Service", "Failed to start receiver", t)
            ReceiverStatus.update { it.copy(serviceRunning = false, lastError = t.message) }
        } finally {
            if (!success) {
                // A failed startup must not keep the wakelocks or a half-created server (V-18).
                runCatching { advertiser?.stop() }
                advertiser = null
                runCatching { server?.stop() }
                server = null
                started = false
                releaseLocks()
            }
        }
    }

    private fun stopReceiver() {
        controlExecutor.execute { stopReceiverBlocking() }
    }

    /**
     * Stops the receiver and tears the session down *before* releasing the locks, so restarting
     * or stopping never leaves old receivers, threads, UDP sockets or a configured decoder
     * behind. Locks are released on every path (V-02/V-18).
     */
    @Synchronized
    private fun stopReceiverBlocking() {
        val hadState = started || advertiser != null || server != null || wakeLock != null || wifiLock != null
        if (!hadState) return
        Logs.i("Service", "Stopping AirPlay receiver service")
        cancelPendingTeardown()
        wakeLockRenewal?.cancel(false)
        wakeLockRenewal = null
        unregisterNetworkCallback()
        try {
            runCatching { advertiser?.stop() }
            // AirPlayServer.stop() closes every control connection and tears the session down.
            runCatching { server?.stop() }
            runCatching { playbackController.release() }
        } finally {
            advertiser = null
            server = null
            started = false
            releaseLocks()
            ReceiverStatus.update {
                it.copy(
                    serviceRunning = false,
                    advertising = false,
                    serverRunning = false,
                    advertisementDetail = "Detenido",
                    session = ReceiverStatus.SessionStatus(),
                    fps = 0.0,
                    pipelineLatencyMs = 0.0,
                    bitrateKbps = 0,
                )
            }
        }
    }

    /**
     * When the control connection that owns the session disappears (SIGKILL, network drop, app
     * kill) the session is torn down after [SESSION_GRACE_MS] unless the sender reconnects. A
     * normal sender disconnect on a non-owner connection is ignored.
     */
    private fun scheduleSessionTeardownIfOwner(address: String) {
        val currentServer = server ?: return
        if (!currentServer.isSessionActive) return
        if (currentServer.currentSession.ownerConnection != address) return
        cancelPendingTeardown()
        pendingTeardownOwner = address
        val future = scheduler.schedule({
            controlExecutor.execute {
                val srv = server
                if (srv != null && srv.isSessionActive && srv.currentSession.ownerConnection == address) {
                    Logs.i("Service", "Control channel of the session owner lost; tearing session down")
                    runCatching { srv.stopSession() }
                    runCatching { playbackController.release() }
                    ReceiverStatus.update {
                        it.copy(
                            session = ReceiverStatus.SessionStatus(),
                            fps = 0.0,
                            bitrateKbps = 0,
                            pipelineLatencyMs = 0.0,
                        )
                    }
                }
            }
        }, SESSION_GRACE_MS, TimeUnit.MILLISECONDS)
        pendingTeardown = future
        Logs.i("Service", "Session teardown armed in ${SESSION_GRACE_MS} ms for $address")
    }

    private fun cancelPendingTeardown() {
        pendingTeardown?.cancel(false)
        pendingTeardown = null
        pendingTeardownOwner = null
    }

    /** Re-announces Bonjour and refreshes the local IP after a network change (V-20). */
    private fun onNetworkChanged() {
        if (!started) return
        val now = System.currentTimeMillis()
        if (now - lastNetworkRefreshMillis < NETWORK_REFRESH_DEBOUNCE_MS) return
        lastNetworkRefreshMillis = now
        val ip = NetworkUtils.localIpv4()
        val oldIp = ReceiverStatus.current.localIp
        val advertising = ReceiverStatus.current.advertising
        Logs.i("Service", "Network change detected: ip ${oldIp} -> ${ip ?: "?"} advertising=$advertising")
        if (ip != null && (ip != oldIp || !advertising)) {
            ReceiverStatus.update { it.copy(localIp = ip) }
            runCatching { restartAdvertising() }
        }
    }

    /**
     * The partial wake lock is acquired with a bounded timeout (lint WakelockTimeout hardening)
     * and renewed periodically while the receiver is running, so the receiver stays awake for
     * long sessions without ever being able to hold a lock forever.
     */
    private fun scheduleWakeLockRenewal() {
        wakeLockRenewal?.cancel(false)
        wakeLockRenewal = scheduler.scheduleWithFixedDelay({
            controlExecutor.execute {
                if (!started) return@execute
                val lock = wakeLock ?: return@execute
                runCatching {
                    if (lock.isHeld) lock.release()
                    lock.acquire(WAKE_LOCK_TIMEOUT_MS)
                }.onFailure { Logs.w("Service", "Could not renew wakelock: ${it.message}") }
            }
        }, WAKE_LOCK_RENEW_MS, WAKE_LOCK_RENEW_MS, TimeUnit.MILLISECONDS)
    }

    private fun registerNetworkCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        if (networkCallback != null) return
        runCatching {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    controlExecutor.execute { onNetworkChanged() }
                }

                override fun onLost(network: Network) {
                    controlExecutor.execute { onNetworkChanged() }
                }
            }
            manager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        }.onFailure { Logs.w("Service", "Network callback unavailable: ${it.message}") }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        networkCallback = null
        runCatching {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            manager?.unregisterNetworkCallback(callback)
        }
    }

    private fun buildReceiverInfo(
        identity: com.airplay.tv.core.ReceiverIdentity,
    ): ReceiverInfo {
        val metrics = DisplayMetrics()
        var refreshRate = 60.0
        runCatching {
            val displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val display: Display? = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
                @Suppress("DEPRECATION")
                refreshRate = display.refreshRate.toDouble()
            }
        }
        if (metrics.widthPixels == 0) {
            metrics.setTo(resources.displayMetrics)
        }
        var width = if (metrics.widthPixels > 0) metrics.widthPixels else 1920
        var height = if (metrics.heightPixels > 0) metrics.heightPixels else 1080
        // Advertised mirroring output can be capped (1920x1080 / 1280x720 / 1024x576) so the
        // sender encodes less data on weak networks; it never upscales beyond the real display.
        when (prefs.mirrorResolution) {
            "720p" -> if (width > 1280 && height > 720) { width = 1280; height = 720 }
            "576p" -> if (width > 1024 && height > 576) { width = 1024; height = 576 }
            "1080p" -> Unit
        }
        var maxFps = when {
            refreshRate >= 59.0 -> 60
            refreshRate >= 49.0 -> 50
            else -> refreshRate.toInt().coerceAtLeast(30)
        }
        val configuredMaxFps = prefs.mirrorMaxFps
        if (configuredMaxFps in listOf(30, 50, 60)) maxFps = configuredMaxFps
        val txtProperties = AirPlayAdvertiser.txtProperties(identity)
        return ReceiverInfo(
            identity = identity,
            displayWidth = width,
            displayHeight = height,
            refreshRateHz = if (refreshRate > 1.0) refreshRate else 60.0,
            maxFps = maxFps,
            airplayTxtRecord = AirPlayAdvertiser.buildTxtRdata(txtProperties),
            raopTxtRecord = ByteArray(0),
            audioEnabled = prefs.audioEnabled,
        )
    }

    private fun publishDiscoveryState(state: AirPlayAdvertiser.State) {
        ReceiverStatus.update {
            when (state) {
                is AirPlayAdvertiser.State.Advertising -> it.copy(
                    advertising = true,
                    advertisementDetail = "Anunciado en " +
                        (state.addresses.takeIf { addresses -> addresses.isNotEmpty() }
                            ?.joinToString(", ") { "$it:${server?.boundPort ?: AirPlayConstants.AIRPLAY_PORT}" }
                            ?: "${state.ipAddress ?: "?"}:${server?.boundPort ?: AirPlayConstants.AIRPLAY_PORT}"),
                )
                is AirPlayAdvertiser.State.Error -> it.copy(
                    advertising = false,
                    advertisementDetail = state.message,
                    lastError = state.message,
                )
                AirPlayAdvertiser.State.Starting -> it.copy(
                    advertising = false,
                    advertisementDetail = "Iniciando Bonjour…",
                )
                AirPlayAdvertiser.State.Stopped -> it.copy(
                    advertising = false,
                    advertisementDetail = "Detenido",
                )
            }
        }
    }

    private fun acquireLocks() {
        runCatching {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirPlayTV:receiver").apply {
                setReferenceCounted(false)
                // Bounded timeout so a leaked lock can never be held forever (lint WakelockTimeout).
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }.onFailure { Logs.w("Service", "WakeLock unavailable: ${it.message}") }
        runCatching {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiLock = wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "AirPlayTV:wifi")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { Logs.w("Service", "WifiLock unavailable: ${it.message}") }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun startForegroundSafely() {
        try {
            val notification = buildNotification(notificationText())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            lastNotificationText = notificationText()
        } catch (t: Throwable) {
            Logs.e("Service", "startForeground failed", t)
        }
    }

    private fun updateNotification() {
        val text = notificationText()
        updateNotificationText(text)
    }

    private fun updateNotificationForSession(session: SessionInfo) {
        updateNotificationText(notificationTextFor(session))
    }

    private fun notificationText(): String =
        notificationTextFor(server?.currentSession ?: SessionInfo())

    private fun notificationTextFor(session: SessionInfo): String = when {
        session.mirroring -> "Recibiendo de ${session.clientAddress ?: "un dispositivo AirPlay"}"
        session.connected -> "Sesión de ${session.clientAddress ?: "un dispositivo AirPlay"}"
        else -> "Disponible como destino AirPlay"
    }

    private fun updateNotificationText(text: String) {
        if (text == lastNotificationText) return
        lastNotificationText = text
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // The notification is not static anymore: it shows the live session and offers the
        // same stop action as the UI button (ACTION_STOP was dead code before, V-13).
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AirPlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        builder
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openIntent)
            .setOngoing(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                    getString(R.string.notification_action_stop),
                    stopIntent,
                ).build(),
            )
        }
        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        const val ACTION_START = "com.airplay.tv.action.START"
        const val ACTION_STOP = "com.airplay.tv.action.STOP"
        private const val CHANNEL_ID = "airplay_receiver"
        private const val NOTIFICATION_ID = 1001

        /** Grace period before tearing down a session whose control connection disappeared. */
        private const val SESSION_GRACE_MS = 8_000L

        /** Debounce for network-change reactions (ms). */
        private const val NETWORK_REFRESH_DEBOUNCE_MS = 1_000L

        /** Bounded wakelock timeout (30 min); renewed every 20 min while running. */
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L

        /** How often the wakelock is renewed (must be shorter than WAKE_LOCK_TIMEOUT_MS). */
        private const val WAKE_LOCK_RENEW_MS = 20 * 60 * 1000L

        fun start(context: Context) {
            val intent = Intent(context, AirPlayService::class.java).apply { action = ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, AirPlayService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }
    }
}
