package com.airplay.tv.protocol.stream

import com.airplay.tv.core.Logs
import com.airplay.tv.protocol.AudioSink
import java.net.DatagramPacket
import java.net.DatagramSocket
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Receives the AirPlay mirroring audio stream (SETUP streams type 96).
 *
 * Two UDP sockets are bound and advertised in the SETUP response: the *data* port carries the
 * RTP audio datagrams and the *control* port carries sender sync/report packets.
 *
 * Audio datagram layout (UxPlay `lib/raop_rtp.c:550-580`, `lib/raop_buffer.c:117-164`):
 * ```
 *  0..12  clear RTP header: 0x80, 0x60 (PT 96), seq (BE16), rtp timestamp (BE32), ssrc (BE32)
 * 12..    AAC payload, AES-128-CBC encrypted
 * ```
 * Only the complete 16 byte blocks of the payload are encrypted: `floor(payloadLen / 16) * 16`
 * bytes are decrypted and the trailing partial block is transmitted in clear. The CBC IV is
 * reset to the SETUP `eiv` before every packet (the cipher is re-used, `doFinal()` restores the
 * post-init IV state), so packets are independent of each other.
 *
 * After decryption the whole datagram (clear RTP header + plaintext AAC payload) is handed to
 * the [AudioSink], which parses the RTP header and feeds the AAC-ELD decoder. When no AES key
 * or IV is known the packets are counted but not forwarded.
 *
 * Two layout variants are handled defensively (both are probed from the first datagrams):
 *  - the encrypted payload may start after 4 extra clear bytes instead of directly at offset 12;
 *  - a sender may encrypt the complete datagram, so that the RTP header only becomes visible
 *    after decryption ("decrypt then parse RTP").
 * The canonical UxPlay layout (payload at offset 12, clear RTP header) is always preferred.
 */
class AudioStreamReceiver(
    private val sink: AudioSink? = null,
    private val aesKey: ByteArray? = null,
    private val eiv: ByteArray? = null,
    val sampleRate: Int = SAMPLE_RATE,
    val channels: Int = CHANNELS,
    val spf: Int = SPF_ELD,
    val ct: Int = CT_AAC_ELD,
) {

    private var dataSocket: DatagramSocket? = null
    private var controlSocket: DatagramSocket? = null
    private var dataThread: Thread? = null
    private var controlThread: Thread? = null
    @Volatile private var running = false

    @Volatile var dataPort: Int = 0
        private set
    @Volatile var controlPort: Int = 0
        private set

    /** Total datagrams received on the data port (audio + control/empty packets). */
    @Volatile var packetsReceived: Long = 0
        private set

    /** Total bytes received on the data port. */
    @Volatile var bytesReceived: Long = 0
        private set

    /** Audio RTP datagrams successfully decrypted and forwarded to the [AudioSink]. */
    @Volatile var audioPackets: Long = 0
        private set

    /** Packets ignored on the data port (control/sync, empty, unsupported payload type). */
    @Volatile var skippedPackets: Long = 0
        private set

    private val cipher: Cipher? = createCipher(aesKey, eiv)
    private var decryptScratch = ByteArray(0)
    private var wholeDecryptScratch = ByteArray(0)
    /** True when the sender encrypts the complete datagram (RTP header included). */
    @Volatile private var encryptedWholeDatagram = false
    /**
     * Offset (0 or 4 bytes) of clear padding between the 12 byte RTP header and the encrypted
     * payload. UxPlay-based senders use 0; the small probe in [decryptPayloadForSink] detects
     * the 4 byte variant by checking the AAC-ELD frame signature after decryption.
     */
    private var payloadExtraOffset = 0
    private var payloadOffsetDecided = false
    private var probeAttempts = 0
    private var loggedFirstPacket = false
    private var loggedDecryptFailure = false
    private var loggedEncryptedWholeMode = false
    private var lastStatsNanos = 0L
    private var lastStatsPackets = 0L
    private var lastStatsBytes = 0L

    val decryptionEnabled: Boolean get() = cipher != null

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        return try {
            val data = DatagramSocket(0)
            val control = DatagramSocket(0)
            runCatching { data.receiveBufferSize = 1024 * 1024 }
            dataSocket = data
            controlSocket = control
            dataPort = data.localPort
            controlPort = control.localPort
            running = true
            lastStatsNanos = System.nanoTime()
            dataThread = Thread({ receiveDataLoop(data) }, "airplay-audio-data").apply {
                isDaemon = true
                start()
            }
            controlThread = Thread({ receiveControlLoop(control) }, "airplay-audio-control").apply {
                isDaemon = true
                start()
            }
            Logs.i(
                "Audio",
                "Audio sockets bound: data=$dataPort control=$controlPort " +
                    "(sr=$sampleRate ch=$channels spf=$spf ct=$ct, " +
                    "decryption=${if (decryptionEnabled) "AES-128-CBC with SETUP eiv" else "DISABLED (no key/eiv)"})",
            )
            if (sink == null) Logs.w("Audio", "No audio sink available: RTP packets will be decrypted but discarded")
            true
        } catch (t: Throwable) {
            Logs.e("Audio", "Could not bind audio sockets", t)
            false
        }
    }

    @Synchronized
    fun stop() {
        if (!running && dataSocket == null && controlSocket == null && sink == null) return
        running = false
        runCatching { dataSocket?.close() }
        runCatching { controlSocket?.close() }
        dataSocket = null
        controlSocket = null
        dataThread = null
        controlThread = null
        runCatching { sink?.stop() }
        if (packetsReceived > 0) {
            Logs.i(
                "Audio",
                "Audio stream closed: datagrams=$packetsReceived, audio=$audioPackets, " +
                    "skipped=$skippedPackets, bytes=$bytesReceived",
            )
        }
    }

    private fun receiveDataLoop(socket: DatagramSocket) {
        val buffer = ByteArray(MAX_DATAGRAM)
        while (running) {
            val length: Int = try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                packet.length
            } catch (e: Exception) {
                if (running) Logs.d("Audio", "audio receive stopped: ${e.message}")
                break
            }
            packetsReceived++
            bytesReceived += length
            try {
                handleDataPacket(buffer, length)
            } catch (t: Throwable) {
                Logs.e("Audio", "audio packet handling failed (${length}B)", t)
            }
            logPeriodicStats()
        }
    }

    private fun handleDataPacket(buffer: ByteArray, length: Int) {
        if (length <= RTP_HEADER_SIZE) {
            skippedPackets++
            return
        }
        if (encryptedWholeDatagram) {
            handleFullyEncryptedDatagram(buffer, length)
            return
        }
        if (isControlPacket(buffer, length)) {
            skippedPackets++
            return
        }
        if (!isAudioRtpPacket(buffer, length)) {
            if (decryptionEnabled && probeFullyEncryptedDatagram(buffer, length)) return
            skippedPackets++
            if (skippedPackets <= 5) {
                Logs.d("Audio", "Ignoring non-audio packet on audio data port (${length}B, first=0x%02x)".format(buffer[0].toInt() and 0xFF))
            }
            return
        }
        if (!loggedFirstPacket) {
            loggedFirstPacket = true
            Logs.i(
                "Audio",
                "First audio RTP datagram: ${length}B seq=${readUInt16Be(buffer, 2)} " +
                    "ts=${readUInt32Be(buffer, 4)} payload=${length - RTP_HEADER_SIZE}B",
            )
        }
        if (!decryptionEnabled) {
            skippedPackets++
            return
        }
        val deliveredLength = decryptPayloadForSink(buffer, length)
        if (deliveredLength <= 0) {
            skippedPackets++
            return
        }
        audioPackets++
        sink?.submitRtpPacket(buffer, deliveredLength)
    }

    /**
     * Decrypts the complete datagram (RTP header included) and forwards it when the result is a
     * valid audio RTP packet. Used only in [encryptedWholeDatagram] mode.
     */
    private fun handleFullyEncryptedDatagram(buffer: ByteArray, length: Int) {
        val decrypted = decryptWholeDatagram(buffer, length) ?: run {
            skippedPackets++
            return
        }
        if (!isAudioRtpPacket(decrypted, length)) {
            skippedPackets++
            return
        }
        if (!loggedFirstPacket) {
            loggedFirstPacket = true
            Logs.i(
                "Audio",
                "First audio RTP datagram (fully encrypted): ${length}B seq=${readUInt16Be(decrypted, 2)} " +
                    "ts=${readUInt32Be(decrypted, 4)}",
            )
        }
        audioPackets++
        sink?.submitRtpPacket(decrypted, length)
    }

    /**
     * Probes the alternative "the whole datagram is encrypted" layout. Returns true when the
     * datagram was handled as audio (mode switched), false to keep the normal clear-header path.
     */
    private fun probeFullyEncryptedDatagram(buffer: ByteArray, length: Int): Boolean {
        if (probeAttempts >= MAX_PROBE_ATTEMPTS) return false
        if (length < RTP_HEADER_SIZE + 16) return false
        probeAttempts++
        val decrypted = decryptWholeDatagram(buffer, length) ?: return false
        if (!isAudioRtpPacket(decrypted, length)) return false
        encryptedWholeDatagram = true
        if (!loggedEncryptedWholeMode) {
            loggedEncryptedWholeMode = true
            Logs.w("Audio", "Audio datagrams are fully AES-CBC encrypted (RTP header included); switching to decrypt-then-parse mode")
        }
        handleFullyEncryptedDatagram(buffer, length)
        return true
    }

    /** Decrypts a complete datagram (or copies it when decryption is disabled) into a scratch buffer. */
    private fun decryptWholeDatagram(buffer: ByteArray, length: Int): ByteArray? {
        val cipher = cipher ?: return null
        if (wholeDecryptScratch.size < length) wholeDecryptScratch = ByteArray(length)
        val encryptedLength = length / 16 * 16
        try {
            if (encryptedLength > 0) {
                cipher.doFinal(buffer, 0, encryptedLength, wholeDecryptScratch, 0)
            }
            if (encryptedLength < length) {
                System.arraycopy(buffer, encryptedLength, wholeDecryptScratch, encryptedLength, length - encryptedLength)
            }
        } catch (t: Throwable) {
            if (!loggedDecryptFailure) {
                loggedDecryptFailure = true
                Logs.e("Audio", "AES-CBC audio decryption failed: ${t.javaClass.simpleName}: ${t.message}", t)
            }
            return null
        }
        return wholeDecryptScratch
    }

    /**
     * Decrypts the AAC payload of [buffer] and normalises the datagram to the canonical layout
     * expected by the audio sink: 12 byte clear RTP header followed by the plaintext payload.
     *
     * Returns the adjusted datagram length (>0) or -1 when the datagram is not usable.
     */
    private fun decryptPayloadForSink(buffer: ByteArray, length: Int): Int {
        if (!payloadOffsetDecided) {
            payloadOffsetDecided = true
            payloadExtraOffset = choosePayloadOffset(buffer, length)
        }
        return decryptPayloadAt(buffer, length, payloadExtraOffset)
    }

    /**
     * Picks the payload offset (12 or 12+4 bytes) of the encrypted AAC data. The first audio
     * datagram is decrypted with both candidates and the one that yields a valid AAC-ELD frame
     * signature wins; the canonical UxPlay layout (no padding) is preferred when both or none
     * match cut off. Only used for AAC-ELD, the only codec of the mirroring audio stream.
     */
    private fun choosePayloadOffset(buffer: ByteArray, length: Int): Int {
        if (ct != CT_AAC_ELD) return 0
        val direct = decryptToScratch(buffer, length, RTP_HEADER_SIZE)
        if (direct > 0 && (looksLikeAacEld(decryptScratch, 0, direct) || isNoDataMarker(decryptScratch, 0, direct))) {
            return 0
        }
        val padded = decryptToScratch(buffer, length, RTP_HEADER_SIZE + 4)
        if (padded > 0 && looksLikeAacEld(decryptScratch, 0, padded)) {
            Logs.w(
                "Audio",
                "Audio payload detected 4 bytes of RTP padding before the encrypted AAC-ELD data; " +
                    "using payload offset 16",
            )
            return 4
        }
        val first = if (direct > 0) "0x%02x".format(decryptScratch[0].toInt() and 0xFF) else "n/a"
        Logs.w(
            "Audio",
            "Could not validate the AAC-ELD frame signature (first decrypted byte=$first); " +
                "assuming the standard 12 byte RTP header layout. Check the AES key/eiv if audio is silent.",
        )
        return 0
    }

    /** Decrypts the payload starting at [RTP_HEADER_SIZE] + [extraOffset] and shifts it to offset 12. */
    private fun decryptPayloadAt(buffer: ByteArray, length: Int, extraOffset: Int): Int {
        val payloadStart = RTP_HEADER_SIZE + extraOffset
        val payloadLength = length - payloadStart
        if (payloadLength <= 0) return -1
        val decrypted = decryptToScratch(buffer, length, payloadStart)
        if (decrypted <= 0) return -1
        // Move the plaintext payload so the sink always sees a canonical 12 byte RTP header.
        System.arraycopy(decryptScratch, 0, buffer, RTP_HEADER_SIZE, payloadLength)
        return RTP_HEADER_SIZE + payloadLength
    }

    /**
     * Decrypts [length] - [payloadStart] bytes of [buffer] from [payloadStart] into
     * [decryptScratch] (complete 16 byte blocks decrypted, trailing bytes copied in clear) and
     * returns the payload size, or -1 on failure.
     */
    private fun decryptToScratch(buffer: ByteArray, length: Int, payloadStart: Int): Int {
        val cipher = cipher ?: return -1
        val payloadLength = length - payloadStart
        if (payloadLength <= 0) return -1
        if (decryptScratch.size < payloadLength) decryptScratch = ByteArray(payloadLength)
        val encryptedLength = payloadLength / 16 * 16
        try {
            if (encryptedLength > 0) {
                cipher.doFinal(buffer, payloadStart, encryptedLength, decryptScratch, 0)
            }
            if (encryptedLength < payloadLength) {
                System.arraycopy(
                    buffer,
                    payloadStart + encryptedLength,
                    decryptScratch,
                    encryptedLength,
                    payloadLength - encryptedLength,
                )
            }
        } catch (t: Throwable) {
            if (!loggedDecryptFailure) {
                loggedDecryptFailure = true
                Logs.e("Audio", "AES-CBC audio decryption failed: ${t.javaClass.simpleName}: ${t.message}", t)
            }
            return -1
        }
        return payloadLength
    }

    /** First-byte signatures of a raw AAC-ELD frame (UxPlay `audio_renderer.c:329-341`). */
    private fun looksLikeAacEld(payload: ByteArray, offset: Int, length: Int): Boolean {
        if (length <= 0 || offset + length > payload.size) return false
        return when (payload[offset].toInt() and 0xFF) {
            0x8C, 0x8D, 0x8E, 0x80, 0x81, 0x82 -> true
            else -> false
        }
    }

    /** Initial AAC-ELD "no data" marker (`00 68 34 00`), transmitted in clear. */
    private fun isNoDataMarker(payload: ByteArray, offset: Int, length: Int): Boolean =
        length == 4 && offset + 4 <= payload.size &&
            payload[offset].toInt() == 0x00 &&
            payload[offset + 1].toInt() == 0x68 &&
            payload[offset + 2].toInt() == 0x34 &&
            payload[offset + 3].toInt() == 0x00

    private fun receiveControlLoop(socket: DatagramSocket) {
        val buffer = ByteArray(2048)
        var syncPackets = 0L
        var resendPackets = 0L
        var otherPackets = 0L
        while (running) {
            val length: Int = try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                packet.length
            } catch (e: Exception) {
                break
            }
            if (length < 2) continue
            when (buffer[1].toInt() and 0x7F) {
                0x54 -> syncPackets++ // sender sync report
                0x56 -> resendPackets++ // retransmitted audio packet
                else -> {
                    otherPackets++
                    if (otherPackets <= 5) {
                        Logs.d("Audio", "audio control packet type=0x%02x len=%d".format(buffer[1].toInt() and 0xFF, length))
                    }
                }
            }
            if ((syncPackets + resendPackets) % 200L == 0L) {
                Logs.d("Audio", "audio control packets: sync=$syncPackets resend=$resendPackets other=$otherPackets")
            }
        }
    }

    private fun logPeriodicStats() {
        val now = System.nanoTime()
        if (lastStatsNanos == 0L) {
            lastStatsNanos = now
            lastStatsPackets = packetsReceived
            lastStatsBytes = bytesReceived
            return
        }
        val elapsed = (now - lastStatsNanos) / 1e9
        if (elapsed < STATS_INTERVAL_SECONDS) return
        val packetsPerSecond = (packetsReceived - lastStatsPackets) / elapsed
        val kbytesPerSecond = (bytesReceived - lastStatsBytes) / elapsed / 1000.0
        lastStatsNanos = now
        lastStatsPackets = packetsReceived
        lastStatsBytes = bytesReceived
        Logs.i(
            "Audio",
            "audio stream stats: %.1f pkt/s, %.1f kB/s, total=%d, audio=%d, skipped=%d".format(
                packetsPerSecond,
                kbytesPerSecond,
                packetsReceived,
                audioPackets,
                skippedPackets,
            ),
        )
    }

    private companion object {
        const val RTP_HEADER_SIZE = 12
        const val MAX_DATAGRAM = 65536
        const val STATS_INTERVAL_SECONDS = 5.0
        const val MAX_PROBE_ATTEMPTS = 40

        const val SAMPLE_RATE = 44100
        const val CHANNELS = 2
        const val SPF_ELD = 480
        const val CT_AAC_ELD = 8
        const val PAYLOAD_TYPE_AAC = 96
        const val PAYLOAD_TYPE_AAC_LEGACY = 97

        fun createCipher(aesKey: ByteArray?, eiv: ByteArray?): Cipher? {
            if (aesKey == null || eiv == null) return null
            return try {
                Cipher.getInstance("AES/CBC/NoPadding").apply {
                    val key = SecretKeySpec(aesKey.copyOf(16), "AES")
                    init(Cipher.DECRYPT_MODE, key, IvParameterSpec(eiv.copyOf(16)))
                }
            } catch (t: Throwable) {
                Logs.e("Audio", "Could not initialise AES-CBC audio decryptor: ${t.javaClass.simpleName}: ${t.message}", t)
                null
            }
        }

        fun isControlPacket(packet: ByteArray, length: Int): Boolean {
            if (length < 2) return false
            val type = packet[1].toInt() and 0x7F
            return type == 0x54 || type == 0x56
        }

        fun isAudioRtpPacket(packet: ByteArray, length: Int): Boolean {
            if (length <= RTP_HEADER_SIZE) return false
            val version = (packet[0].toInt() ushr 6) and 0x03
            if (version != 2) return false
            val payloadType = packet[1].toInt() and 0x7F
            return payloadType == PAYLOAD_TYPE_AAC || payloadType == PAYLOAD_TYPE_AAC_LEGACY
        }

        fun readUInt16Be(buffer: ByteArray, offset: Int): Int =
            ((buffer[offset].toInt() and 0xFF) shl 8) or (buffer[offset + 1].toInt() and 0xFF)

        fun readUInt32Be(buffer: ByteArray, offset: Int): Long =
            ((buffer[offset].toLong() and 0xFF) shl 24) or
                ((buffer[offset + 1].toLong() and 0xFF) shl 16) or
                ((buffer[offset + 2].toLong() and 0xFF) shl 8) or
                (buffer[offset + 3].toLong() and 0xFF)
    }
}
