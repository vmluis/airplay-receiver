package com.airplay.tv.protocol.fairplay.v2

/**
 * Byte-for-byte Kotlin port of the selector-2 SAP block transform from the UxPlay
 * reference implementation (`tools/crypto/fpv2_ref/fairplay_v2.c`).
 *
 * The reference implementation is a "clean-room AirPlay FairPlay selector-2
 * receiver" whose transform is an algebraically normalized AES-like block cipher
 * with mode-specific input/output/chain masks and a fixed set of encoded round
 * keys. It is **not** standard AES, so the JCE `Cipher` cannot be used here: the
 * S-box, key decoding, GF(2^8) arithmetic, ShiftRows and MixColumns are ported
 * exactly. JCE is only used for standard primitives (SHA-1, MD5, HMAC-SHA1 and
 * AES-128-ECB key unwrapping) in [FairPlayV2].
 *
 * References below are line numbers in the vendored C file
 * `tools/crypto/fpv2_ref/fairplay_v2.c` (sha256
 * `aaa3d2dbdb7d1456e11f143284e4631e7f59db06574280baee8474a9971272ba`).
 *
 * Not thread-safe; [FairPlayV2] serializes access per engine instance.
 */
internal object FairPlayV2SapCipher {

    /** FairPlay SAPs are always 128 bytes (8 blocks) — C: `uint8_t sap[128]`. */
    const val SAP_SIZE = 128

    /** Supported normalisation modes (C: `mode >= 4` is rejected). */
    const val MODE_COUNT = 4

    private const val BLOCK_SIZE = 16
    private const val BLOCK_COUNT = SAP_SIZE / BLOCK_SIZE

    /** AES S-box, C lines 41-58. */
    private val AES_SBOX = intArrayOf(
        0x63, 0x7c, 0x77, 0x7b, 0xf2, 0x6b, 0x6f, 0xc5, 0x30, 0x01, 0x67, 0x2b, 0xfe, 0xd7, 0xab, 0x76,
        0xca, 0x82, 0xc9, 0x7d, 0xfa, 0x59, 0x47, 0xf0, 0xad, 0xd4, 0xa2, 0xaf, 0x9c, 0xa4, 0x72, 0xc0,
        0xb7, 0xfd, 0x93, 0x26, 0x36, 0x3f, 0xf7, 0xcc, 0x34, 0xa5, 0xe5, 0xf1, 0x71, 0xd8, 0x31, 0x15,
        0x04, 0xc7, 0x23, 0xc3, 0x18, 0x96, 0x05, 0x9a, 0x07, 0x12, 0x80, 0xe2, 0xeb, 0x27, 0xb2, 0x75,
        0x09, 0x83, 0x2c, 0x1a, 0x1b, 0x6e, 0x5a, 0xa0, 0x52, 0x3b, 0xd6, 0xb3, 0x29, 0xe3, 0x2f, 0x84,
        0x53, 0xd1, 0x00, 0xed, 0x20, 0xfc, 0xb1, 0x5b, 0x6a, 0xcb, 0xbe, 0x39, 0x4a, 0x4c, 0x58, 0xcf,
        0xd0, 0xef, 0xaa, 0xfb, 0x43, 0x4d, 0x33, 0x85, 0x45, 0xf9, 0x02, 0x7f, 0x50, 0x3c, 0x9f, 0xa8,
        0x51, 0xa3, 0x40, 0x8f, 0x92, 0x9d, 0x38, 0xf5, 0xbc, 0xb6, 0xda, 0x21, 0x10, 0xff, 0xf3, 0xd2,
        0xcd, 0x0c, 0x13, 0xec, 0x5f, 0x97, 0x44, 0x17, 0xc4, 0xa7, 0x7e, 0x3d, 0x64, 0x5d, 0x19, 0x73,
        0x60, 0x81, 0x4f, 0xdc, 0x22, 0x2a, 0x90, 0x88, 0x46, 0xee, 0xb8, 0x14, 0xde, 0x5e, 0x0b, 0xdb,
        0xe0, 0x32, 0x3a, 0x0a, 0x49, 0x06, 0x24, 0x5c, 0xc2, 0xd3, 0xac, 0x62, 0x91, 0x95, 0xe4, 0x79,
        0xe7, 0xc8, 0x37, 0x6d, 0x8d, 0xd5, 0x4e, 0xa9, 0x6c, 0x56, 0xf4, 0xea, 0x65, 0x7a, 0xae, 0x08,
        0xba, 0x78, 0x25, 0x2e, 0x1c, 0xa6, 0xb4, 0xc6, 0xe8, 0xdd, 0x74, 0x1f, 0x4b, 0xbd, 0x8b, 0x8a,
        0x70, 0x3e, 0xb5, 0x66, 0x48, 0x03, 0xf6, 0x0e, 0x61, 0x35, 0x57, 0xb9, 0x86, 0xc1, 0x1d, 0x9e,
        0xe1, 0xf8, 0x98, 0x11, 0x69, 0xd9, 0x8e, 0x94, 0x9b, 0x1e, 0x87, 0xe9, 0xce, 0x55, 0x28, 0xdf,
        0x8c, 0xa1, 0x89, 0x0d, 0xbf, 0xe6, 0x42, 0x68, 0x41, 0x99, 0x2d, 0x0f, 0xb0, 0x54, 0xbb, 0x16,
    )

    /** Inverse S-box, built like C lines 339-341 (`inverse_sbox[aes_sbox[i]] = i`). */
    private val INVERSE_SBOX = IntArray(256).also { inverse ->
        AES_SBOX.forEachIndexed { index, value -> inverse[value] = index }
    }

    private fun zeros(): IntArray = IntArray(BLOCK_SIZE)

    /** Input masks per mode, C lines 60-65. */
    private val INPUT_MASKS: Array<IntArray> = arrayOf(
        zeros(),
        zeros(),
        intArrayOf(0x08, 0x0e, 0x31, 0x5d, 0xcc, 0xc1, 0x4e, 0x78, 0x90, 0x27, 0x54, 0xd8, 0x16, 0xda, 0x41, 0x38),
        zeros(),
    )

    /** Output masks per mode, C lines 67-72. */
    private val OUTPUT_MASKS: Array<IntArray> = arrayOf(
        intArrayOf(0xd7, 0x22, 0xa1, 0xba, 0xaa, 0x10, 0x8a, 0xf5, 0xc0, 0xd8, 0x0b, 0x3c, 0xff, 0xed, 0x93, 0xe1),
        intArrayOf(0x4b, 0x66, 0x8f, 0x57, 0xa9, 0x03, 0x86, 0x9d, 0xff, 0xdc, 0x78, 0x12, 0xb5, 0x70, 0x3e, 0xc5),
        intArrayOf(0xbc, 0xb7, 0x4b, 0xb1, 0xce, 0xdd, 0xd3, 0x5e, 0x09, 0xc8, 0x2a, 0x73, 0xe6, 0x63, 0x76, 0xee),
        intArrayOf(0x03, 0xe9, 0x4b, 0xd9, 0x12, 0xaf, 0x45, 0x8d, 0xc7, 0x7a, 0xf2, 0x51, 0x72, 0x6c, 0x16, 0xa5),
    )

    /** Chaining masks per mode, C lines 74-79. */
    private val CHAIN_MASKS: Array<IntArray> = arrayOf(
        intArrayOf(0x30, 0xe1, 0xe4, 0x4f, 0xaa, 0x03, 0x6e, 0x66, 0xde, 0xd2, 0x38, 0xde, 0xc6, 0x05, 0x20, 0x3a),
        intArrayOf(0x75, 0x6e, 0xb0, 0x0f, 0xe6, 0xfa, 0x0e, 0xa3, 0xb6, 0xf0, 0x8b, 0x77, 0xfc, 0x72, 0x46, 0x27),
        intArrayOf(0x1b, 0x5a, 0x63, 0x54, 0xa4, 0xf2, 0x59, 0x31, 0x77, 0x8e, 0xd0, 0x05, 0xbc, 0x0f, 0x72, 0xe4),
        intArrayOf(0x6a, 0x63, 0x60, 0xe5, 0xe0, 0xc5, 0xed, 0xa4, 0x76, 0x0f, 0x48, 0xd5, 0x5e, 0x80, 0x92, 0x84),
    )

    /** Encoded round keys per mode, C lines 81-126 (11 round keys x 16 bytes). */
    private val ROUND_KEYS_HEX: Array<String> = arrayOf(
        "523263286e2de137049c00832cd65607" +
            "0628a0846816a5207280964167be739d" +
            "aaa7fe01c2b15b21b031cd60d78fbefd" +
            "dd09aa0f1fb8f12eaf893c4e780682b3" +
            "ba1ac7b3a5a2369d0a2b0ad3722d8860" +
            "72de17f3d77c216edd572bbdaf7aa3dd" +
            "88d4d68a5fa8f7e482ffdc592d857f84" +
            "5f06895200ae7eb68251a2efafd4dd6b" +
            "97c7f62b9769889d15382a72baecf719" +
            "42af22dfd5c6aa42c0fe80307a127729" +
            "6a7826bfc28ca7b268baa64b2d9d49bf",
        "d5a9ce40a0f13f2229f9fc95e08eec56" +
            "8e837ccb618bcbd7015ec427a8d25093" +
            "39d0a009585b6bde5905aff9f1d7ff6a" +
            "33c6a2a86b9dc9763298668fc34f99e5" +
            "bf287b86d4b5b2f0e62dd47f25624d9a" +
            "05cbc3b9d17e71493753a5361231e8ac" +
            "e2505270332e2339047d860f164c6ea3" +
            "8bcf5837b8e17b0ebc9cfd01aad093a2" +
            "7b13629bc3f219957f6ee494d5be7736" +
            "cee667980d147e0d727a9a99a7c4edaf" +
            "afd5919340a4e654640182428969293a",
        "86989d3be7920dc2f5e37fd5f61124af" +
            "7494da7735e813a22e6ac2d994cda344" +
            "cb9ec155fe76d2f7d01c102e44d1b36a" +
            "f1f3c34e0f8511b9df9901979b48b2fd" +
            "abc4975aa44186e37bd88774e0903589" +
            "db5230bb7f13b65804cb312ce45b04a5" +
            "c2a036d2bdb3808ab978b1a65d23b503" +
            "a4754d9e19c6cd14a0be7cb2fd9dc9b1" +
            "7aa885ca636e48dec3d0346c3e4dfddd" +
            "82fc4478e1920ca6224238ca1c0fc517" +
            "7eedff55ed156b1c0842aafbfbe63371",
        "48cb53065e61a30ea823779991ed11e3" +
            "5c6b5d40f0605667e9369b7a54370eb8" +
            "c4c0316034a06707dd96fc7d89a1f2c5" +
            "f24997c7c6e9f0c01b7f0cbd92defe78" +
            "e7f22b88211bdb483a64d7f5a8ba298d" +
            "0357764a224cad0218287af7b092537a" +
            "6cbaacad4ef601af56de7b58e64c2822" +
            "058e3f234b783e8c1da645d4fbea6df6" +
            "02b27d2c49ca43a0546c0674af866b82" +
            "5dcd6e5514072df5406b2b81efed4003" +
            "3d2d5e53386c7df2add2e1aff7294558",
    )

    /**
     * Encrypts a 128-byte SAP, C lines 292-323 (`fairplay_v2_encrypt_sap`):
     * per block, `state = plaintext ^ input_mask [^ previous ^ chain_mask for
     * blocks > 0]`, then `encrypt_block`, then `ciphertext = state ^ output_mask`;
     * `previous` is the state after `encrypt_block` (i.e. ciphertext before the
     * output mask).
     *
     * @return 128-byte ciphertext or `null` for an unknown mode / wrong length.
     */
    fun encryptSap(mode: Int, plaintext: ByteArray): ByteArray? {
        if (mode !in 0 until MODE_COUNT || plaintext.size != SAP_SIZE) return null
        val keys = decodeRoundKeys(mode)
        val inputMask = INPUT_MASKS[mode]
        val outputMask = OUTPUT_MASKS[mode]
        val chainMask = CHAIN_MASKS[mode]
        val encrypted = ByteArray(SAP_SIZE)
        val previous = ByteArray(BLOCK_SIZE)
        for (block in 0 until BLOCK_COUNT) {
            val state = ByteArray(BLOCK_SIZE)
            for (i in 0 until BLOCK_SIZE) {
                var value = plaintext[block * BLOCK_SIZE + i].toInt() and 0xFF
                value = value xor inputMask[i]
                if (block > 0) {
                    value = value xor (previous[i].toInt() and 0xFF) xor chainMask[i]
                }
                state[i] = value.toByte()
            }
            encryptBlock(state, keys)
            state.copyInto(previous)
            for (i in 0 until BLOCK_SIZE) {
                encrypted[block * BLOCK_SIZE + i] =
                    ((state[i].toInt() and 0xFF) xor outputMask[i]).toByte()
            }
        }
        keys.fill(0)
        return encrypted
    }

    /**
     * Decrypts a 128-byte SAP, C lines 325-361 (`fairplay_v2_decrypt_sap`).
     * Mirror image of [encryptSap]; note that the chaining "previous" value is
     * the ciphertext **before** `decrypt_block` (C line 348/356), not the
     * recovered plaintext.
     *
     * @return 128-byte plaintext or `null` for an unknown mode / wrong length.
     */
    fun decryptSap(mode: Int, encrypted: ByteArray): ByteArray? {
        if (mode !in 0 until MODE_COUNT || encrypted.size != SAP_SIZE) return null
        val keys = decodeRoundKeys(mode)
        val inputMask = INPUT_MASKS[mode]
        val outputMask = OUTPUT_MASKS[mode]
        val chainMask = CHAIN_MASKS[mode]
        val plaintext = ByteArray(SAP_SIZE)
        val previous = ByteArray(BLOCK_SIZE)
        for (block in 0 until BLOCK_COUNT) {
            val state = ByteArray(BLOCK_SIZE)
            for (i in 0 until BLOCK_SIZE) {
                state[i] = ((encrypted[block * BLOCK_SIZE + i].toInt() and 0xFF) xor outputMask[i]).toByte()
            }
            val current = state.copyOf()
            decryptBlock(state, keys)
            for (i in 0 until BLOCK_SIZE) {
                var value = (state[i].toInt() and 0xFF) xor inputMask[i]
                if (block > 0) {
                    value = value xor (previous[i].toInt() and 0xFF) xor chainMask[i]
                }
                plaintext[block * BLOCK_SIZE + i] = value.toByte()
            }
            current.copyInto(previous)
        }
        keys.fill(0)
        return plaintext
    }

    // ------------------------------------------------------------------
    // Block cipher, C lines 141-361
    // ------------------------------------------------------------------

    /** `decode_round_keys`, C lines 151-170: 352 hex chars -> 11 x 16-byte keys. */
    private fun decodeRoundKeys(mode: Int): ByteArray {
        val encoded = ROUND_KEYS_HEX[mode]
        check(encoded.length == 11 * BLOCK_SIZE * 2) { "corrupt round key table for mode $mode" }
        val keys = ByteArray(11 * BLOCK_SIZE)
        for (i in keys.indices) {
            val high = hexNibble(encoded[2 * i])
            val low = hexNibble(encoded[2 * i + 1])
            check(high >= 0 && low >= 0) { "corrupt round key table for mode $mode" }
            keys[i] = ((high shl 4) or low).toByte()
        }
        return keys
    }

    private fun hexNibble(value: Char): Int = when (value) {
        in '0'..'9' -> value - '0'
        in 'a'..'f' -> value - 'a' + 10
        else -> -1
    }

    /** GF(2^8) multiplication, C lines 172-184. */
    private fun gfMultiply(aValue: Int, bValue: Int): Int {
        var a = aValue and 0xFF
        var b = bValue and 0xFF
        var product = 0
        while (b != 0) {
            if (b and 1 != 0) {
                product = product xor a
            }
            a = (a shl 1) xor (if (a and 0x80 != 0) 0x1B else 0)
            a = a and 0xFF
            b = b ushr 1
        }
        return product and 0xFF
    }

    /** ShiftRows, C lines 186-197. */
    private fun shiftRows(state: ByteArray) {
        val previous = state.copyOf()
        for (row in 0 until 4) {
            for (column in 0 until 4) {
                state[4 * column + row] = previous[4 * ((column + row) and 3) + row]
            }
        }
    }

    /** InverseShiftRows, C lines 199-210. */
    private fun inverseShiftRows(state: ByteArray) {
        val previous = state.copyOf()
        for (row in 0 until 4) {
            for (column in 0 until 4) {
                state[4 * column + row] = previous[4 * ((column - row + 4) and 3) + row]
            }
        }
    }

    /** MixColumns, C lines 212-225. */
    private fun mixColumns(state: ByteArray) {
        for (column in 0 until 4) {
            val offset = column * 4
            val a = state[offset].toInt() and 0xFF
            val b = state[offset + 1].toInt() and 0xFF
            val c = state[offset + 2].toInt() and 0xFF
            val d = state[offset + 3].toInt() and 0xFF
            state[offset] = (gfMultiply(a, 2) xor gfMultiply(b, 3) xor c xor d).toByte()
            state[offset + 1] = (a xor gfMultiply(b, 2) xor gfMultiply(c, 3) xor d).toByte()
            state[offset + 2] = (a xor b xor gfMultiply(c, 2) xor gfMultiply(d, 3)).toByte()
            state[offset + 3] = (gfMultiply(a, 3) xor b xor c xor gfMultiply(d, 2)).toByte()
        }
    }

    /** InverseMixColumns, C lines 227-240. */
    private fun inverseMixColumns(state: ByteArray) {
        for (column in 0 until 4) {
            val offset = column * 4
            val a = state[offset].toInt() and 0xFF
            val b = state[offset + 1].toInt() and 0xFF
            val c = state[offset + 2].toInt() and 0xFF
            val d = state[offset + 3].toInt() and 0xFF
            state[offset] = (gfMultiply(a, 14) xor gfMultiply(b, 11) xor gfMultiply(c, 13) xor gfMultiply(d, 9)).toByte()
            state[offset + 1] = (gfMultiply(a, 9) xor gfMultiply(b, 14) xor gfMultiply(c, 11) xor gfMultiply(d, 13)).toByte()
            state[offset + 2] = (gfMultiply(a, 13) xor gfMultiply(b, 9) xor gfMultiply(c, 14) xor gfMultiply(d, 11)).toByte()
            state[offset + 3] = (gfMultiply(a, 11) xor gfMultiply(b, 13) xor gfMultiply(c, 9) xor gfMultiply(d, 14)).toByte()
        }
    }

    /** AddRoundKey at `round`, C lines 242-249. */
    private fun xorRoundKey(state: ByteArray, keys: ByteArray, round: Int) {
        val base = round * BLOCK_SIZE
        for (i in 0 until BLOCK_SIZE) {
            state[i] = ((state[i].toInt() and 0xFF) xor (keys[base + i].toInt() and 0xFF)).toByte()
        }
    }

    private fun subBytes(state: ByteArray) {
        for (i in 0 until BLOCK_SIZE) {
            state[i] = AES_SBOX[state[i].toInt() and 0xFF].toByte()
        }
    }

    private fun inverseSubBytes(state: ByteArray) {
        for (i in 0 until BLOCK_SIZE) {
            state[i] = INVERSE_SBOX[state[i].toInt() and 0xFF].toByte()
        }
    }

    /** `encrypt_block`, C lines 251-269. */
    private fun encryptBlock(state: ByteArray, keys: ByteArray) {
        xorRoundKey(state, keys, 0)
        subBytes(state)
        shiftRows(state)
        for (round in 1 until 10) {
            mixColumns(state)
            xorRoundKey(state, keys, round)
            subBytes(state)
            shiftRows(state)
        }
        xorRoundKey(state, keys, 10)
    }

    /** `decrypt_block`, C lines 271-290. */
    private fun decryptBlock(state: ByteArray, keys: ByteArray) {
        xorRoundKey(state, keys, 10)
        for (round in 9 downTo 1) {
            inverseShiftRows(state)
            inverseSubBytes(state)
            xorRoundKey(state, keys, round)
            inverseMixColumns(state)
        }
        inverseShiftRows(state)
        inverseSubBytes(state)
        xorRoundKey(state, keys, 0)
    }
}
