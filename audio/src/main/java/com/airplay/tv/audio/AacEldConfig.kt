package com.airplay.tv.audio

/**
 * Codec/RTP helpers for the AirPlay mirroring audio stream (SETUP stream type 96).
 *
 * Wire format (reverse engineered; UxPlay `lib/raop_rtp.c:550-580` and
 * `lib/raop_buffer.c:117-164`):
 *
 * ```
 * offset  0     : RTP version/flags          0x80
 * offset  1     : payload type               0x60 (96, marker bit may be set)
 * offset  2..4  : sequence number            uint16 big endian
 * offset  4..8  : RTP timestamp              uint32 big endian (clock 44100 Hz, +spf per packet)
 * offset  8..12 : SSRC                       0x00000000 for mirroring audio
 * offset 12..   : AES-128-CBC encrypted AAC payload (see [AesCbcAudioDecryptor])
 * ```
 *
 * For `ct = 8` the payload is one raw AAC-ELD access unit (spf = 480 samples, 44100 Hz, 2 ch);
 * the matching AudioSpecificConfig is the well known `f8 e8 50 00` (AOT 39 / 44.1 kHz / stereo,
 * 480 sample frames), which is what [buildAudioSpecificConfig] produces. `ct = 2`/`4` are the
 * AAC-LC variants (`12 10`, AOT 2 / 44.1 kHz / stereo).
 *
 * Initial packets of a mirroring stream may carry a 4 byte "no data" marker instead of a real
 * AAC frame (`00 68 34 00`), and control/sync packets (payload type 0x54/0x56) can share the
 * data port; both are filtered out by [isAudioPacket] / [isNoDataMarker].
 */
object AacEldConfig {

    const val RTP_HEADER_SIZE = 12

    /** RTP dynamic payload type used by the AirPlay mirroring AAC stream. */
    const val PAYLOAD_TYPE_PRIMARY = 96

    /** RTP payload type used by senders that add RFC 2198 redundancy blocks. */
    const val PAYLOAD_TYPE_REDUNDANT = 97

    const val SAMPLE_RATE = 44100
    const val CHANNELS = 2
    const val SPF_ELD = 480
    const val SPF_LC = 1024

    /** SETUP stream type 96 `ct` value for AAC-ELD (used by screen mirroring). */
    const val CT_AAC_ELD = 8

    /** SETUP stream type 96 `ct` value for AAC-LC (announced as AOT 2 here). */
    const val CT_AAC_LC = 2

    /** Alternative SETUP `ct` value seen for AAC-LC in RAOP audio. */
    const val CT_AAC_LC_RAOP = 4

    const val AOT_AAC_LC = 2
    const val AOT_AAC_ELD = 39

    /** AAC-ELD, 44100 Hz, stereo, 480 samples/frame (UxPlay `audio_renderer.c:68-69`). */
    val ASC_AAC_ELD_44100_STEREO = byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x50, 0x00)

    /** AAC-LC, 44100 Hz, stereo (UxPlay `audio_renderer.c:65-66`). */
    val ASC_AAC_LC_44100_STEREO = byteArrayOf(0x12, 0x10)

    /** Payload of the initial "no data" AAC-ELD packets (`raop_rtp.c:412,557-574`). */
    val NO_DATA_MARKER = byteArrayOf(0x00, 0x68, 0x34, 0x00)

    private val AAC_ELD_FIRST_BYTES = byteArrayOf(
        0x8C.toByte(), 0x8D.toByte(), 0x8E.toByte(), // modern devices
        0x80.toByte(), 0x81.toByte(), 0x82.toByte(), // iOS 9/10
    )

    private val AAC_LC_ADTS_FIRST_BYTE = 0xFF.toByte()
    private val ALAC_FIRST_BYTE = 0x20.toByte()

    /** True when [ct] is a codec this pipeline knows how to feed to MediaCodec. */
    fun isKnownCodec(ct: Int): Boolean = ct == CT_AAC_ELD || ct == CT_AAC_LC || ct == CT_AAC_LC_RAOP

    /** ISO/IEC 14496-3 audio object type for the SETUP `ct` value. */
    fun audioObjectType(ct: Int): Int = if (ct == CT_AAC_ELD) AOT_AAC_ELD else AOT_AAC_LC

    /** Named codec used in logs/stats. */
    fun codecName(ct: Int): String = if (ct == CT_AAC_ELD) "AAC-ELD" else "AAC-LC"

    /** Samples per AAC frame for [ct] when the SETUP does not announce an `spf`. */
    fun defaultSamplesPerFrame(ct: Int): Int = if (ct == CT_AAC_ELD) SPF_ELD else SPF_LC

    /** ISO/IEC 14496-3 samplingFrequencyIndex for a sample rate. */
    fun samplingFrequencyIndex(sampleRate: Int): Int = when (sampleRate) {
        96000 -> 0
        88200 -> 1
        64000 -> 2
        48000 -> 3
        44100 -> 4
        32000 -> 5
        24000 -> 6
        22050 -> 7
        16000 -> 8
        12000 -> 9
        11025 -> 10
        8000 -> 11
        7350 -> 12
        else -> 4 // 44100 Hz is the only rate used by the mirroring audio stream
    }

    /**
     * Builds the AudioSpecificConfig (ASC / "csd-0") for the AAC decoder.
     *
     * Layout (ISO/IEC 14496-3 §1.6.2.1):
     * ```
     * audioObjectType            5 bits (31 = escape + 6 bits => AOT-32)
     * samplingFrequencyIndex     4 bits
     * channelConfiguration       4 bits
     * GASpecificConfig: frameLengthFlag, dependsOnCoreCoder, extensionFlag  (3 bits)
     * ELDSpecificConfig (AOT 39): 4 flags + extensionFlag4                 (5 bits)
     * byte alignment
     * ```
     * For AAC-ELD the frameLengthFlag selects 480 (1) or 512 (0) samples per frame; AirPlay
     * mirroring uses spf = 480 (`f8 e8 50 00`). For AAC-LC the result is `12 10`.
     */
    fun buildAudioSpecificConfig(
        ct: Int,
        sampleRate: Int = SAMPLE_RATE,
        channels: Int = CHANNELS,
        eldFrameLength480: Boolean = true,
    ): ByteArray {
        val aot = audioObjectType(ct)
        val writer = BitWriter()
        if (aot >= 32) {
            writer.writeBits(31, 5)
            writer.writeBits(aot - 32, 6)
        } else {
            writer.writeBits(aot, 5)
        }
        writer.writeBits(samplingFrequencyIndex(sampleRate), 4)
        writer.writeBits(channels, 4)
        // GASpecificConfig(): for AAC-ELD the frameLengthFlag selects 480 (1) / 512 (0) samples.
        writer.writeBit(aot == AOT_AAC_ELD && eldFrameLength480)
        writer.writeBit(false) // dependsOnCoreCoder
        writer.writeBit(false) // extensionFlag
        if (aot == AOT_AAC_ELD) {
            // ELDSpecificConfig(): no resilience flags, no LD-SBR, no extensions.
            writer.writeBits(0, 5)
        }
        return writer.toByteArray()
    }

    /** Parsed RTP header of one audio datagram. */
    data class RtpAudioPacket(
        val version: Int,
        val payloadType: Int,
        val marker: Boolean,
        val sequenceNumber: Int,
        val rtpTimestamp: Long,
        val ssrc: Long,
        val payloadOffset: Int,
        val payloadLength: Int,
    )

    /** Parses the RTP header of an audio datagram, returning `null` when it is not RTP v2. */
    fun parseRtp(packet: ByteArray, length: Int): RtpAudioPacket? {
        if (length < RTP_HEADER_SIZE) return null
        val b0 = packet[0].toInt() and 0xFF
        val version = (b0 ushr 6) and 0x03
        if (version != 2) return null
        var offset = RTP_HEADER_SIZE + 4 * (b0 and 0x0F) // CSRC list
        if ((b0 and 0x10) != 0) {
            // Header extension: 16 bit profile + 16 bit length (in 32 bit words).
            if (offset + 4 > length) return null
            val extensionWords = readUInt16Be(packet, offset + 2)
            offset += 4 + 4 * extensionWords
        }
        if (offset > length) return null
        val b1 = packet[1].toInt() and 0xFF
        return RtpAudioPacket(
            version = version,
            payloadType = b1 and 0x7F,
            marker = (b1 and 0x80) != 0,
            sequenceNumber = readUInt16Be(packet, 2),
            rtpTimestamp = readUInt32Be(packet, 4),
            ssrc = readUInt32Be(packet, 8),
            payloadOffset = offset,
            payloadLength = length - offset,
        )
    }

    /** True for RTP packets that carry an audio payload (payload type 96/97 and non-empty). */
    fun isAudioPacket(packet: ByteArray, length: Int): Boolean {
        val rtp = parseRtp(packet, length) ?: return false
        if (rtp.payloadLength <= 0) return false
        return rtp.payloadType == PAYLOAD_TYPE_PRIMARY || rtp.payloadType == PAYLOAD_TYPE_REDUNDANT
    }

    /**
     * True for AirPlay control/retransmission packets that can arrive on the audio data port
     * (sync `0xd4` / resend `0x56`). They are not audio and must be ignored.
     */
    fun isControlPacket(packet: ByteArray, length: Int): Boolean {
        if (length < 2) return false
        val type = packet[1].toInt() and 0x7F
        return type == 0x54 || type == 0x56
    }

    /** True when the (decrypted) payload of an initial AAC-ELD packet is the "no data" marker. */
    fun isNoDataMarker(payload: ByteArray, offset: Int, length: Int): Boolean {
        if (length != NO_DATA_MARKER.size || offset < 0 || offset + length > payload.size) return false
        for (i in NO_DATA_MARKER.indices) {
            if (payload[offset + i] != NO_DATA_MARKER[i]) return false
        }
        return true
    }

    /**
     * Checks the first payload byte against the signatures known for the announced codec
     * (UxPlay `audio_renderer.c:329-341`): AAC-ELD `0x8c/0x8d/0x8e` or `0x80/0x81/0x82`,
     * AAC-LC ADTS `0xff`, ALAC `0x20`. Used to detect a wrongly configured decryption.
     */
    fun looksLikeCodecPayload(ct: Int, payload: ByteArray, offset: Int, length: Int): Boolean {
        if (length <= 0 || offset < 0 || offset >= payload.size) return false
        val first = payload[offset]
        return when {
            ct == CT_AAC_ELD -> AAC_ELD_FIRST_BYTES.any { it == first }
            ct == CT_AAC_LC_RAOP -> first == ALAC_FIRST_BYTE // ct=4 in RAOP is really ALAC
            else -> first == AAC_LC_ADTS_FIRST_BYTE
        }
    }

    /**
     * Extracts the primary (current) AAC frame from an RFC 2198 payload type 97 payload.
     *
     * Payload type 97 prepends a chain of 4 byte block headers (F bit + block payload type +
     * timestamp offset + block length) followed by the redundant frames and finally the
     * current frame. This returns `(offset, length)` of the current frame inside [payload],
     * or null when the redundancy headers are malformed.
     */
    fun extractPrimaryPayload(payload: ByteArray, offset: Int, length: Int): Pair<Int, Int>? {
        if (length < 1 || offset < 0) return null
        var redundancyBytes = 0
        var index = 0
        while (index < 8) {
            val headerOffset = offset + index * 4
            if (headerOffset + 4 > offset + length) return null
            val first = payload[headerOffset].toInt() and 0xFF
            val continues = (first and 0x80) != 0
            val lengthWord = ((payload[headerOffset + 2].toInt() and 0xFF) shl 8) or
                (payload[headerOffset + 3].toInt() and 0xFF)
            val blockLength = lengthWord and 0x3FF
            if (continues) {
                redundancyBytes += blockLength
                index++
                continue
            }
            val headerBytes = index * 4 + 1
            val primaryOffset = offset + headerBytes + redundancyBytes
            val primaryLength = length - headerBytes - redundancyBytes
            if (primaryLength <= 0 || primaryOffset + primaryLength > offset + length) return null
            return primaryOffset to primaryLength
        }
        return null
    }

    fun readUInt16Be(buffer: ByteArray, offset: Int): Int =
        ((buffer[offset].toInt() and 0xFF) shl 8) or (buffer[offset + 1].toInt() and 0xFF)

    fun readUInt32Be(buffer: ByteArray, offset: Int): Long =
        ((buffer[offset].toLong() and 0xFF) shl 24) or
            ((buffer[offset + 1].toLong() and 0xFF) shl 16) or
            ((buffer[offset + 2].toLong() and 0xFF) shl 8) or
            (buffer[offset + 3].toLong() and 0xFF)

    /** Minimal MSB-first bit writer used to assemble the AudioSpecificConfig. */
    private class BitWriter {
        private val bytes = ArrayList<Byte>(8)
        private var current = 0
        private var bitCount = 0

        fun writeBit(value: Boolean) = writeBits(if (value) 1 else 0, 1)

        fun writeBits(value: Int, count: Int) {
            for (bit in count - 1 downTo 0) {
                current = (current shl 1) or ((value ushr bit) and 1)
                bitCount++
                if (bitCount == 8) {
                    bytes.add(current.toByte())
                    current = 0
                    bitCount = 0
                }
            }
        }

        fun toByteArray(): ByteArray {
            if (bitCount > 0) {
                current = current shl (8 - bitCount) // pad with zero bits
                bytes.add(current.toByte())
                current = 0
                bitCount = 0
            }
            return ByteArray(bytes.size) { bytes[it] }
        }
    }
}
