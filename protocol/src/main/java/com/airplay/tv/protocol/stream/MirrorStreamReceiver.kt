package com.airplay.tv.protocol.stream

import com.airplay.tv.core.Logs
import com.airplay.tv.core.Secrets
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Receives the AirPlay mirroring video stream on a dedicated TCP port.
 *
 * Wire format (reverse engineered, see UxPlay `raop_rtp_mirror.c`):
 *  - 128 byte header: [0..4) big-endian payload size, [4] payload type,
 *    [8..16) sender NTP timestamp, [16..64) source geometry as float sized integers.
 *  - payload type 0x00: AES-CTR encrypted H.264 access unit in AVCC (4 byte length) framing.
 *  - payload type 0x01: unencrypted SPS/PPS packet (plus geometry in the header).
 *  - payload type 0x05: sender streaming report (ignored).
 * The AES-CTR keystream is continuous across packets (see [MirrorStreamDecryptor]).
 *
 * Lifetime rules (bug V-01/V-02): [stop] is an *explicit* shutdown. It closes the listening
 * socket **and** the accepted socket (which otherwise stays blocked in `readFully`), interrupts
 * and joins the receive thread with a short timeout, and does **not** call
 * [Sink.onStreamStopped]; that callback is reserved for the sender closing/failing the stream
 * while this receiver was still the active one. The owner of this receiver (ControlHandlers)
 * additionally tags each receiver with a generation token so a stale callback can never tear
 * down the pipeline of a newer session.
 */
class MirrorStreamReceiver(
    private val audioAesKey: ByteArray,
    private val streamConnectionId: Long,
    private val sink: Sink,
    private val statsListener: ((MirrorStreamStats) -> Unit)? = null,
) {

    interface Sink {
        /** Called when the sender packet with SPS/PPS and geometry arrives. */
        fun onVideoFormat(width: Int, height: Int, spsPpsAnnexB: ByteArray)
        /** A decoded-ready Annex-B access unit. */
        fun onVideoFrame(data: ByteArray, presentationTimeUs: Long, isKeyFrame: Boolean)
        fun onVideoPaused()
        fun onVideoResumed()
        fun onStreamStopped()
    }

    data class MirrorStreamStats(
        val videoPackets: Long = 0,
        val videoFrames: Long = 0,
        val bytesReceived: Long = 0,
        val fps: Double = 0.0,
        val bytesPerSecond: Double = 0.0,
        val lastPacketTimestamp: Long = 0,
        val codec: String = "h264",
    )

    private val videoKeys = MirrorStreamDecryptor.deriveVideoKeys(audioAesKey, streamConnectionId)
    private val videoKey: ByteArray = videoKeys.first
    private val videoIv: ByteArray = videoKeys.second
    private val decryptor = MirrorStreamDecryptor(videoKey, videoIv)

    private var serverSocket: ServerSocket? = null
    private var thread: Thread? = null
    @Volatile private var clientSocket: Socket? = null
    @Volatile private var running = false

    /** True while [stop] is shutting the receiver down explicitly (no onStreamStopped). */
    @Volatile private var closingExplicitly = false

    @Volatile var port: Int = 0
        private set

    private var stats = MirrorStreamStats()
    private var lastStatsNanos = System.nanoTime()
    private var lastStatsBytes = 0L
    private var lastStatsPackets = 0L
    private var lastStatsFrames = 0L
    private var totalFrames = 0L
    private var avccFailures = 0L
    private var lastStatsBytesStats = 0L
    private var lastStatsNanosStats = System.nanoTime()
    private var pendingSpsPps: ByteArray? = null
    private var width = 0
    private var height = 0

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        return try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(0), 4)
            serverSocket = socket
            port = socket.localPort
            closingExplicitly = false
            running = true
            thread = Thread({ acceptLoop(socket) }, "airplay-mirror-video").apply {
                isDaemon = true
                start()
            }
            Logs.i(
                "Mirror",
                "Video stream listening on TCP $port (streamId=$streamConnectionId " +
                    "key=${Secrets.describe(videoKey)} iv=${Secrets.describe(videoIv)})",
            )
            true
        } catch (t: Throwable) {
            Logs.e("Mirror", "Could not open mirroring data port", t)
            runCatching { serverSocket?.close() }
            serverSocket = null
            running = false
            false
        }
    }

    /**
     * Explicit shutdown: closes the listening and accepted sockets, wakes the receive thread and
     * joins it briefly. Never invokes [Sink.onStreamStopped] (that would tear down the pipeline
     * of the session that replaced this receiver). Idempotent and safe from any thread.
     */
    @Synchronized
    fun stop() {
        closingExplicitly = true
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { clientSocket?.close() }
        clientSocket = null
        val receiverThread = thread
        thread = null
        if (receiverThread != null && receiverThread !== Thread.currentThread()) {
            runCatching { receiverThread.join(STOP_JOIN_TIMEOUT_MS) }
            if (receiverThread.isAlive) {
                runCatching { receiverThread.interrupt() }
                Logs.w("Mirror", "Video receive thread did not stop within ${STOP_JOIN_TIMEOUT_MS}ms")
            }
        }
        Secrets.wipe(videoKey, videoIv)
    }

    private fun acceptLoop(serverSocket: ServerSocket) {
        while (running) {
            val client = try {
                serverSocket.accept()
            } catch (e: IOException) {
                break
            }
            clientSocket = client
            try {
                client.tcpNoDelay = true
                runCatching { client.receiveBufferSize = 2 * 1024 * 1024 }
                runCatching { client.sendBufferSize = 256 * 1024 }
                Logs.i("Mirror", "Sender connected to video stream from ${client.inetAddress?.hostAddress}")
                receiveLoop(client)
            } catch (e: EOFException) {
                Logs.i("Mirror", "Video stream closed by sender")
            } catch (e: Throwable) {
                if (running) Logs.e("Mirror", "Video stream error", e)
            } finally {
                clientSocket = null
                runCatching { client.close() }
                val explicit = closingExplicitly
                if (!explicit) {
                    sink.onStreamStopped()
                } else {
                    Logs.d("Mirror", "Video stream stopped explicitly (no pipeline teardown callback)")
                }
                if (explicit) break
            }
        }
    }

    private fun receiveLoop(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream(), 256 * 1024)
        val header = ByteArray(HEADER_SIZE)
        var payload = ByteArray(256 * 1024)
        var packetCounter = 0L
        var bytesCounter = 0L
        var fpsWindowStart = System.nanoTime()
        var fpsFrames = 0

        while (running) {
            readFully(input, header, 0, HEADER_SIZE)
            val payloadSize = readIntLe(header, 0)
            if (payloadSize < 0 || payloadSize > MAX_PAYLOAD) {
                throw IOException("Invalid mirroring payload size $payloadSize")
            }
            if (payload.size < payloadSize) {
                payload = ByteArray(maxOf(payloadSize, payload.size * 2))
            }
            readFully(input, payload, 0, payloadSize)
            packetCounter++
            bytesCounter += HEADER_SIZE + payloadSize

            when (header[4].toInt() and 0xFF) {
                0x00 -> {
                    handleVideoPayload(payload, payloadSize, header)
                    totalFrames++
                    fpsFrames++
                }
                0x01 -> handleFormatPacket(payload, payloadSize, header)
                0x05 -> {
                    if (packetCounter % 120 == 0L) {
                        Logs.d("Mirror", "streaming report payload=$payloadSize B")
                    }
                }
                else -> Logs.d("Mirror", "unhandled packet type ${header[4]} size=$payloadSize")
            }

            val now = System.nanoTime()
            if (now - lastStatsNanos >= 5_000_000_000L) {
                val elapsedSec = (now - lastStatsNanos) / 1e9
                val mbytesPerSec = (bytesCounter - lastStatsBytes) / elapsedSec / 1_000_000.0
                val packetsPerSec = (packetCounter - lastStatsPackets) / elapsedSec
                val framesPerSec = (totalFrames - lastStatsFrames) / elapsedSec
                Logs.i(
                    "Mirror",
                    "video stats: %.1f MB/s, %.0f pkt/s, %.1f frames/s, total=${totalFrames}, avccFailures=$avccFailures"
                        .format(mbytesPerSec, packetsPerSec, framesPerSec),
                )
                lastStatsNanos = now
                lastStatsBytes = bytesCounter
                lastStatsPackets = packetCounter
                lastStatsFrames = totalFrames
            }
            if (now - fpsWindowStart >= 1_000_000_000L) {
                val fps = fpsFrames * 1e9 / (now - fpsWindowStart).toDouble()
                stats = MirrorStreamStats(
                    videoPackets = packetCounter,
                    videoFrames = totalFrames,
                    bytesReceived = bytesCounter,
                    fps = fps,
                    bytesPerSecond = if (stats.lastPacketTimestamp > 0) {
                        (bytesCounter - lastStatsBytesStats) * 1e9 / ((now - lastStatsNanosStats).coerceAtLeast(1)).toDouble()
                    } else 0.0,
                    lastPacketTimestamp = System.currentTimeMillis(),
                )
                lastStatsBytesStats = bytesCounter
                lastStatsNanosStats = now
                fpsFrames = 0
                fpsWindowStart = now
                statsListener?.invoke(stats)
            }
        }
    }

    private fun handleFormatPacket(payload: ByteArray, payloadSize: Int, header: ByteArray) {
        if (payloadSize < 12) return
        // geometry lives in the packet header as floats holding integer values
        val sourceWidth = readFloatAsInt(header, 40).takeIf { it > 0 } ?: readFloatAsInt(header, 16)
        val sourceHeight = readFloatAsInt(header, 44).takeIf { it > 0 } ?: readFloatAsInt(header, 20)
        val suspend = header[6].toInt() and 0xFF
        if (suspend == 0x56 || suspend == 0x5e) {
            Logs.i("Mirror", "Sender paused the video stream (codec packet code 0x${suspend.toString(16)})")
            sink.onVideoPaused()
        } else if (suspend == 0x16 || suspend == 0x1e) {
            sink.onVideoResumed()
        }

        if (payload[4] == 'h'.code.toByte() && payload[5] == 'v'.code.toByte() &&
            payload[6] == 'c'.code.toByte() && payload[7] == '1'.code.toByte()
        ) {
            Logs.w("Mirror", "Sender announced HEVC video which is not supported (features bit 42 off)")
            return
        }
        val spsSize = readShortBe(payload, 6)
        if (spsSize <= 0 || 8 + spsSize + 3 > payloadSize) {
            Logs.w("Mirror", "Invalid SPS size $spsSize in format packet")
            return
        }
        val ppsSizeOffset = spsSize + 9
        val ppsSize = readShortBe(payload, ppsSizeOffset)
        if (ppsSize <= 0 || spsSize + ppsSize + 11 > payloadSize) {
            Logs.w("Mirror", "Invalid PPS size $ppsSize in format packet")
            return
        }
        val sps = payload.copyOfRange(8, 8 + spsSize)
        val pps = payload.copyOfRange(spsSize + 11, spsSize + 11 + ppsSize)
        val annexB = ByteArray(8 + spsSize + ppsSize)
        annexB[3] = 1
        System.arraycopy(sps, 0, annexB, 4, spsSize)
        annexB[4 + spsSize + 3] = 1
        System.arraycopy(pps, 0, annexB, 8 + spsSize, ppsSize)
        pendingSpsPps = annexB
        width = sourceWidth
        height = sourceHeight
        Logs.i("Mirror", "Video format: ${sourceWidth}x$sourceHeight SPS=${spsSize}B PPS=${ppsSize}B")
        sink.onVideoFormat(sourceWidth, sourceHeight, annexB)
    }

    private fun handleVideoPayload(payload: ByteArray, payloadSize: Int, header: ByteArray) {
        decryptor.decryptInPlace(payload, payloadSize)
        val annexB = avccToAnnexB(payload, payloadSize)
            ?: run {
                avccFailures++
                if (avccFailures <= 5 || avccFailures % 100L == 0L) {
                    Logs.w("Mirror", "Discarding malformed AVCC video payload (${payloadSize}B, failures=$avccFailures)")
                }
                return
            }
        val pending = pendingSpsPps
        val data = if (pending != null) {
            pendingSpsPps = null
            ByteArray(pending.size + annexB.size).also {
                System.arraycopy(pending, 0, it, 0, pending.size)
                System.arraycopy(annexB, 0, it, pending.size, annexB.size)
            }
        } else {
            annexB
        }
        val isKeyFrame = containsIdr(data)
        sink.onVideoFrame(data, System.nanoTime() / 1000, isKeyFrame)
    }

    companion object {
        private const val HEADER_SIZE = 128
        private const val MAX_PAYLOAD = 8 * 1024 * 1024

        /** Bound for joining the receive thread on explicit stop (ms); the socket is closed. */
        private const val STOP_JOIN_TIMEOUT_MS = 500L

        fun readFully(input: BufferedInputStream, buffer: ByteArray, offset: Int, length: Int) {
            var read = 0
            while (read < length) {
                val n = input.read(buffer, offset + read, length - read)
                if (n < 0) throw EOFException("EOF")
                read += n
            }
        }

        fun readIntBe(buffer: ByteArray, offset: Int): Int =
            ((buffer[offset].toInt() and 0xFF) shl 24) or
                ((buffer[offset + 1].toInt() and 0xFF) shl 16) or
                ((buffer[offset + 2].toInt() and 0xFF) shl 8) or
                (buffer[offset + 3].toInt() and 0xFF)

        /** AirPlay mirroring packet header integers/floats are little endian. */
        fun readIntLe(buffer: ByteArray, offset: Int): Int =
            (buffer[offset].toInt() and 0xFF) or
                ((buffer[offset + 1].toInt() and 0xFF) shl 8) or
                ((buffer[offset + 2].toInt() and 0xFF) shl 16) or
                ((buffer[offset + 3].toInt() and 0xFF) shl 24)

        fun readLongLe(buffer: ByteArray, offset: Int): Long {
            var value = 0L
            for (i in 7 downTo 0) value = (value shl 8) or (buffer[offset + i].toLong() and 0xFF)
            return value
        }

        fun readShortBe(buffer: ByteArray, offset: Int): Int =
            ((buffer[offset].toInt() and 0xFF) shl 8) or (buffer[offset + 1].toInt() and 0xFF)

        fun readLongBe(buffer: ByteArray, offset: Int): Long {
            var value = 0L
            for (i in 0 until 8) value = (value shl 8) or (buffer[offset + i].toLong() and 0xFF)
            return value
        }

        fun readFloatAsInt(buffer: ByteArray, offset: Int): Int {
            val bits = readIntLe(buffer, offset)
            val value = java.lang.Float.intBitsToFloat(bits)
            return if (value.isFinite() && value >= 0f && value < 100_000f) value.toInt() else 0
        }

        /** Converts 4-byte big-endian length prefixed NAL units to Annex-B start codes. */
        fun avccToAnnexB(payload: ByteArray): ByteArray? = avccToAnnexB(payload, payload.size)

        fun avccToAnnexB(payload: ByteArray, length: Int): ByteArray? {
            var needed = 0
            var offset = 0
            while (offset < length) {
                if (offset + 4 > length) return null
                val nalLength = readIntBe(payload, offset)
                offset += 4
                if (nalLength <= 0 || offset + nalLength > length) return null
                needed += 4 + nalLength
                offset += nalLength
            }
            val out = ByteArray(needed)
            var inOffset = 0
            var outOffset = 0
            while (inOffset < length) {
                val nalLength = readIntBe(payload, inOffset)
                inOffset += 4
                out[outOffset] = 0; out[outOffset + 1] = 0; out[outOffset + 2] = 0; out[outOffset + 3] = 1
                outOffset += 4
                System.arraycopy(payload, inOffset, out, outOffset, nalLength)
                inOffset += nalLength
                outOffset += nalLength
            }
            return out
        }

        fun containsIdr(annexB: ByteArray): Boolean {
            var i = 0
            while (i + 3 < annexB.size) {
                if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 &&
                    annexB[i + 2].toInt() == 0 && annexB[i + 3].toInt() == 1
                ) {
                    val headerIndex = i + 4
                    if (headerIndex < annexB.size) {
                        val nalType = annexB[headerIndex].toInt() and 0x1F
                        if (nalType == 5) return true
                    }
                    i += 4
                } else {
                    i++
                }
            }
            return false
        }
    }
}
