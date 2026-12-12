package com.airplay.tv.video

import com.airplay.tv.core.Logs

/**
 * Low level helpers for H.264/AVC elementary streams (ITU-T H.264 / ISO-IEC 14496-10, Annex B).
 *
 * AirPlay senders deliver mirroring video as AVCC access units: every NAL unit is preceded by
 * a 4 byte big-endian length and a single payload can carry several NAL units (typically
 * SPS + PPS + SEI + IDR for a key frame). MediaCodec, on the other hand, expects Annex-B
 * buffers delimited by start codes, which is exactly what [avccToAnnexB] produces.
 *
 * All functions are pure and allocation-only-on-output: they never modify the caller's bytes,
 * so protocol threads can keep reusing their receive buffers.
 */
object NalUnits {

    private const val TAG = "VideoDecoder"

    /** NAL unit type of an IDR slice (H.264 Table 7-1). */
    private const val TYPE_IDR_SLICE = 5

    private const val ZERO: Byte = 0
    private const val ONE: Byte = 1
    private val EMPTY = ByteArray(0)

    /**
     * Converts an AVCC payload (4 byte big-endian NAL lengths) to an Annex-B buffer.
     *
     * If [payload] is already Annex-B (it starts with a `00 00 01` / `00 00 00 01` start code)
     * a defensive copy is returned untouched, so callers that are not sure about the framing
     * can pass either representation. Malformed AVCC data is wrapped as a single Annex-B NAL
     * instead of throwing, because dropping a frame is always better than killing the network
     * thread.
     */
    fun avccToAnnexB(payload: ByteArray): ByteArray {
        if (payload.isEmpty()) return EMPTY
        if (startCodeLengthAt(payload, 0) != 0) return payload.copyOf()

        var position = 0
        var totalBytes = 0
        var units = 0
        while (position < payload.size) {
            if (position + 4 > payload.size) {
                units = -1
                break
            }
            val length = readBigEndianInt(payload, position)
            val remaining = payload.size - position - 4
            if (length <= 0 || length > remaining) {
                units = -1
                break
            }
            totalBytes += 4 + length
            position += 4 + length
            units++
        }

        if (units <= 0) {
            Logs.w(TAG, "Malformed AVCC payload (${payload.size} B); wrapping it as a single Annex-B NAL")
            return withStartCode(payload, 0, payload.size)
        }

        val out = ByteArray(totalBytes)
        var source = 0
        var target = 0
        while (source < payload.size) {
            val length = readBigEndianInt(payload, source)
            source += 4
            out[target++] = ZERO
            out[target++] = ZERO
            out[target++] = ZERO
            out[target++] = ONE
            payload.copyInto(out, target, source, source + length)
            target += length
            source += length
        }
        return out
    }

    /**
     * Returns true when [annexB] contains an IDR slice NAL unit, i.e. the access unit can be
     * decoded without previous frames. Used for the "drop non key frames first" policy of the
     * decoder input queue.
     */
    fun isKeyFrame(annexB: ByteArray): Boolean {
        var index = 0
        while (index < annexB.size) {
            val prefix = startCodeLengthAt(annexB, index)
            if (prefix == 0) {
                index++
                continue
            }
            val header = index + prefix
            if (header < annexB.size && (annexB[header].toInt() and 0x1F) == TYPE_IDR_SLICE) {
                return true
            }
            index = header + 1
        }
        return false
    }

    /**
     * Splits an Annex-B buffer into its NAL units.
     *
     * Every returned element is a standalone Annex-B NAL unit with a canonical 4 byte start
     * code (`00 00 00 01`) prefix; trailing zero padding between NAL units is removed. This
     * makes SPS/PPS extraction straightforward: the NAL header type is the low 5 bits of
     * `nal[4]`. When [annexB] does not contain any start code the whole buffer is returned as
     * a single (start-code prefixed) NAL unit.
     */
    fun split(annexB: ByteArray): List<ByteArray> {
        if (annexB.isEmpty()) return emptyList()

        val prefixPositions = ArrayList<Int>(4)
        var index = 0
        while (index + 2 < annexB.size) {
            if (annexB[index] == ZERO && annexB[index + 1] == ZERO && annexB[index + 2] == ONE) {
                prefixPositions.add(index)
                index += 3
            } else {
                index++
            }
        }

        if (prefixPositions.isEmpty()) {
            return listOf(withStartCode(annexB, 0, annexB.size))
        }

        val units = ArrayList<ByteArray>(prefixPositions.size)
        for (position in prefixPositions.indices) {
            val payloadStart = prefixPositions[position] + 3
            val nextPrefix = if (position + 1 < prefixPositions.size) {
                prefixPositions[position + 1]
            } else {
                annexB.size
            }
            var payloadEnd = nextPrefix
            // Annex-B allows trailing zero bytes between NAL units; never keep them, the value
            // of the next start code depends on whether it is 3 or 4 bytes long.
            while (payloadEnd > payloadStart && annexB[payloadEnd - 1] == ZERO) payloadEnd--
            if (payloadEnd > payloadStart) {
                units.add(withStartCode(annexB, payloadStart, payloadEnd))
            }
        }
        return units
    }

    private fun withStartCode(data: ByteArray, from: Int, to: Int): ByteArray {
        val out = ByteArray(4 + (to - from))
        out[0] = ZERO
        out[1] = ZERO
        out[2] = ZERO
        out[3] = ONE
        data.copyInto(out, 4, from, to)
        return out
    }

    private fun readBigEndianInt(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    private fun startCodeLengthAt(data: ByteArray, index: Int): Int {
        if (index + 3 <= data.size &&
            data[index] == ZERO && data[index + 1] == ZERO && data[index + 2] == ONE
        ) {
            return 3
        }
        if (index + 4 <= data.size &&
            data[index] == ZERO && data[index + 1] == ZERO &&
            data[index + 2] == ZERO && data[index + 3] == ONE
        ) {
            return 4
        }
        return 0
    }
}
