package com.airplay.tv.video

/**
 * Minimal H.264 Sequence Parameter Set reader.
 *
 * AirPlay mirroring streams change resolution and profile on every reconnection, and the
 * protocol layer only forwards SPS/PPS as opaque NAL units. This parser extracts the
 * information the decoder needs to configure MediaCodec (visible width/height including the
 * frame cropping window) and to log the negotiated profile/level. It is intentionally tolerant:
 * any malformed or truncated SPS returns `null` instead of throwing.
 *
 * The input may be a raw NAL unit (first byte is the NAL header) or an Annex-B NAL unit with a
 * 3/4 byte start code prefix.
 */
object H264SpsParser {

    private const val NAL_TYPE_SPS = 7
    private const val MAX_SCALING_LIST_ENTRIES = 12
    private const val MAX_PIC_ORDER_CNT_CYCLE = 255
    private const val MAX_UE_LEADING_ZEROS = 31
    private const val MAX_DIMENSION = 8192

    /**
     * Profiles that carry the high profile extension fields (chroma_format_idc, bit depths and
     * optional scaling matrices) between `level_idc` and `seq_parameter_set_id`.
     */
    private val HIGH_PROFILES = setOf(
        100, // High
        110, // High 10
        122, // High 4:2:2
        244, // High 4:4:4 Predictive
        44,  // CAVLC 4:4:4 Intra
        83,  // Scalable Baseline
        86,  // Scalable High
        118, // Stereo High
        128, // Multiview High
        138, // Multiview Depth High
        139, // Enhanced Multiview Depth High
        134, // MFC High
        135, // MFC Depth High
    )

    /**
     * Returns `(width, height)` of the visible picture described by [spsNalUnit], including the
     * frame cropping window (a 1080p stream is coded as 1088 lines and cropped to 1080).
     * Returns `null` when the SPS cannot be parsed.
     */
    fun parseDimensions(spsNalUnit: ByteArray): Pair<Int, Int>? {
        val rbsp = toRbsp(spsNalUnit) ?: return null
        if (rbsp.size < 4) return null
        if ((rbsp[0].toInt() and 0x1F) != NAL_TYPE_SPS) return null

        return try {
            val reader = BitReader(rbsp, 1)
            val profileIdc = reader.readBits(8)

            reader.readBits(8) // constraint_set flags + reserved bits
            reader.readBits(8) // level_idc
            reader.readUe() // seq_parameter_set_id

            var chromaFormatIdc = 1
            var separateColourPlane = false
            if (profileIdc in HIGH_PROFILES) {
                val chroma = reader.readUe()
                if (chroma > 3) return null
                chromaFormatIdc = chroma.toInt()
                if (chromaFormatIdc == 3) {
                    separateColourPlane = reader.readBit() == 1
                }
                reader.readUe() // bit_depth_luma_minus8
                reader.readUe() // bit_depth_chroma_minus8
                reader.readBit() // qpprime_y_zero_transform_bypass_flag
                if (reader.readBit() == 1) {
                    val lists = if (chromaFormatIdc != 3) 8 else MAX_SCALING_LIST_ENTRIES
                    skipScalingLists(reader, lists)
                }
            }

            reader.readUe() // log2_max_frame_num_minus4
            val picOrderCntType = reader.readUe()
            when (picOrderCntType) {
                0L -> reader.readUe() // log2_max_pic_order_cnt_lsb_minus4
                1L -> {
                    reader.readBit() // delta_pic_order_always_zero_flag
                    reader.readSe() // offset_for_non_ref_pic
                    reader.readSe() // offset_for_top_to_bottom_field
                    val cycleLength = reader.readUe()
                    if (cycleLength < 0 || cycleLength > MAX_PIC_ORDER_CNT_CYCLE) return null
                    repeat(cycleLength.toInt()) { reader.readSe() }
                }
                2L -> Unit
                else -> return null
            }

            reader.readUe() // max_num_ref_frames
            reader.readBit() // gaps_in_frame_num_value_allowed_flag
            val picWidthInMbsMinus1 = reader.readUe()
            val picHeightInMapUnitsMinus1 = reader.readUe()
            val frameMbsOnly = reader.readBit() == 1
            if (!frameMbsOnly) {
                reader.readBit() // mb_adaptive_frame_field_flag
            }
            reader.readBit() // direct_8x8_inference_flag
            var cropLeft = 0L
            var cropRight = 0L
            var cropTop = 0L
            var cropBottom = 0L
            if (reader.readBit() == 1) {
                cropLeft = reader.readUe()
                cropRight = reader.readUe()
                cropTop = reader.readUe()
                cropBottom = reader.readUe()
            }

            if (picWidthInMbsMinus1 < 0 || picHeightInMapUnitsMinus1 < 0) return null
            if (picWidthInMbsMinus1 > 1024 || picHeightInMapUnitsMinus1 > 1024) return null

            val widthInMbs = (picWidthInMbsMinus1 + 1).toInt()
            val heightInMapUnits = (picHeightInMapUnitsMinus1 + 1).toInt()
            val frameHeightInMbs = (if (frameMbsOnly) 1 else 2) * heightInMapUnits
            var width = widthInMbs * 16
            var height = frameHeightInMbs * 16

            // Crop unit sizes from H.264 tables 6-1/6-2 (ChromaArrayType == 0 for monochrome or
            // separate colour planes, otherwise SubWidthC / SubHeightC of the chroma format).
            val chromaArrayType = if (separateColourPlane) 0 else chromaFormatIdc
            val cropUnitX: Int
            val cropUnitY: Int
            if (chromaArrayType == 0) {
                cropUnitX = 1
                cropUnitY = if (frameMbsOnly) 1 else 2
            } else {
                val subWidthC: Int
                val subHeightC: Int
                when (chromaArrayType) {
                    1 -> { subWidthC = 2; subHeightC = 2 } // 4:2:0
                    2 -> { subWidthC = 2; subHeightC = 1 } // 4:2:2
                    else -> { subWidthC = 1; subHeightC = 1 } // 4:4:4
                }
                cropUnitX = subWidthC
                cropUnitY = subHeightC * (if (frameMbsOnly) 1 else 2)
            }
            width -= cropUnitX * (cropLeft + cropRight).toInt()
            height -= cropUnitY * (cropTop + cropBottom).toInt()
            if (width > MAX_DIMENSION || height > MAX_DIMENSION) return null

            if (width <= 0 || height <= 0) return null
            width to height
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * Returns `(profile_idc, profile_compatibility, level_idc)` from the first three RBSP bytes
     * of the SPS, or `null` when the NAL unit is not an SPS.
     */
    fun parseProfileLevel(spsNalUnit: ByteArray): Triple<Int, Int, Int>? {
        val rbsp = toRbsp(spsNalUnit) ?: return null
        if (rbsp.size < 4) return null
        if ((rbsp[0].toInt() and 0x1F) != NAL_TYPE_SPS) return null
        return Triple(
            rbsp[1].toInt() and 0xFF,
            rbsp[2].toInt() and 0xFF,
            rbsp[3].toInt() and 0xFF,
        )
    }

    /** Strips the optional start code and removes emulation prevention bytes (EBSP -> RBSP). */
    private fun toRbsp(nalUnit: ByteArray): ByteArray? {
        if (nalUnit.isEmpty()) return null
        var payloadStart = 0
        var index = 0
        while (index + 2 < nalUnit.size) {
            if (nalUnit[index] == 0.toByte() &&
                nalUnit[index + 1] == 0.toByte() &&
                nalUnit[index + 2] == 1.toByte()
            ) {
                payloadStart = index + 3
                break
            }
            index++
        }
        if (payloadStart >= nalUnit.size) return null

        // Unescape 00 00 03 -> 00 00. The third byte is always an emulation prevention byte
        // when it follows two zero bytes, so removing it unconditionally is correct.
        var escapes = 0
        var scan = payloadStart
        while (scan + 2 < nalUnit.size) {
            if (nalUnit[scan] == 0.toByte() &&
                nalUnit[scan + 1] == 0.toByte() &&
                nalUnit[scan + 2] == 3.toByte()
            ) {
                escapes++
                scan += 3
            } else {
                scan++
            }
        }
        if (escapes == 0) {
            return nalUnit.copyOfRange(payloadStart, nalUnit.size)
        }

        val out = ByteArray(nalUnit.size - payloadStart - escapes)
        var source = payloadStart
        var target = 0
        while (source < nalUnit.size) {
            if (source + 2 < nalUnit.size &&
                nalUnit[source] == 0.toByte() &&
                nalUnit[source + 1] == 0.toByte() &&
                nalUnit[source + 2] == 3.toByte()
            ) {
                out[target++] = 0
                out[target++] = 0
                source += 3
            } else {
                out[target++] = nalUnit[source++]
            }
        }
        return out
    }

    private fun skipScalingLists(reader: BitReader, listCount: Int) {
        var lastScale = 8
        var nextScale = 8
        for (list in 0 until listCount) {
            val size = if (list < 6) 16 else 64
            for (j in 0 until size) {
                if (nextScale != 0) {
                    nextScale = (lastScale + reader.readSe() + 256) % 256
                }
                lastScale = if (nextScale == 0) lastScale else nextScale
            }
        }
    }

    /** MSB-first bit reader over an RBSP byte array. */
    private class BitReader(
        private val data: ByteArray,
        private var byteIndex: Int,
    ) {
        private var bitIndex = 0

        fun readBit(): Int {
            if (byteIndex >= data.size) throw IndexOutOfBoundsException("Truncated SPS")
            val bit = (data[byteIndex].toInt() ushr (7 - bitIndex)) and 1
            bitIndex++
            if (bitIndex == 8) {
                bitIndex = 0
                byteIndex++
            }
            return bit
        }

        fun readBits(count: Int): Int {
            var value = 0
            repeat(count) { value = (value shl 1) or readBit() }
            return value
        }

        fun readUe(): Long {
            var leadingZeros = 0
            while (readBit() == 0) {
                leadingZeros++
                if (leadingZeros > MAX_UE_LEADING_ZEROS) throw IllegalStateException("Invalid exp-Golomb code")
            }
            var value = (1L shl leadingZeros) - 1
            if (leadingZeros > 0) value += readBits(leadingZeros).toLong()
            return value
        }

        fun readSe(): Int {
            val code = readUe()
            val magnitude = ((code + 1) / 2)
            val value = if (code and 1L == 1L) magnitude else -magnitude
            return value.toInt()
        }
    }
}
