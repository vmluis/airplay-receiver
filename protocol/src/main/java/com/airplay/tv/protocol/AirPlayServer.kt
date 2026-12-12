package com.airplay.tv.protocol

import com.airplay.tv.core.AirPlayConstants
import com.airplay.tv.core.Logs
import com.airplay.tv.core.toHex
import com.airplay.tv.network.http.HttpRequest
import com.airplay.tv.network.http.HttpResponse
import com.airplay.tv.network.http.HttpServer
import com.airplay.tv.protocol.handlers.ControlHandlers
import com.airplay.tv.protocol.handlers.InfoHandlers
import java.util.concurrent.CopyOnWriteArrayList

/**
 * AirPlay control server. Owns the HTTP/RTSP control channel on port 7000 and dispatches
 * requests to the protocol handlers (info, pairing, FairPlay, stream setup, playback).
 */
class AirPlayServer(
    receiverInfo: ReceiverInfo,
    private val port: Int = AirPlayConstants.AIRPLAY_PORT,
    playbackSink: PlaybackSink? = null,
) {

    // NOTE: the provider closure must read the *property* (not the constructor parameter), so
    // runtime setting changes are visible to GET /info without restarting the server.
    @Volatile private var currentReceiverInfo: ReceiverInfo = receiverInfo

    interface Listener {
        fun onServerStateChanged(running: Boolean, port: Int) {}
        fun onSessionChanged(session: SessionInfo) {}
        fun onClientConnected(address: String) {}
        fun onClientDisconnected(address: String) {}
        fun onRequestLogged(request: HttpRequest) {}
        fun onProtocolEvent(message: String) {}
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val infoHandlers = InfoHandlers { currentReceiverInfo }
    private val controlHandlers = ControlHandlers(receiverInfo, this, playbackSink)

    private val httpServer = HttpServer(port) { request -> dispatch(request) }

    @Volatile private var session = SessionInfo()
    private val sessionLock = Any()

    /**
     * Replaces the capabilities served by GET /info (display geometry, max FPS, audio flags).
     * New AirPlay connections read them immediately; the active session is not interrupted.
     */
    fun updateReceiverInfo(info: ReceiverInfo) {
        currentReceiverInfo = info
        Logs.i(
            "AirPlayServer",
            "Live receiver info: ${info.displayWidth}x${info.displayHeight}@${info.maxFps} audio=${info.audioEnabled}",
        )
    }

    val isRunning: Boolean get() = httpServer.isRunning
    val boundPort: Int get() = httpServer.boundPort
    val currentSession: SessionInfo get() = session
    val activeConnections: Int get() = httpServer.connectionCount

    /** True while a sender owns an established session (drives the service teardown grace). */
    val isSessionActive: Boolean get() = controlHandlers.isSessionActive

    init {
        httpServer.listener = object : HttpServer.Listener {
            override fun onRequest(request: HttpRequest) {
                logRequest(request)
                for (listener in listeners) runCatching { listener.onRequestLogged(request) }
            }

            override fun onError(error: Throwable) {
                Logs.e("AirPlayServer", "HTTP server error", error)
            }

            override fun onConnectionOpened(remote: String) {
                for (listener in listeners) runCatching { listener.onClientConnected(remote) }
            }

            override fun onConnectionClosed(remote: String) {
                // Drop the per-connection pairing/FairPlay state of the closed socket.
                runCatching { controlHandlers.onConnectionClosed(remote) }
                for (listener in listeners) runCatching { listener.onClientDisconnected(remote) }
            }
        }
    }

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun start(): Boolean {
        val started = httpServer.start()
        val actualPort = if (started) httpServer.boundPort else port
        for (listener in listeners) runCatching { listener.onServerStateChanged(started, actualPort) }
        return started
    }

    /**
     * Stops accepting/attending control connections and tears the session down (receivers,
     * NTP, decoder, keys) so a receiver restart does not leave the old session running.
     */
    fun stop() {
        httpServer.stop()
        runCatching { controlHandlers.teardownSession() }
        for (listener in listeners) runCatching { listener.onServerStateChanged(false, port) }
    }

    /**
     * Tears down the active session but keeps the control server running. Used when the control
     * channel of the session owner disappears and the grace period expires (V-02).
     */
    fun stopSession() {
        controlHandlers.teardownSession()
    }

    internal fun updateSession(transform: (SessionInfo) -> SessionInfo) {
        val updated = synchronized(sessionLock) {
            transform(session).also { session = it }
        }
        for (listener in listeners) runCatching { listener.onSessionChanged(updated) }
    }

    internal fun emitProtocolEvent(message: String) {
        for (listener in listeners) runCatching { listener.onProtocolEvent(message) }
    }

    private fun dispatch(request: HttpRequest): HttpResponse? {
        // AirPlay/RTSP uses standard methods (SETUP, RECORD, ...) with absolute rtsp:// URLs,
        // while the plist endpoints are POSTed to fixed paths. Dispatch on the method first.
        return when (request.method.uppercase()) {
            "SETUP" -> controlHandlers.handleSetup(request)
            "RECORD" -> controlHandlers.handleRecord(request)
            "TEARDOWN" -> controlHandlers.handleTeardown(request)
            "FLUSH" -> controlHandlers.handleFlush(request)
            "OPTIONS" -> HttpResponse.empty().header("Public", "SETUP, RECORD, FLUSH, TEARDOWN, OPTIONS, GET_PARAMETER, SET_PARAMETER")
            "GET_PARAMETER" -> controlHandlers.handleGetParameter(request)
            "SET_PARAMETER" -> controlHandlers.handleSetParameter(request)
            "GET" -> when (request.path) {
                "/info" -> infoHandlers.handleInfo(request)
                "/server-info" -> infoHandlers.handleServerInfo()
                "/slideshow-features" -> controlHandlers.handleSlideshowFeatures(request)
                else -> {
                    Logs.w("AirPlayServer", "Unhandled GET ${request.target}")
                    HttpResponse.empty()
                }
            }
            "POST" -> when (request.path) {
                "/pair-setup" -> controlHandlers.handlePairSetup(request)
                "/pair-setup-pin" -> controlHandlers.handlePairSetupPin(request)
                "/pair-verify" -> controlHandlers.handlePairVerify(request)
                "/fp-setup" -> controlHandlers.handleFpSetup(request)
                "/feedback" -> controlHandlers.handleFeedback(request)
                "/stop" -> controlHandlers.handleStop(request)
                "/play" -> controlHandlers.handlePlay(request)
                "/photo" -> controlHandlers.handlePhoto(request)
                "/scrub" -> controlHandlers.handleScrub(request)
                "/rate" -> controlHandlers.handleRate(request)
                "/volume" -> controlHandlers.handleVolume(request)
                "/audioMode" -> controlHandlers.handleAudioMode(request)
                "/command" -> controlHandlers.handleCommand(request)
                else -> {
                    Logs.w("AirPlayServer", "Unhandled POST ${request.target}")
                    HttpResponse.empty()
                }
            }
            else -> {
                Logs.w("AirPlayServer", "Unhandled request: ${request.method} ${request.target}")
                HttpResponse.empty(200, "OK")
            }
        }
    }

    private fun logRequest(request: HttpRequest) {
        val headers = request.headers()
        val interesting = listOf("content-type", "user-agent", "x-apple-session-id", "cseq", "apple-challenge")
            .mapNotNull { key -> headers[key]?.let { "$key=$it" } }
            .joinToString(" ")
        Logs.i(
            "AirPlayServer",
            "${request.method} ${request.target} ${request.protocol} from ${request.remoteIp} " +
                "body=${request.body.size}B $interesting",
        )
        if (request.body.isNotEmpty()) {
            val isCrypto = request.path.contains("pair") || request.path.contains("fp-setup")
            val limit = if (isCrypto) 512 else 32
            val preview = request.body.take(limit).toByteArray().toHex()
            Logs.i("AirPlayServer", "body[${request.body.size}] $preview")
        }
        if (request.path.contains("pair") || request.path.contains("fp-setup") || request.path == "/setup") {
            Logs.i("AirPlayServer", "headers: ${headers.entries.joinToString("; ") { "${it.key}=${it.value}" }}")
        }
    }
}
