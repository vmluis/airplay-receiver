package com.airplay.tv.protocol.handlers

import com.airplay.tv.core.Logs
import com.airplay.tv.core.NominalFrameRate
import com.airplay.tv.core.Secrets
import com.airplay.tv.core.hexToBytes
import com.airplay.tv.network.http.HttpRequest
import com.airplay.tv.network.http.HttpResponse
import com.airplay.tv.protocol.AirPlayServer
import com.airplay.tv.protocol.AudioSink
import com.airplay.tv.protocol.PlaybackSink
import com.airplay.tv.protocol.Plists
import com.airplay.tv.protocol.ReceiverInfo
import com.airplay.tv.protocol.SessionInfo
import com.airplay.tv.protocol.fairplay.FairPlayEngine
import com.airplay.tv.protocol.ntp.NtpResponder
import com.airplay.tv.protocol.pairing.PairingManager
import com.airplay.tv.protocol.stream.AudioStreamReceiver
import com.airplay.tv.protocol.stream.MirrorStreamDecryptor
import com.airplay.tv.protocol.stream.MirrorStreamReceiver
import com.dd.plist.NSArray
import com.dd.plist.NSData
import com.dd.plist.NSDictionary
import com.dd.plist.NSString
import java.util.concurrent.ConcurrentHashMap

/**
 * Handlers for the AirPlay control channel: legacy pairing, FairPlay, RTSP style stream setup
 * and the plist based playback endpoints.
 *
 * Session ownership (V-06/V-07): the pairing/FairPlay state is stored **per control
 * connection** ([PeerState]), so two senders handshaking at the same time cannot reset each
 * other's keys. The mirroring session itself is single-owner: the connection that sent the
 * successful `SETUP` becomes the owner, and session-scoped commands (`/stop`, `TEARDOWN`,
 * volume, `SET_PARAMETER`) from a different connection are rejected with 403. A `SETUP` from a
 * new sender is the AirPlay mechanism to switch senders, so it is allowed to take over; the
 * receiver generation token guarantees the old sender's close callback cannot tear down the
 * new pipeline (V-01).
 */
class ControlHandlers(
    private val info: ReceiverInfo,
    private val server: AirPlayServer,
    private val playback: PlaybackSink?,
) {

    /**
     * Cryptographic state of one control connection. macOS opens one RTSP connection per
     * mirroring session, so pairing + FairPlay + the derived session keys are per-connection.
     */
    private inner class PeerState {
        val fairPlay = FairPlayEngine()
        val pairing = PairingManager(info.identity.ed25519SeedBytes)

        @Volatile var fairPlayMediaKey: ByteArray? = null
        @Volatile var audioKey: ByteArray? = null

        /** AES-128-CBC IV announced in the SETUP root plist ("eiv"). */
        @Volatile var audioEiv: ByteArray? = null

        /** Wipes only the derived session keys (keeps pairing/FairPlay state for a new SETUP). */
        @Synchronized
        fun resetSessionKeys() {
            Secrets.wipe(fairPlayMediaKey, audioKey, audioEiv)
            fairPlayMediaKey = null
            audioKey = null
            audioEiv = null
        }

        @Synchronized
        fun reset() {
            fairPlay.reset()
            pairing.reset()
            Secrets.wipe(fairPlayMediaKey, audioKey, audioEiv)
            fairPlayMediaKey = null
            audioKey = null
            audioEiv = null
        }
    }

    private val peers = ConcurrentHashMap<String, PeerState>()
    private val ntp = NtpResponder()
    private val nominalFrameRate = NominalFrameRate()

    @Volatile private var clientVolumeDb: Float = 0f

    private val receiverLock = Any()
    @Volatile private var streamReceiver: MirrorStreamReceiver? = null
    @Volatile private var audioReceiver: AudioStreamReceiver? = null
    @Volatile private var currentStreamConnectionId: Long = -1

    /** Monotonic token of the active video receiver; stale callbacks are ignored. */
    private var videoGeneration: Long = 0

    /**
     * Connection that owns the current session ("ip:port" of the control socket), or null when
     * there is no session. `SessionInfo.ownerConnection` publishes it to the service/UI.
     */
    @Volatile private var ownerConnection: String? = null
    @Volatile private var sessionActive: Boolean = false

    // ---------------------------------------------------------------- connection state

    private fun connectionKey(request: HttpRequest): String = "${request.remoteIp}:${request.remotePort}"

    private fun peer(request: HttpRequest): PeerState {
        // getOrPut under the map's lock: ConcurrentHashMap.computeIfAbsent is API 24 and minSdk
        // is 23, and getOrPut alone is not atomic.
        val key = connectionKey(request)
        synchronized(peers) {
            peers[key]?.let { return it }
            val created = PeerState()
            peers[key] = created
            return created
        }
    }

    /** Releases the per-connection crypto state when the control socket closes. */
    fun onConnectionClosed(remote: String) {
        peers.remove(remote)?.reset()
        Logs.d("AirPlay", "Control connection closed: $remote (crypto state released)")
    }

    /** True while a mirroring/audio session is established. Used by the service grace timer. */
    val isSessionActive: Boolean get() = sessionActive

    private fun isSessionOwner(request: HttpRequest): Boolean {
        val owner = ownerConnection ?: return true
        if (!sessionActive) return true
        return owner == connectionKey(request)
    }

    /** Returns a 403 response when [request] does not come from the session owner, else null. */
    private fun rejectForeignRequest(request: HttpRequest, command: String): HttpResponse? {
        if (isSessionOwner(request)) return null
        Logs.w(
            "AirPlay",
            "Rejecting $command from ${connectionKey(request)}: session belongs to $ownerConnection",
        )
        return HttpResponse.empty(403, "Forbidden")
    }

    // ---------------------------------------------------------------- pairing

    fun handlePairSetup(request: HttpRequest): HttpResponse {
        val peer = peer(request)
        val reply = peer.pairing.handlePairSetup(request.body)
        return if (reply != null) {
            HttpResponse.bytes(reply, HttpResponse.CT_OCTET_STREAM)
        } else {
            HttpResponse.empty(400, "Bad Request")
        }
    }

    fun handlePairSetupPin(request: HttpRequest): HttpResponse {
        Logs.i("AirPlay", "pair-setup-pin (${request.body.size}B) not required for AirPlay 1 mirroring")
        return HttpResponse.empty(200, "OK")
    }

    fun handlePairVerify(request: HttpRequest): HttpResponse {
        val peer = peer(request)
        val reply = peer.pairing.handlePairVerify(request.body)
            ?: return HttpResponse.empty(403, "Forbidden")
        return HttpResponse.bytes(reply, HttpResponse.CT_OCTET_STREAM)
    }

    // --------------------------------------------------------------- fairplay

    fun handleFpSetup(request: HttpRequest): HttpResponse {
        val peer = peer(request)
        val body = request.body
        val selector = if (body.size > 4) body[4].toInt() and 0xFF else -1
        Logs.i("AirPlay", "fp-setup (${body.size}B) selector=$selector")
        val reply = if (body.size == 16) peer.fairPlay.setup(body) else peer.fairPlay.handshake(body)
        return if (reply != null) {
            HttpResponse.bytes(reply, HttpResponse.CT_OCTET_STREAM)
        } else {
            HttpResponse.empty(403, "Forbidden")
        }
    }

    // ------------------------------------------------------------------ SETUP

    fun handleSetup(request: HttpRequest): HttpResponse {
        val requestPlist = Plists.parseDictionary(request.body)
        if (requestPlist == null) {
            Logs.w("AirPlay", "SETUP without parseable plist (${request.body.size}B)")
            return HttpResponse.empty(400, "Bad Request")
        }
        Logs.i("AirPlay", "SETUP plist:\n${Plists.describe(requestPlist)}")

        val peer = peer(request)
        val ekey = dataProperty(requestPlist, "ekey")
        val eiv = dataProperty(requestPlist, "eiv")
        if (ekey != null) {
            val decrypted = peer.fairPlay.decryptKey(ekey)
            if (decrypted == null) {
                Logs.e("AirPlay", "FairPlay key decryption FAILED (${ekey.size}B); rejecting SETUP")
                return HttpResponse.empty(403, "Forbidden")
            }
            peer.resetSessionKeys()
            peer.fairPlayMediaKey = decrypted
            peer.audioKey = MirrorStreamDecryptor.combineAudioKey(decrypted, peer.pairing.ecdhSecret)
            Logs.i("AirPlay", "FairPlay media key obtained (${Secrets.describe(decrypted)})")
            Logs.d("AirPlay", "Session audio AES key ready (${Secrets.describe(peer.audioKey)})")
        }
        if (eiv != null) {
            peer.audioEiv?.let { Secrets.wipe(it) }
            peer.audioEiv = eiv
            Logs.d("AirPlay", "SETUP eiv=${Secrets.describe(eiv)}")
        }
        val streamConnectionId = Plists.getLong(requestPlist, "streamConnectionID") ?: -1L
        Logs.i("AirPlay", "SETUP streamConnectionID=$streamConnectionId")

        // ---- validation before starting NTP/audio/video (V-08) -------------------------
        val streamItems = Plists.getArray(requestPlist, "streams")
            ?.getArray()
            ?.filterIsInstance<NSDictionary>()
            ?: emptyList()
        val videoRequested = streamItems.any { Plists.getLong(it, "type") == STREAM_TYPE_VIDEO }
        val audioStreams = streamItems.filter { Plists.getLong(it, "type") == STREAM_TYPE_AUDIO }
        val sessionKey = peer.audioKey ?: peer.fairPlayMediaKey
        if (videoRequested && sessionKey == null) {
            Logs.e("AirPlay", "Mirroring video requested without an authenticated AES key; rejecting SETUP")
            server.emitProtocolEvent("SETUP rechazado: falta la clave de sesión")
            return HttpResponse.empty(403, "Forbidden")
        }
        if (audioStreams.any { audioNeedsKeys(it) } && (sessionKey == null || peer.audioEiv == null)) {
            Logs.e(
                "Audio",
                "Audio stream requested without AES key/eiv (key=${sessionKey != null} " +
                    "eiv=${peer.audioEiv != null}); rejecting SETUP",
            )
            server.emitProtocolEvent("SETUP rechazado: claves de audio incompletas")
            return HttpResponse.empty(403, "Forbidden")
        }

        // ---- a SETUP from a different connection takes over the current sender -------
        val requester = connectionKey(request)
        if (sessionActive && ownerConnection != null && ownerConnection != requester) {
            Logs.i("AirPlay", "Sender takeover: $requester replaces session of $ownerConnection")
            runCatching { playback?.stopVideo() }
            syncTeardownStreams()
        }

        val responseStreamItems = ArrayList<com.dd.plist.NSObject>()
        try {
            for (stream in streamItems) {
                val type = Plists.getLong(stream, "type") ?: -1L
                when (type) {
                    STREAM_TYPE_VIDEO -> {
                        val id = Plists.getLong(stream, "streamConnectionID") ?: streamConnectionId
                        val key = sessionKey ?: error("validated above")
                        val receiver = ensureVideoReceiver(id, key)
                            ?: throw SetupFailureException(500, "no se pudo abrir el puerto de vídeo")
                        val streamResponse = NSDictionary()
                        streamResponse.put("dataPort", Plists.int(receiver.port.toLong()))
                        streamResponse.put("type", Plists.int(STREAM_TYPE_VIDEO))
                        responseStreamItems.add(streamResponse)
                        Logs.i("AirPlay", "Mirroring video dataPort=${receiver.port}")
                    }
                    STREAM_TYPE_AUDIO -> {
                        val ct = (Plists.getLong(stream, "ct") ?: -1L).toInt()
                        val spf = (Plists.getLong(stream, "spf") ?: 0L).toInt()
                        val receiver = ensureAudioReceiver(ct, spf, peer)
                        if (receiver != null && receiver.start()) {
                            val streamResponse = NSDictionary()
                            streamResponse.put("dataPort", Plists.int(receiver.dataPort.toLong()))
                            streamResponse.put("controlPort", Plists.int(receiver.controlPort.toLong()))
                            streamResponse.put("type", Plists.int(STREAM_TYPE_AUDIO))
                            responseStreamItems.add(streamResponse)
                            Logs.i(
                                "Audio",
                                "Audio dataPort=${receiver.dataPort} controlPort=${receiver.controlPort} " +
                                    "ct=$ct spf=$spf decryption=${receiver.decryptionEnabled}",
                            )
                        }
                    }
                    else -> Logs.w("AirPlay", "SETUP unknown stream type $type")
                }
            }
            if (!ntp.start()) {
                throw SetupFailureException(500, "no se pudo abrir el puerto de timing NTP")
            }
        } catch (t: Throwable) {
            Logs.e("AirPlay", "SETUP failed; releasing the resources created by this request", t)
            rollbackSetup()
            return HttpResponse.empty(500, "Internal Server Error")
        }

        ownerConnection = requester
        sessionActive = true
        val response = NSDictionary()
        response.put("timingPort", Plists.int(ntp.port.toLong()))
        response.put("eventPort", Plists.int(0))
        response.put("streams", Plists.array(responseStreamItems))
        server.updateSession {
            it.copy(
                clientAddress = request.remoteIp,
                connected = true,
                setupPhase = "SETUP",
                videoPort = streamReceiver?.port ?: 0,
                audioPort = audioReceiver?.dataPort ?: 0,
                ownerConnection = ownerConnection,
            )
        }
        server.emitProtocolEvent("SETUP completado")
        return HttpResponse.bytes(Plists.writeBinary(response), HttpResponse.CT_BINARY_PLIST)
    }

    /** Audio stream 96 only consumes resources when the announced codec is a supported AAC. */
    private fun audioNeedsKeys(stream: NSDictionary): Boolean {
        val ct = (Plists.getLong(stream, "ct") ?: -1L).toInt()
        return ct == CT_AAC_ELD || ct == CT_AAC_LC || ct == CT_AAC_LC_RAOP
    }

    private class SetupFailureException(val status: Int, message: String) : Exception(message)

    private fun rollbackSetup() {
        stopVideoReceiverInternal()
        runCatching { audioReceiver?.stop() }
        audioReceiver = null
        runCatching { ntp.stop() }
        ownerConnection = null
        sessionActive = false
    }

    private fun syncTeardownStreams() {
        stopVideoReceiverInternal()
        runCatching { audioReceiver?.stop() }
        audioReceiver = null
        runCatching { ntp.stop() }
    }

    private fun ensureVideoReceiver(streamConnectionId: Long, audioAesKey: ByteArray): MirrorStreamReceiver? {
        val existing = synchronized(receiverLock) { streamReceiver }
        if (existing != null && currentStreamConnectionId == streamConnectionId) return existing
        stopVideoReceiverInternal()
        val generation = synchronized(receiverLock) { ++videoGeneration }
        val receiver = MirrorStreamReceiver(
            audioAesKey = audioAesKey,
            streamConnectionId = streamConnectionId,
            sink = object : MirrorStreamReceiver.Sink {
                private fun active(): Boolean = isCurrentGeneration(generation)

                override fun onVideoFormat(width: Int, height: Int, spsPpsAnnexB: ByteArray) {
                    if (!active()) return
                    val prepared = playback?.prepareVideo(width, height, spsPpsAnnexB) ?: false
                    Logs.i("AirPlay", "Video format ${width}x$height prepared=$prepared")
                    server.updateSession { it.copy(sourceWidth = width, sourceHeight = height) }
                }

                override fun onVideoFrame(data: ByteArray, presentationTimeUs: Long, isKeyFrame: Boolean) {
                    if (!active()) return
                    playback?.submitVideo(data, presentationTimeUs, isKeyFrame)
                }

                override fun onVideoPaused() {
                    if (active()) playback?.onSenderPaused()
                }

                override fun onVideoResumed() {
                    if (active()) playback?.onSenderResumed()
                }

                override fun onStreamStopped() {
                    if (!active()) {
                        Logs.d("AirPlay", "Ignoring onStreamStopped() from a stale video receiver (session kept)")
                        return
                    }
                    playback?.stopVideo()
                    server.updateSession { it.copy(mirroring = false, setupPhase = "stream stopped") }
                }
            },
            statsListener = { stats ->
                if (isCurrentGeneration(generation)) {
                    val nominalFps = nominalFrameRate.update(stats.fps)
                    server.updateSession {
                        it.copy(
                            videoPackets = stats.videoPackets,
                            videoFrames = stats.videoFrames,
                            sourceFps = if (nominalFps > 0) nominalFps else it.sourceFps,
                            videoBitrateKbps = (stats.bytesPerSecond * 8.0 / 1000.0).toLong(),
                        )
                    }
                }
            },
        )
        if (!receiver.start()) {
            receiver.stop()
            return null
        }
        synchronized(receiverLock) {
            streamReceiver = receiver
            currentStreamConnectionId = streamConnectionId
        }
        return receiver
    }

    private fun isCurrentGeneration(generation: Long): Boolean =
        synchronized(receiverLock) { generation == videoGeneration }

    /** Stops the video stream explicitly: no onStreamStopped() from the old receiver is honoured. */
    private fun stopVideoReceiverInternal() {
        val receiver = synchronized(receiverLock) {
            val current = streamReceiver
            streamReceiver = null
            currentStreamConnectionId = -1
            videoGeneration++
            current
        }
        receiver?.let { runCatching { it.stop() } }
    }

    /**
     * Creates (or returns) the UDP receiver for the mirroring audio stream (type 96).
     *
     * The audio AES key comes from the FairPlay `ekey` of the SETUP (hashed with the pairing
     * ECDH secret when pair-verify was used) and the CBC IV is the SETUP `eiv`, both kept per
     * control connection. The app's [PlaybackSink] creates the actual AAC-ELD decoder/player.
     */
    private fun ensureAudioReceiver(ct: Int, spf: Int, peer: PeerState): AudioStreamReceiver? {
        // A SETUP for stream 96 always starts a fresh audio stream. macOS 27 may retry the
        // audio stream (after a stream scoped TEARDOWN) without re-sending the FairPlay
        // ekey/eiv, and the previous sink may have been released with the video pipeline:
        // recreating it from the keys retained in this connection is the only way to recover.
        audioReceiver?.let { existing ->
            runCatching { existing.stop() }
            audioReceiver = null
        }
        val key = peer.audioKey ?: peer.fairPlayMediaKey
        val eiv = peer.audioEiv
        val effectiveSpf = if (spf > 0) spf else defaultSamplesPerFrame(ct)
        val knownCodec = ct == CT_AAC_ELD || ct == CT_AAC_LC || ct == CT_AAC_LC_RAOP
        val audioSink: AudioSink? = if (knownCodec && key != null && eiv != null) {
            playback?.createAudioSink(AUDIO_SAMPLE_RATE, AUDIO_CHANNELS, eiv, effectiveSpf, ct)
        } else {
            null
        }
        if (!knownCodec) {
            Logs.w("Audio", "SETUP stream 96 announces ct=$ct (not an AAC codec); audio playback will not start")
        } else if (key == null || eiv == null) {
            // SETUP validation rejects this case before reaching here; keep a defensive log.
            Logs.w(
                "Audio",
                "SETUP stream 96 without audio AES key/eiv (key=${key != null} eiv=${eiv != null}); " +
                    "audio packets cannot be decrypted",
            )
        } else if (audioSink == null) {
            Logs.w("Audio", "No audio playback pipeline available for ct=$ct; RTP packets will be discarded")
        } else {
            Logs.i("Audio", "Audio playback pipeline ready for ct=$ct spf=$effectiveSpf (${AUDIO_SAMPLE_RATE} Hz, ${AUDIO_CHANNELS} ch)")
        }
        val receiver = AudioStreamReceiver(
            sink = audioSink,
            aesKey = key,
            eiv = eiv,
            sampleRate = AUDIO_SAMPLE_RATE,
            channels = AUDIO_CHANNELS,
            spf = effectiveSpf,
            ct = ct,
        )
        if (!receiver.start()) {
            runCatching { audioSink?.stop() }
            return null
        }
        audioReceiver = receiver
        return receiver
    }

    private fun defaultSamplesPerFrame(ct: Int): Int = if (ct == CT_AAC_ELD) AUDIO_SPF_ELD else AUDIO_SPF_LC

    // --------------------------------------------------------------- playback

    fun handleRecord(request: HttpRequest): HttpResponse {
        rejectForeignRequest(request, "RECORD")?.let { return it }
        Logs.i("AirPlay", "RECORD")
        server.updateSession {
            it.copy(
                setupPhase = "RECORD",
                mirroring = true,
                connectedAtMillis = System.currentTimeMillis(),
            )
        }
        server.emitProtocolEvent("Emisión iniciada")
        val response = NSDictionary()
        response.put("audioLatencies", Plists.array(listOf(
            Plists.dict(
                "type" to Plists.int(100),
                "audioType" to Plists.string("default"),
                "inputLatencyMicros" to Plists.int(0),
                "outputLatencyMicros" to Plists.int(0),
            ),
        )))
        return HttpResponse.bytes(Plists.writeBinary(response), HttpResponse.CT_BINARY_PLIST)
            .header("Audio-Latency", "11025")
    }

    fun handleFeedback(request: HttpRequest): HttpResponse {
        Logs.d("AirPlay", "feedback ${request.body.size}B")
        return HttpResponse.empty().header("Audio-Latency", "11025")
    }

    fun handleFlush(request: HttpRequest): HttpResponse = HttpResponse.empty()

    /**
     * TEARDOWN can be session scoped (no `streams` in the body) or stream scoped. macOS 27
     * re-negotiates the mirroring audio stream by sending `TEARDOWN streams=[{type:96}]` and
     * then a new `SETUP` for the audio stream *on the same RTSP connection*: a full session
     * teardown here would drop the FairPlay media key/eiv and the retried audio stream could
     * never be decrypted. UxPlay does the same stream-scoped handling.
     */
    fun handleTeardown(request: HttpRequest): HttpResponse {
        rejectForeignRequest(request, "TEARDOWN")?.let { return it }
        val streamTypes = teardownStreamTypes(request.body)
        Logs.i("AirPlay", "TEARDOWN streams=$streamTypes")
        when {
            streamTypes.contains(STREAM_TYPE_AUDIO) -> stopAudioStream()
            streamTypes.contains(STREAM_TYPE_VIDEO) -> stopVideoStream()
            else -> teardownSession()
        }
        return HttpResponse.empty()
    }

    /** Stream types requested in a TEARDOWN plist body (`{ streams = [ { type = ... } ] }`). */
    private fun teardownStreamTypes(body: ByteArray): Set<Long> {
        if (body.isEmpty()) return emptySet()
        val plist = runCatching { Plists.parseDictionary(body) }.getOrNull() ?: return emptySet()
        val streams = Plists.getArray(plist, "streams") ?: return emptySet()
        return streams.getArray().mapNotNull { item ->
            val stream = item as? NSDictionary ?: return@mapNotNull null
            Plists.getLong(stream, "type")
        }.toSet()
    }

    /** Stops only the audio stream, keeping the session keys for a possible SETUP retry. */
    private fun stopAudioStream() {
        runCatching { audioReceiver?.stop() }
        audioReceiver = null
        server.updateSession { it.copy(audioPort = 0) }
        Logs.i("Audio", "Audio stream torn down (session keys retained)")
    }

    /** Stops only the mirroring video stream, keeping the session keys. */
    private fun stopVideoStream() {
        stopVideoReceiverInternal()
        runCatching { playback?.stopVideo() }
        server.updateSession { it.copy(videoPort = 0, mirroring = false, setupPhase = "video stream stopped") }
        Logs.i("AirPlay", "Mirroring video stream torn down (session keys retained)")
    }

    fun handleSetParameter(request: HttpRequest): HttpResponse {
        rejectForeignRequest(request, "SET_PARAMETER")?.let { return it }
        val contentType = request.header("content-type").orEmpty()
        if (contentType.contains("text/parameters")) {
            val text = request.body.toString(Charsets.ISO_8859_1)
            Logs.i("AirPlay", "SET_PARAMETER text/parameters: ${text.trim()}")
            applyTextParameters(text)
            return HttpResponse.empty()
        }
        val plist = Plists.parseDictionary(request.body)
        Logs.i("AirPlay", "SET_PARAMETER ${request.target} ${plist?.let { Plists.describe(it) } ?: ""}")
        val volumeNode = plist?.get("volume") as? com.dd.plist.NSNumber
        if (volumeNode != null) {
            applyClientVolumeDb(volumeNode.doubleValue().toFloat())
        }
        return HttpResponse.empty()
    }

    /** Parses RAOP/AirPlay "text/parameters" bodies ("volume: -12.000000", "progress: ..."). */
    private fun applyTextParameters(text: String) {
        for (rawLine in text.split("\r\n", "\n")) {
            val line = rawLine.trim()
            when {
                line.startsWith("volume:") -> {
                    val db = line.removePrefix("volume:").trim().toFloatOrNull()
                    if (db != null) applyClientVolumeDb(db)
                }
                line.startsWith("progress:") -> Logs.d("AirPlay", "progress: ${line.removePrefix("progress:").trim()}")
            }
        }
    }

    /**
     * AirPlay volume is expressed in dB (0 = full scale, -144 = mute). Convert it to the linear
     * gain used by the audio pipeline and forward it so the sender's volume slider works.
     */
    private fun applyClientVolumeDb(db: Float) {
        clientVolumeDb = db
        // iOS/macOS send a -30..0 dB range where the slider minimum (-30 dB) is expected to be
        // silence on AirPlay receivers; -144 dB is the explicit mute value.
        val linear = when {
            db <= MUTE_THRESHOLD_DB -> 0f
            db >= 0f -> 1f
            else -> Math.pow(10.0, db / 20.0).toFloat().coerceIn(0f, 1f)
        }
        Logs.i("Audio", "Client volume %.2f dB -> gain %.3f".format(db, linear))
        playback?.setVolume(linear)
    }

    fun handleGetParameter(request: HttpRequest): HttpResponse {
        val contentType = request.header("content-type").orEmpty()
        val bodyText = request.body.toString(Charsets.ISO_8859_1)
        if (contentType.contains("text/parameters") ||
            bodyText.contains("volume") || request.query?.contains("volume") == true
        ) {
            Logs.i("AirPlay", "GET_PARAMETER volume -> %.2f dB".format(clientVolumeDb))
            val payload = "volume: %9.6f\r\n".format(clientVolumeDb)
            return HttpResponse.bytes(payload.toByteArray(Charsets.ISO_8859_1), "text/parameters")
        }
        Logs.d("AirPlay", "GET_PARAMETER ${request.target}")
        val response = NSDictionary()
        response.put("volume", Plists.real(clientVolumeDb.toDouble()))
        return HttpResponse.bytes(Plists.writeBinary(response), HttpResponse.CT_BINARY_PLIST)
    }

    fun handleStop(request: HttpRequest): HttpResponse {
        // A /stop with no active session must not wipe the per-connection crypto/pairing state of
        // other clients (regression found by the test expert: a foreign stop during another
        // client's handshake broke its pairing). Only the session owner may stop a live session.
        if (!sessionActive) {
            Logs.i("AirPlay", "POST /stop ignored: no active session (from ${connectionKey(request)})")
            return HttpResponse.empty()
        }
        rejectForeignRequest(request, "POST /stop")?.let { return it }
        Logs.i("AirPlay", "POST /stop by session owner ${connectionKey(request)}")
        teardownSession()
        return HttpResponse.empty()
    }

    fun handlePlay(request: HttpRequest): HttpResponse {
        val plist = Plists.parseDictionary(request.body)
        Logs.i("AirPlay", "POST /play ${plist?.let { Plists.describe(it) } ?: ""}")
        return HttpResponse.empty()
    }

    fun handlePhoto(@Suppress("UNUSED_PARAMETER") request: HttpRequest): HttpResponse = HttpResponse.empty()

    fun handleScrub(@Suppress("UNUSED_PARAMETER") request: HttpRequest): HttpResponse = HttpResponse.empty()

    fun handleRate(@Suppress("UNUSED_PARAMETER") request: HttpRequest): HttpResponse = HttpResponse.empty()

    fun handleVolume(request: HttpRequest): HttpResponse {
        rejectForeignRequest(request, "POST /volume")?.let { return it }
        applyTextParameters(request.body.toString(Charsets.ISO_8859_1))
        return HttpResponse.empty()
    }

    fun handleAudioMode(@Suppress("UNUSED_PARAMETER") request: HttpRequest): HttpResponse = HttpResponse.empty()

    fun handleSlideshowFeatures(@Suppress("UNUSED_PARAMETER") request: HttpRequest): HttpResponse {
        val response = NSDictionary()
        response.put("slideshowFeatures", Plists.array(emptyList()))
        return HttpResponse.bytes(Plists.writeBinary(response), HttpResponse.CT_BINARY_PLIST)
    }

    fun handleCommand(@Suppress("UNUSED_PARAMETER") request: HttpRequest): HttpResponse = HttpResponse.empty()

    /**
     * Full session teardown: stops the video/audio receivers and NTP responder, releases the
     * decoder, wipes every session key and publishes an idle [SessionInfo]. Idempotent; the
     * "Sesión finalizada" event is only emitted when there really was an active session.
     */
    fun teardownSession() {
        val hadSession = sessionActive || streamReceiver != null || audioReceiver != null || ntp.port != 0
        stopVideoReceiverInternal()
        runCatching { audioReceiver?.stop() }
        audioReceiver = null
        runCatching { ntp.stop() }
        runCatching { playback?.stopVideo() }
        val currentPeers = ArrayList(peers.values)
        peers.clear()
        for (state in currentPeers) state.reset()
        ownerConnection = null
        sessionActive = false
        currentStreamConnectionId = -1
        nominalFrameRate.reset()
        server.updateSession { SessionInfo() }
        if (hadSession) server.emitProtocolEvent("Sesión finalizada")
        Logs.i("AirPlay", "Session teardown complete (keys wiped)")
    }

    // ------------------------------------------------------- test/diagnostic hooks (internal)

    /** True when the given control connection completed pair-verify (V-06 regression test). */
    internal fun peerHasVerifiedPeerForTest(remoteIp: String, remotePort: Int): Boolean =
        peers["$remoteIp:$remotePort"]?.pairing?.hasVerifiedPeer == true

    /** ECDH secret of one control connection (V-06 regression test); never logged. */
    internal fun peerEcdhSecretForTest(remoteIp: String, remotePort: Int): ByteArray? =
        peers["$remoteIp:$remotePort"]?.pairing?.ecdhSecret

    /** NTP port currently bound (0 = not started); used to assert V-08 creates no resources. */
    internal fun ntpPortForTest(): Int = ntp.port

    /** Video/audio receiver presence (V-08 leak assertions). */
    internal fun hasVideoReceiverForTest(): Boolean = streamReceiver != null

    internal fun hasAudioReceiverForTest(): Boolean = audioReceiver != null

    /** Simulates an established session to test the ownership rules without a full handshake. */
    internal fun markSessionActiveForTest(ownerIp: String, ownerPort: Int) {
        ownerConnection = "$ownerIp:$ownerPort"
        sessionActive = true
    }

    private fun dataProperty(dict: NSDictionary, key: String): ByteArray? {
        (dict.get(key) as? NSData)?.let { return it.bytes() }
        (dict.get(key) as? NSString)?.let { return runCatching { it.content.hexToBytes() }.getOrNull() }
        return null
    }

    private companion object {
        /** Audio stream parameters of the AirPlay mirroring audio plane (stream type 96). */
        const val AUDIO_SAMPLE_RATE = 44100
        const val AUDIO_CHANNELS = 2
        const val AUDIO_SPF_ELD = 480
        const val AUDIO_SPF_LC = 1024
        const val CT_AAC_ELD = 8
        const val CT_AAC_LC = 2
        const val CT_AAC_LC_RAOP = 4

        /** Sender volume (dB) at or below which the receiver must be silent (slider minimum). */
        const val MUTE_THRESHOLD_DB = -29.5f

        /** SETUP stream types: 96 = mirroring audio, 110 = mirroring video. */
        const val STREAM_TYPE_AUDIO = 96L
        const val STREAM_TYPE_VIDEO = 110L
    }
}
