package com.airplay.tv.protocol.ntp

import com.airplay.tv.core.Logs
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Minimal NTP server (RFC 5905) used as the AirPlay timing service. AirPlay senders query the
 * timingPort returned in SETUP; answering with valid timestamps avoids long handshake stalls.
 */
class NtpResponder {

    private var socket: DatagramSocket? = null
    private var thread: Thread? = null
    @Volatile private var running = false

    @Volatile var port: Int = 0
        private set

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        return try {
            val s = DatagramSocket(0)
            socket = s
            port = s.localPort
            running = true
            thread = Thread({ loop(s) }, "airplay-ntp").apply {
                isDaemon = true
                start()
            }
            Logs.i("Ntp", "NTP timing server listening on UDP $port")
            true
        } catch (t: Throwable) {
            Logs.e("Ntp", "Unable to start NTP server", t)
            false
        }
    }

    @Synchronized
    fun stop() {
        running = false
        runCatching { socket?.close() }
        socket = null
        thread = null
        port = 0
    }

    private fun loop(socket: DatagramSocket) {
        val buffer = ByteArray(1024)
        while (running) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                if (packet.length >= 48) {
                    val request = buffer.copyOfRange(packet.offset, packet.offset + packet.length)
                    val response = buildResponse(request)
                    socket.send(DatagramPacket(response, response.size, packet.address, packet.port))
                }
            } catch (e: Exception) {
                if (running) Logs.d("Ntp", "NTP loop error: ${e.message}")
            }
        }
    }

    companion object {
        private const val NTP_UNIX_OFFSET_SECONDS = 2_208_988_800L

        fun buildResponse(request: ByteArray): ByteArray {
            val now = System.currentTimeMillis()
            val nowNtp = ByteArray(8)
            writeNtpTimestamp(nowNtp, 0, now)
            val response = ByteArray(48)
            // LI = 0, version = 4, mode = 4 (server)
            response[0] = 0x24
            response[1] = 2 // stratum
            response[2] = request[2] // poll
            response[3] = 0xEC.toByte() // precision -20
            response[4] = 0; response[5] = 0; response[6] = 0x01; response[7] = 0x00 // root delay ~ 1/256 s
            response[8] = 0; response[9] = 0; response[10] = 0x00; response[11] = 0x40 // root dispersion
            // reference id "LOCL"
            response[12] = 'L'.code.toByte(); response[13] = 'O'.code.toByte()
            response[14] = 'C'.code.toByte(); response[15] = 'L'.code.toByte()
            // reference timestamp = now
            System.arraycopy(nowNtp, 0, response, 16, 8)
            // originate timestamp = request transmit timestamp
            System.arraycopy(request, 40, response, 24, 8)
            // receive timestamp = now
            System.arraycopy(nowNtp, 0, response, 32, 8)
            // transmit timestamp = now
            System.arraycopy(nowNtp, 0, response, 40, 8)
            return response
        }

        fun writeNtpTimestamp(target: ByteArray, offset: Int, unixMillis: Long) {
            val seconds = unixMillis / 1000 + NTP_UNIX_OFFSET_SECONDS
            val fraction = ((unixMillis % 1000) * 0x100000000L) / 1000
            target[offset] = (seconds ushr 24).toByte()
            target[offset + 1] = (seconds ushr 16).toByte()
            target[offset + 2] = (seconds ushr 8).toByte()
            target[offset + 3] = seconds.toByte()
            target[offset + 4] = (fraction ushr 24).toByte()
            target[offset + 5] = (fraction ushr 16).toByte()
            target[offset + 6] = (fraction ushr 8).toByte()
            target[offset + 7] = fraction.toByte()
        }

        @Suppress("unused")
        private fun addressFor(packet: DatagramPacket): InetAddress = packet.address
    }
}
