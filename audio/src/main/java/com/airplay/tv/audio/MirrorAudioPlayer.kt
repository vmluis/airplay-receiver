package com.airplay.tv.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import com.airplay.tv.core.Logs
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Audio player for the AirPlay mirroring audio stream (SETUP stream type 96).
 *
 * Pipeline:
 * ```
 * submitRtpPacket()  (network thread)
 *   -> RTP header parse (AacEldConfig), de-duplication/bounded queue (AudioPacketQueue)
 *   -> MediaCodec "audio/mp4a-latm" AAC-ELD decoder (async callbacks on a HandlerThread)
 *   -> AudioTrack PCM 16 bit stereo @ 44100 Hz (low latency when available)
 * ```
 *
 * The AES-128-CBC payload decryption is done one layer above, in the protocol module, where
 * the FairPlay/ECDH derived AES key lives (`AudioStreamReceiver`); this class receives RTP
 * datagrams whose payload is already plaintext. [AesCbcAudioDecryptor] is the equivalent
 * implementation kept in this module for tests and for callers that have the key at hand.
 *
 * The player is reusable: [start] can be called again after [stop]. Any codec/audio device
 * error is logged (tag "Audio") and makes [start] return false instead of crashing the
 * receiver.
 *
 * ### Runtime tuning (Phase 2)
 *
 * Two knobs are exposed without changing the existing API:
 * - [setBufferFrames] trades latency for robustness: the AudioTrack buffer is `N` AAC frames of
 *   `spf` samples (10.88 ms each at 44.1 kHz), clamped to 2..16 frames. It applies on the next
 *   [start] (or decoder-driven AudioTrack rebuild), not to the live track.
 * - [setVolumeBoostDb] adds up to +12 dB on top of the linear [setVolume] value; the combined
 *   gain is clipped to full scale by [AudioGain.combine]. It applies immediately.
 *
 * The effective values are reported by [bufferFrames], [volumeBoostDb] and [stats].
 */
class MirrorAudioPlayer(private val scope: CoroutineScope? = null) {

    @Volatile private var running = false
    @Volatile private var sampleRateValue = AacEldConfig.SAMPLE_RATE
    @Volatile private var channelsValue = AacEldConfig.CHANNELS
    @Volatile private var spfValue = AacEldConfig.SPF_ELD
    @Volatile private var ctValue = AacEldConfig.CT_AAC_ELD
    @Volatile private var codecDescription = AacEldConfig.codecName(AacEldConfig.CT_AAC_ELD)
    @Volatile private var volumeValue = DEFAULT_VOLUME
    @Volatile private var bufferFramesValue = AudioGain.DEFAULT_BUFFER_FRAMES
    @Volatile private var volumeBoostDbValue = AudioGain.DEFAULT_BOOST_DB
    @Volatile private var lastErrorValue: String? = null
    @Volatile private var packetsPerSecond = 0.0
    @Volatile private var kbytesPerSecond = 0.0
    @Volatile private var decoderFailed = false
    private var duplicatesLogged = 0L

    private var appContext: Context? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var decoder: MediaCodec? = null
    @Volatile private var audioTrack: AudioTrack? = null
    private var statsJob: Job? = null
    private var statsThread: Thread? = null

    /** De-duplicating bounded queue of decrypted AAC frames waiting for an input buffer. */
    private val frameQueue = AudioPacketQueue(QUEUE_CAPACITY)

    /** Guards [availableInputBuffers], [frameQueue] hand-off and decoder/track nulling. */
    private val lock = Any()
    private val availableInputBuffers = ArrayDeque<Int>()

    private var pcmScratch = ByteArray(0)
    @Volatile private var trackStarted = false
    @Volatile private var underrunBaseline = 0L

    private val presentationLock = Any()
    private var firstRtpTimestamp = -1L
    private var basePresentationTimeUs = 0L
    private var loggedPayloadSignature = false
    private var loggedFirstFrame = false

    private val packetsReceived = AtomicLong()
    private val bytesReceived = AtomicLong()
    private val decodedFrames = AtomicLong()
    private val pcmBytesWritten = AtomicLong()
    private val decoderErrors = AtomicLong()
    private val underruns = AtomicLong()

    val isRunning: Boolean get() = running

    // ------------------------------------------------------------------ lifecycle

    /**
     * Creates the MediaCodec AAC decoder and the AudioTrack, then starts decoding.
     *
     * @param sampleRate PCM sample rate announced by the sender (44100 for mirroring).
     * @param channels channel count (2).
     * @param spf AAC samples per frame announced in the SETUP stream (480 for AAC-ELD).
     * @param ct SETUP compression type: 8 = AAC-ELD (mirroring), 2/4 = AAC-LC variants.
     * @param context optional Context; only `applicationContext` is retained.
     * @return true when the decoder and the AudioTrack are ready to receive packets.
     */
    @Synchronized
    fun start(sampleRate: Int, channels: Int, spf: Int, ct: Int, context: Context? = null): Boolean {
        stopLocked()
        if (!AacEldConfig.isKnownCodec(ct)) {
            lastErrorValue = "unsupported audio codec ct=$ct"
            Logs.e("Audio", "Cannot start audio pipeline: unsupported SETUP stream 96 codec ct=$ct")
            return false
        }
        sampleRateValue = if (sampleRate > 0) sampleRate else AacEldConfig.SAMPLE_RATE
        channelsValue = if (channels > 0) channels else AacEldConfig.CHANNELS
        spfValue = if (spf > 0) spf else AacEldConfig.defaultSamplesPerFrame(ct)
        ctValue = ct
        appContext = context?.applicationContext
        lastErrorValue = null
        decoderFailed = false
        synchronized(presentationLock) {
            firstRtpTimestamp = -1L
            basePresentationTimeUs = 0L
        }
        loggedPayloadSignature = false
        loggedFirstFrame = false
        packetsReceived.set(0)
        bytesReceived.set(0)
        decodedFrames.set(0)
        pcmBytesWritten.set(0)
        decoderErrors.set(0)
        underruns.set(0)
        packetsPerSecond = 0.0
        kbytesPerSecond = 0.0
        frameQueue.reset()

        val codec = createDecoder(ct, sampleRateValue, channelsValue, spfValue) ?: return false
        val thread = HandlerThread("airplay-audio-codec", android.os.Process.THREAD_PRIORITY_AUDIO).apply { start() }
        val handler = Handler(thread.looper)
        val track = createAudioTrack(sampleRateValue, channelsValue)
        if (track == null) {
            runCatching { codec.release() }
            runCatching { thread.quitSafely() }
            lastErrorValue = "could not create AudioTrack"
            Logs.e("Audio", "Cannot start audio pipeline: AudioTrack could not be created")
            return false
        }

        synchronized(lock) {
            decoder = codec
            audioTrack = track
            availableInputBuffers.clear()
            this.handlerThread = thread
            this.handler = handler
            trackStarted = false
            running = true
        }
        codec.setCallback(codecCallback, handler)
        codec.start()

        startStatsLoop()
        Logs.i(
            "Audio",
            "AAC-${if (ct == AacEldConfig.CT_AAC_ELD) "ELD" else "LC"} decoder ready: $codecDescription, " +
                "$sampleRateValue Hz, ${channelsValue} ch, spf=$spfValue, " +
                "csd=${AacEldConfig.buildAudioSpecificConfig(ct, sampleRateValue, channelsValue).toHexString()}, " +
                "volume=%.2f, boost=%.1f dB (gain=%.2f), buffer=%d frames (~%.1f ms)".format(
                    volumeValue,
                    volumeBoostDbValue,
                    effectiveGain(),
                    bufferFramesValue,
                    AudioGain.bufferLatencyMs(bufferFramesValue, sampleRateValue, spfValue),
                ),
        )
        return true
    }

    /**
     * Stops the decoder, releases the AudioTrack and stops the stats thread. Safe to call
     * multiple times and from any thread; the pipeline can be restarted with [start].
     */
    @Synchronized
    fun stop() {
        stopLocked()
    }

    private fun stopLocked() {
        if (!running && decoder == null && audioTrack == null && handlerThread == null) return
        val wasRunning = running
        running = false
        if (!wasRunning) {
            releaseResources()
            return
        }
        Logs.i("Audio", "Stopping audio pipeline (${codecDescription}): ${snapshot().describe()}")
        releaseResources()
    }

    private fun releaseResources() {
        statsJob?.cancel()
        statsJob = null
        statsThread?.interrupt()
        statsThread = null

        // Release the AudioTrack first: a writer blocked in write() returns immediately.
        val track = audioTrack
        audioTrack = null
        trackStarted = false
        if (track != null) {
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
            runCatching { track.release() }
        }

        val codec = synchronized(lock) {
            val current = decoder
            decoder = null
            availableInputBuffers.clear()
            current
        }
        if (codec != null) {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }

        synchronized(lock) { frameQueue.clear() }
        handlerThread?.let { thread ->
            runCatching { thread.quitSafely() }
        }
        handlerThread = null
        handler = null
        pcmScratch = ByteArray(0)
    }

    // ------------------------------------------------------------------- decoding

    /**
     * Feeds one RTP audio datagram (12 byte RTP header + plaintext AAC payload) to the decoder.
     * Must be called from the network thread; returns immediately and never blocks on the
     * audio device.
     */
    fun submitRtpPacket(packet: ByteArray, length: Int) {
        if (!running || length <= AacEldConfig.RTP_HEADER_SIZE) return
        if (AacEldConfig.isControlPacket(packet, length)) {
            Logs.d("Audio", "Ignoring audio control/retransmission packet (${length}B)")
            return
        }
        val rtp = AacEldConfig.parseRtp(packet, length) ?: return
        if (rtp.payloadType != AacEldConfig.PAYLOAD_TYPE_PRIMARY &&
            rtp.payloadType != AacEldConfig.PAYLOAD_TYPE_REDUNDANT
        ) {
            return
        }
        var payloadOffset = rtp.payloadOffset
        var payloadLength = rtp.payloadLength
        if (rtp.payloadType == AacEldConfig.PAYLOAD_TYPE_REDUNDANT) {
            val primary = AacEldConfig.extractPrimaryPayload(packet, payloadOffset, payloadLength)
            if (primary == null) {
                Logs.w("Audio", "Malformed RFC2198 audio packet (${length}B); ignored")
                return
            }
            payloadOffset = primary.first
            payloadLength = primary.second
        }
        if (payloadLength <= 0) return
        if (AacEldConfig.isNoDataMarker(packet, payloadOffset, payloadLength)) {
            Logs.d("Audio", "Ignoring initial no-data AAC-ELD marker packet")
            return
        }
        if (!loggedPayloadSignature) {
            loggedPayloadSignature = true
            val looksValid = AacEldConfig.looksLikeCodecPayload(ctValue, packet, payloadOffset, payloadLength)
            val header = packet.copyOfRange(0, minOf(length, 32)).toHexString()
            if (looksValid) {
                Logs.i("Audio", "First audio payload looks like ${AacEldConfig.codecName(ctValue)} (${payloadLength}B, rtp=$header)")
            } else {
                Logs.w(
                    "Audio",
                    "First audio payload signature 0x%02x is not a known %s frame; check AES-CBC decryption/IV (rtp=%s)"
                        .format(packet[payloadOffset].toInt() and 0xFF, AacEldConfig.codecName(ctValue), header),
                )
            }
        }

        val sequence = rtp.sequenceNumber
        val accepted = frameQueue.offer(sequence, rtp.rtpTimestamp, packet.copyOfRange(payloadOffset, payloadOffset + payloadLength))
        if (!accepted) {
            // The sender transmits audio frames three times for redundancy: keep the log quiet.
            if (duplicatesLogged < 5L || duplicatesLogged % 1000L == 0L) {
                Logs.d("Audio", "Duplicate audio RTP seq=$sequence ignored (total=$duplicatesLogged)")
            }
            duplicatesLogged++
            return
        }
        packetsReceived.incrementAndGet()
        bytesReceived.addAndGet(payloadLength.toLong())
        if (packetsReceived.get() == 1L) {
            Logs.i("Audio", "First audio RTP packet: seq=$sequence ts=${rtp.rtpTimestamp} payload=$payloadLength B")
        }
        drainInputBuffers()
    }

    private fun presentationTimeUs(rtpTimestamp: Long): Long = synchronized(presentationLock) {
        if (firstRtpTimestamp < 0) {
            firstRtpTimestamp = rtpTimestamp
            basePresentationTimeUs = System.nanoTime() / 1000
            return@synchronized basePresentationTimeUs
        }
        val delta = (rtpTimestamp - firstRtpTimestamp) and 0xFFFFFFFFL
        basePresentationTimeUs + delta * 1_000_000L / sampleRateValue.coerceAtLeast(1)
    }

    /** Pairs free input buffers with queued frames and hands them to MediaCodec. */
    private fun drainInputBuffers() {
        synchronized(lock) {
            val codec = decoder ?: return
            if (!running) return
            while (availableInputBuffers.isNotEmpty()) {
                val frame = frameQueue.poll() ?: return
                val index = availableInputBuffers.removeFirst()
                try {
                    val buffer = codec.getInputBuffer(index)
                    if (buffer == null || buffer.capacity() < frame.payload.size) {
                        decoderErrors.incrementAndGet()
                        lastErrorValue = "AAC frame does not fit in decoder input buffer (${frame.payload.size}B)"
                        Logs.w("Audio", lastErrorValue ?: "AAC frame does not fit")
                        codec.queueInputBuffer(index, 0, 0, 0, 0)
                        continue
                    }
                    buffer.clear()
                    buffer.put(frame.payload)
                    codec.queueInputBuffer(index, 0, frame.payload.size, presentationTimeUs(frame.rtpTimestamp), 0)
                } catch (t: Throwable) {
                    decoderErrors.incrementAndGet()
                    lastErrorValue = "queueInputBuffer failed: ${t.javaClass.simpleName}: ${t.message}"
                    if (running) Logs.e("Audio", lastErrorValue ?: "queueInputBuffer failed", t)
                }
            }
        }
    }

    private val codecCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            try {
                synchronized(lock) {
                    if (!running || decoder !== codec) return
                    availableInputBuffers.addLast(index)
                }
                drainInputBuffers()
            } catch (t: Throwable) {
                if (running) Logs.e("Audio", "audio input callback failed", t)
            }
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                if (!running) {
                    runCatching { codec.releaseOutputBuffer(index, false) }
                    return
                }
                if (info.size > 0) {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        writePcm(buffer, info.size)
                    }
                }
                codec.releaseOutputBuffer(index, false)
            } catch (t: Throwable) {
                decoderErrors.incrementAndGet()
                lastErrorValue = "audio decode failed: ${t.javaClass.simpleName}: ${t.message}"
                if (running) Logs.e("Audio", lastErrorValue ?: "audio decode failed", t)
                runCatching { codec.releaseOutputBuffer(index, false) }
            }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            try {
                val outRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                } else {
                    sampleRateValue
                }
                val outChannels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else {
                    channelsValue
                }
                Logs.i("Audio", "Decoder output format: $outRate Hz, $outChannels ch (requested $sampleRateValue Hz, $channelsValue ch)")
                if (outRate != sampleRateValue || outChannels != channelsValue) {
                    val newTrack = createAudioTrack(outRate, outChannels)
                    if (newTrack != null) {
                        val old = audioTrack
                        audioTrack = newTrack
                        trackStarted = false
                        if (old != null) {
                            runCatching { old.pause() }
                            runCatching { old.flush() }
                            runCatching { old.stop() }
                            runCatching { old.release() }
                        }
                        sampleRateValue = outRate
                        channelsValue = outChannels
                    }
                }
            } catch (t: Throwable) {
                Logs.e("Audio", "audio output format handling failed", t)
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            decoderFailed = true
            decoderErrors.incrementAndGet()
            lastErrorValue = "MediaCodec error: ${e.errorCode} ${e.diagnosticInfo ?: e.message}"
            Logs.e("Audio", lastErrorValue ?: "MediaCodec error", e)
        }
    }

    private fun writePcm(buffer: ByteBuffer, size: Int) {
        val track = audioTrack ?: return
        if (pcmScratch.size < size) pcmScratch = ByteArray(size)
        buffer.get(pcmScratch, 0, size)
        if (!trackStarted) {
            track.play()
            trackStarted = true
            underrunBaseline = readUnderrunCount()
        }
        val written = try {
            track.write(pcmScratch, 0, size, AudioTrack.WRITE_BLOCKING)
        } catch (t: Throwable) {
            lastErrorValue = "AudioTrack.write failed: ${t.javaClass.simpleName}: ${t.message}"
            if (running) Logs.e("Audio", lastErrorValue ?: "AudioTrack.write failed", t)
            -1
        }
        if (written > 0) {
            pcmBytesWritten.addAndGet(written.toLong())
        } else if (written < 0 && running) {
            lastErrorValue = "AudioTrack.write returned $written"
        }
        decodedFrames.incrementAndGet()
        updateUnderruns()
        if (!loggedFirstFrame) {
            loggedFirstFrame = true
            Logs.i("Audio", "First AAC-${if (ctValue == AacEldConfig.CT_AAC_ELD) "ELD" else "LC"} frame decoded: $size B PCM -> AudioTrack")
        }
    }

    // ------------------------------------------------------------------- devices

    private fun createDecoder(ct: Int, sampleRate: Int, channels: Int, spf: Int): MediaCodec? {
        val asc = AacEldConfig.buildAudioSpecificConfig(ct, sampleRate, channels, eldFrameLength480 = spf == 480)
        val profile = AacEldConfig.audioObjectType(ct)
        val mime = MediaFormat.MIMETYPE_AUDIO_AAC

        val baseFormat = {
            MediaFormat.createAudioFormat(mime, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
            }
        }
        // 1) canonical config: csd-0 = ASC + AOT profile.
        // 2) fallback for decoders that derive the profile from csd-0 and reject the key.
        val formats = listOf(
            baseFormat().apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(asc))
                setInteger(MediaFormat.KEY_AAC_PROFILE, profile)
            },
            baseFormat().apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(asc))
            },
        )
        for ((attempt, format) in formats.withIndex()) {
            // A fresh MediaCodec instance per attempt: configure() may leave a failed codec unusable.
            val codec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (t: Throwable) {
                lastErrorValue = "AAC decoder not available: ${t.javaClass.simpleName}: ${t.message}"
                Logs.e("Audio", lastErrorValue ?: "AAC decoder not available", t)
                return null
            }
            codecDescription = "${AacEldConfig.codecName(ct)}/(${codec.name})"
            try {
                codec.configure(format, null, null, 0)
                return codec
            } catch (t: Throwable) {
                Logs.w(
                    "Audio",
                    "AAC decoder configure attempt ${attempt + 1} failed (profile=$profile csd=${asc.toHexString()}): " +
                        "${t.javaClass.simpleName}: ${t.message}",
                )
                runCatching { codec.release() }
            }
        }
        lastErrorValue = "AAC-${if (ct == AacEldConfig.CT_AAC_ELD) "ELD" else "LC"} decoder not supported by this device"
        Logs.e("Audio", lastErrorValue ?: "AAC decoder not supported")
        return null
    }

    private fun createAudioTrack(sampleRate: Int, channels: Int): AudioTrack? {
        val channelCount = channels.coerceAtLeast(1)
        val channelMask = if (channelCount >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuffer = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        // Buffer size in AAC frames of spf samples (10.88 ms each at 44100 Hz); clamped to 2..16.
        val frames = AudioGain.clampBufferFrames(bufferFramesValue)
        val frameBytes = spfValue.coerceAtLeast(1) * channelCount * 2
        val targetBuffer = frameBytes * frames
        val bufferBytes = if (minBuffer > 0) maxOf(minBuffer, targetBuffer) else targetBuffer
        return try {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build()
            val builder = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufferBytes)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            builder.build().apply {
                val gain = effectiveGain()
                setVolume(gain)
                Logs.i(
                    "Audio",
                    "AudioTrack ready: requested $bufferBytes B ($frames AAC frames ~%.1f ms; min=${maxOf(minBuffer, 0)} B), " +
                        "device buffer=${bufferSizeInFrames} frames, volume=%.2f, boost=%.1f dB -> gain=%.2f".format(
                            AudioGain.bufferLatencyMs(frames, sampleRate, spfValue),
                            volumeValue,
                            volumeBoostDbValue,
                            gain,
                        ),
                )
            }
        } catch (t: Throwable) {
            lastErrorValue = "AudioTrack creation failed: ${t.javaClass.simpleName}: ${t.message}"
            Logs.e("Audio", lastErrorValue ?: "AudioTrack creation failed", t)
            null
        }
    }

    private fun readUnderrunCount(): Long {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return 0L
        return runCatching { (audioTrack?.underrunCount ?: 0).toLong() }.getOrDefault(0L)
    }

    private fun updateUnderruns() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val current = readUnderrunCount()
        val delta = (current - underrunBaseline).coerceAtLeast(0L)
        if (delta > underruns.get()) underruns.set(delta)
    }

    // -------------------------------------------------------------- latency buffer

    /**
     * Configures the AudioTrack buffer as [frames] AAC frames of `spf` samples (480 at 44.1 kHz,
     * ≈10.88 ms each), clamped to [AudioGain.MIN_BUFFER_FRAMES]..[AudioGain.MAX_BUFFER_FRAMES]
     * (2..16 frames ≈ 21.8..174.1 ms). May be called before or during playback from any thread.
     * The usual tiers are 2, 4, 8 and 16 frames; any intermediate value is accepted as long as
     * it stays inside the window.
     *
     * The change is **not** applied to the live AudioTrack: a resized track would drop the PCM
     * already queued. It takes effect on the next [start] (or on the decoder-driven AudioTrack
     * rebuild after a format change), and the effective value is reported by [bufferFrames] and
     * [stats]. Fewer frames mean lower audio latency but fewer ms of head room against Wi-Fi
     * jitter/decoder stalls, so the AudioTrack underruns (clicks/holes) more easily; more frames
     * are safer but add delay.
     */
    fun setBufferFrames(frames: Int) {
        val effective = AudioGain.clampBufferFrames(frames)
        bufferFramesValue = effective
        if (effective != frames) {
            Logs.w(
                "Audio",
                "bufferFrames=$frames out of range ${AudioGain.MIN_BUFFER_FRAMES}..${AudioGain.MAX_BUFFER_FRAMES}; clamped to $effective",
            )
        }
        Logs.i(
            "Audio",
            "Audio buffer set to %d AAC frames (~%.1f ms at %d Hz); applies on next start/rebuild"
                .format(effective, AudioGain.bufferLatencyMs(effective, sampleRateValue, spfValue), sampleRateValue),
        )
    }

    /**
     * Effective AudioTrack buffer size configured for the next start/rebuild, in AAC frames
     * (2..16). See [setBufferFrames].
     */
    fun bufferFrames(): Int = bufferFramesValue

    // -------------------------------------------------------------------- volume

    /**
     * Sets the playback volume (0.0 silent, 1.0 full scale). Safe before/after [start].
     *
     * The value is combined with the boost configured by [setVolumeBoostDb]: the effective gain
     * is `clamp(volume * 10^(boostDb / 20), 0, 1)` (see [AudioGain.combine]). Both setters can be
     * called in any order and before or after [start]; the newest combination is applied to the
     * live AudioTrack immediately.
     */
    fun setVolume(volume: Float) {
        volumeValue = AudioGain.sanitizeVolume(volume)
        applyTrackGain()
    }

    /**
     * Sets an extra gain, in dB (0..12), on top of the linear [setVolume] value. It is combined as
     * `clamp(volume * 10^(db / 20), 0, 1)` and applied immediately to the live AudioTrack.
     *
     * The combined gain is clipped to full scale (`1.0`), so the boost only raises quiet material
     * until it saturates: it cannot clip the mixer, and at `volume = 1.0` it has no head room and
     * no audible effect. A value outside 0..12 is clamped.
     */
    fun setVolumeBoostDb(db: Float) {
        val effective = AudioGain.clampBoostDb(db)
        volumeBoostDbValue = effective
        val gain = effectiveGain()
        applyTrackGain()
        Logs.i(
            "Audio",
            "Volume boost set to %.1f dB (volume=%.2f -> gain=%.2f%s)"
                .format(effective, volumeValue, gain, if (effective > 0f) "" else ", boost disabled"),
        )
    }

    /** Effective extra gain in dB configured on top of the linear volume (0..12). */
    fun volumeBoostDb(): Float = volumeBoostDbValue

    /** Final gain sent to the AudioTrack: volume combined with [volumeBoostDb]. */
    private fun effectiveGain(): Float = AudioGain.combine(volumeValue, volumeBoostDbValue)

    private fun applyTrackGain() {
        val track = audioTrack ?: return
        val gain = effectiveGain()
        runCatching { track.setVolume(gain) }
            .onFailure { Logs.w("Audio", "AudioTrack.setVolume failed: ${it.message}") }
    }

    // --------------------------------------------------------------------- stats

    /** Current audio pipeline counters and measured rates. */
    fun stats(): MirrorAudioStats = snapshot()

    private fun snapshot(): MirrorAudioStats {
        val track = audioTrack
        val playing = running && track != null && track.playState == AudioTrack.PLAYSTATE_PLAYING
        return MirrorAudioStats(
            packetsReceived = packetsReceived.get(),
            decodedFrames = decodedFrames.get(),
            pcmBytes = pcmBytesWritten.get(),
            underruns = underruns.get(),
            packetsPerSecond = packetsPerSecond,
            kbytesPerSecond = kbytesPerSecond,
            codec = codecDescription,
            sampleRate = sampleRateValue,
            channels = channelsValue,
            spf = spfValue,
            bufferFrames = bufferFramesValue,
            volumeBoostDb = volumeBoostDbValue,
            duplicatePackets = frameQueue.duplicates,
            droppedPackets = frameQueue.dropped,
            decoderErrors = decoderErrors.get(),
            playing = playing,
            lastError = lastErrorValue,
        )
    }

    private fun startStatsLoop() {
        val coroutineScope = scope
        if (coroutineScope != null) {
            statsJob = coroutineScope.launch(Dispatchers.Default) { statsLoop() }
        } else {
            statsThread = Thread({ statsLoop() }, "airplay-audio-stats").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun statsLoop() {
        var lastNanos = System.nanoTime()
        var lastPackets = packetsReceived.get()
        var lastBytes = bytesReceived.get()
        while (running) {
            try {
                Thread.sleep(STATS_INTERVAL_MS)
            } catch (e: InterruptedException) {
                return
            }
            if (!running) return
            val now = System.nanoTime()
            val elapsed = (now - lastNanos) / 1e9
            if (elapsed <= 0.0) continue
            val packets = packetsReceived.get()
            val bytes = bytesReceived.get()
            packetsPerSecond = (packets - lastPackets) / elapsed
            kbytesPerSecond = (bytes - lastBytes) / elapsed / 1000.0
            lastNanos = now
            lastPackets = packets
            lastBytes = bytes
            updateUnderruns()
            val stats = snapshot()
            Logs.i("Audio", "audio stats: ${stats.describe()}")
        }
    }

    companion object {
        private const val QUEUE_CAPACITY = 32
        private const val MAX_INPUT_SIZE = 4096

        /**
         * AudioTrack buffer expressed in AAC frames (480 samples ≈ 10.9 ms each). The default
         * 8 frames (~87 ms) leaves head room over the Android TV output latency (~64 ms measured
         * on the Chromecast HD via audiohal_get_latency) so occasional Wi-Fi/decode hiccups do not
         * underrun the track, while keeping the added audio latency below ~100 ms.
         * See [AudioGain] for the latency table and [setBufferFrames] for the 2..16 range.
         */
        const val DEFAULT_BUFFER_FRAMES = AudioGain.DEFAULT_BUFFER_FRAMES

        /** Default extra gain in dB (0 dB: no boost, i.e. the previous volume behaviour). */
        const val DEFAULT_VOLUME_BOOST_DB = AudioGain.DEFAULT_BOOST_DB

        private const val STATS_INTERVAL_MS = 5_000L

        /** Default volume used until the app configures one (ReceiverPreferences default). */
        const val DEFAULT_VOLUME = 0.8f
    }
}

private fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }
