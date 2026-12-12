package com.airplay.tv.protocol.fairplay.v2

import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * FairPlay v2 (selector 2 / SAP) receiver primitives for AirPlay.
 *
 * Kotlin port of the UxPlay reference implementation
 * `tools/crypto/fpv2_ref/fairplay_v2.c` (LGPL-2.1+, Copyright (C) 2026 Omar Roth),
 * which is a clean-room implementation derived from Apple CoreFP black-box traces.
 * Line references below point into that vendored file.
 *
 * Protocol shape (all records carry the 12-byte `FPLY` v2.1 header):
 *
 * ```
 * /fp-setup 16 bytes   (record type 1, payload 4)  -> 142-byte response (type 2)
 *   payload: { 2, 0, mode, 0xbb } ; response[12]=2, response[13]=mode,
 *   response[14..141] = encrypt_sap(mode, receiver_sap)
 *
 * /fp-setup 164 bytes  (record type 3, payload 152) -> 32-byte response (type 4)
 *   payload: { mode, 0x8f, 0x1a, 0x9c, encrypt_sap(sender_sap), hmac }
 *   response: type 4 header + 20-byte confirmation HMAC echoed from the request
 *
 * SETUP ekey 72 bytes  -> 16-byte AES media key
 * ```
 *
 * The custom selector-2 SAP transform (non-standard AES variant) lives in
 * [FairPlayV2SapCipher]; this class does the record validation, state machine,
 * SHA-1/MD5 derived keys, HMAC-SHA1 confirmation and the AES-128-ECB media key
 * unwrap via JCE.
 *
 * Instances are stateful and not thread-safe; callers must serialize access
 * (e.g. the `FairPlayEngine` methods are `@Synchronized`). All public methods
 * return `null` where the C code returns `FAIRPLAY_V2_INVALID` / `_CRYPTO`.
 */
class FairPlayV2(private val random: SecureRandom = SecureRandom()) {

    private val receiverSap = ByteArray(SAP_SIZE)
    private val senderSap = ByteArray(SAP_SIZE)

    /** C `mode` field (0..3), only meaningful once a setup was accepted. */
    private var currentMode = 0
    private var setupDone = false
    private var handshakeDone = false

    init {
        // fairplay_v2_init(), C lines 467-480: calloc gives byte 0 = 0, then
        // byte 1 = 1 and bytes 2..127 come from RAND_bytes.
        val tail = ByteArray(SAP_SIZE - 2)
        random.nextBytes(tail)
        tail.copyInto(receiverSap, 2)
        receiverSap[1] = 1
        tail.fill(0)
    }

    /** Mode negotiated by the accepted setup request, or 0 before setup. */
    val mode: Int get() = currentMode

    /** True after a valid selector-2 setup produced a response. */
    val hasSetup: Boolean get() = setupDone

    /** True after the handshake confirmation was verified. */
    val hasHandshake: Boolean get() = handshakeDone

    /**
     * Copy of the receiver SAP. Diagnostic/test hook only: the SAP is secret
     * session material and is only ever sent encrypted inside the setup reply.
     */
    fun receiverSapSnapshot(): ByteArray = receiverSap.copyOf()

    /**
     * Restores the "fresh context" state without touching the receiver SAP
     * (equivalent to destroying and re-initialising a context when the SAP does
     * not need to change; [FairPlayEngine][com.airplay.tv.protocol.fairplay.FairPlayEngine]
     * creates a new instance per setup instead).
     */
    fun reset() {
        currentMode = 0
        setupDone = false
        handshakeDone = false
        senderSap.fill(0)
    }

    /**
     * Processes the first `/fp-setup` POST (16 bytes), C lines 491-518.
     *
     * @param request exactly 16 bytes: `FPLY` 02 01 01 00 len=4 | 02 00 mode BB
     * @return the 142-byte setup response (header + `encrypt_sap(receiver_sap)`),
     *         or `null` if the record is malformed / mode unsupported.
     */
    fun setup(request: ByteArray): ByteArray? {
        // C resets session state before validating the request.
        setupDone = false
        handshakeDone = false
        senderSap.fill(0)

        if (request.size != SETUP_REQUEST_SIZE ||
            !validRecord(request, TYPE_SETUP, SETUP_PAYLOAD_SIZE) ||
            (request[12].toInt() and 0xFF) != SETUP_CONSTANT ||
            (request[13].toInt() and 0xFF) != 0 ||
            (request[14].toInt() and 0xFF) >= MAX_MODE ||
            (request[15].toInt() and 0xFF) != 0xBB
        ) {
            return null
        }

        val requestMode = request[14].toInt() and 0xFF
        val encryptedSap = FairPlayV2SapCipher.encryptSap(requestMode, receiverSap) ?: return null

        val response = ByteArray(SETUP_RESPONSE_SIZE)
        recordHeader(response, TYPE_SETUP_RESPONSE, SETUP_RESPONSE_PAYLOAD_SIZE)
        response[12] = SETUP_CONSTANT.toByte()
        response[13] = requestMode.toByte()
        encryptedSap.copyInto(response, 14)

        currentMode = requestMode
        setupDone = true
        handshakeDone = false
        senderSap.fill(0)
        return response
    }

    /**
     * Processes the second `/fp-setup` POST (164 bytes), C lines 520-554:
     * decrypts the sender SAP, recomputes the confirmation HMAC and compares it
     * in constant time.
     *
     * @return the 32-byte response (type-4 header + echoed confirmation), or
     *         `null` if the handshake was rejected (state is cleared, as in C).
     */
    fun handshake(request: ByteArray): ByteArray? {
        handshakeDone = false
        senderSap.fill(0)

        if (!setupDone ||
            request.size != HANDSHAKE_REQUEST_SIZE ||
            !validRecord(request, TYPE_HANDSHAKE, HANDSHAKE_PAYLOAD_SIZE) ||
            (request[12].toInt() and 0xFF) != currentMode ||
            (request[13].toInt() and 0xFF) != 0x8F ||
            (request[14].toInt() and 0xFF) != 0x1A ||
            (request[15].toInt() and 0xFF) != 0x9C
        ) {
            return null
        }

        val decryptedSenderSap =
            FairPlayV2SapCipher.decryptSap(currentMode, request.copyOfRange(16, 16 + SAP_SIZE))
                ?: return null
        val expected = confirmation(decryptedSenderSap, receiverSap)
        if (expected == null) {
            decryptedSenderSap.fill(0)
            return null
        }
        val received = request.copyOfRange(144, 144 + CONFIRMATION_SIZE)
        if (!MessageDigest.isEqual(expected, received)) {
            // CRYPTO_memcmp == 0 check failed (C line 543): clear state, reject.
            expected.fill(0)
            decryptedSenderSap.fill(0)
            return null
        }

        decryptedSenderSap.copyInto(senderSap)
        decryptedSenderSap.fill(0)

        val response = ByteArray(HANDSHAKE_RESPONSE_SIZE)
        recordHeader(response, TYPE_HANDSHAKE_RESPONSE, HANDSHAKE_RESPONSE_PAYLOAD_SIZE)
        expected.copyInto(response, 12)
        expected.fill(0)

        handshakeDone = true
        return response
    }

    /**
     * Decrypts and authenticates the 72-byte selector-2 SETUP ekey blob into the
     * 16-byte AES media key, C lines 556-616.
     *
     * ekey layout: `FPLY 01 02 01 00 | be32(60) | be32(0) | xor_pad(16) |
     * be32(16) | hmac_sha1(20) | aes128_ecb_wrapped_key(16)`.
     *
     * @return the 16-byte AES key, or `null` when the blob is malformed, the
     *         handshake is incomplete or the HMAC does not authenticate.
     */
    fun decryptKey(encryptedKey: ByteArray): ByteArray? {
        if (!handshakeDone) return null
        if (encryptedKey.size != ENCRYPTED_KEY_SIZE) return null
        if (!hasEncryptedKeyHeader(encryptedKey)) return null

        // derive_wrapping_key / derive_mac_key (C lines 397-430).
        val wrappingKey = deriveWrappingKey(senderSap, receiverSap)
        val macKey = deriveMacKey(senderSap, receiverSap)

        var recovered: ByteArray? = null
        var authenticated: ByteArray? = null
        try {
            // decrypt_wrapped_block (C lines 432-447).
            val block = decryptWrappedBlock(wrappingKey, encryptedKey.copyOfRange(56, 72))
                ?: return null
            recovered = block
            // XOR with encrypted_key[16..31] (C lines 585-587).
            for (i in 0 until MEDIA_KEY_SIZE) {
                block[i] = ((block[i].toInt() and 0xFF) xor
                    (encryptedKey[16 + i].toInt() and 0xFF)).toByte()
            }

            // HMAC-SHA1 over encrypted_key[0..35] || recovered (C lines 589-604).
            val input = ByteArray(36 + MEDIA_KEY_SIZE)
            authenticated = input
            encryptedKey.copyInto(input, 0, 0, 36)
            block.copyInto(input, 36)
            val expectedMac = hmacSha1(macKey, input)
            val receivedMac = encryptedKey.copyOfRange(36, 36 + CONFIRMATION_SIZE)
            if (!MessageDigest.isEqual(expectedMac, receivedMac)) {
                return null
            }

            // C copies `recovered` into raw_key (line 606); hand the caller a copy.
            return block.copyOf(MEDIA_KEY_SIZE)
        } finally {
            wrappingKey.fill(0)
            macKey.fill(0)
            recovered?.fill(0)
            authenticated?.fill(0)
        }
    }

    // ------------------------------------------------------------------
    // JCE / helper layer around the C primitives
    // ------------------------------------------------------------------

    /** C `derive_mac_key`, lines 396-412: SHA1(mac_prefix || s || r || mac_suffix). */
    private fun deriveMacKey(sender: ByteArray, receiver: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update(MAC_PREFIX)
        digest.update(sender)
        digest.update(receiver)
        digest.update(MAC_SUFFIX)
        return digest.digest()
    }

    /** C `derive_wrapping_key`, lines 414-430: MD5(wrapping_prefix || s || r || wrapping_suffix). */
    private fun deriveWrappingKey(sender: ByteArray, receiver: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("MD5")
        digest.update(WRAPPING_PREFIX)
        digest.update(sender)
        digest.update(receiver)
        digest.update(WRAPPING_SUFFIX)
        return digest.digest()
    }

    /**
     * C `confirmation`, lines 449-465: HMAC-SHA1(key = derive_mac_key(s, r),
     * data = { 2, 2 }). Returns `null` only if the JCE cannot provide HMAC-SHA1.
     */
    private fun confirmation(sender: ByteArray, receiver: ByteArray): ByteArray? {
        val key = deriveMacKey(sender, receiver)
        return try {
            hmacSha1(key, CONFIRMATION_INPUT)
        } finally {
            key.fill(0)
        }
    }

    /**
     * C `decrypt_wrapped_block`, lines 432-447: AES-128-ECB, no padding.
     * Returns `null` on a JCE crypto error (`FAIRPLAY_V2_CRYPTO` in C).
     */
    private fun decryptWrappedBlock(key: ByteArray, encrypted: ByteArray): ByteArray? {
        return try {
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
            cipher.doFinal(encrypted)
        } catch (e: GeneralSecurityException) {
            null
        }
    }

    private fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray {
        return try {
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(key, "HmacSHA1"))
            mac.doFinal(data)
        } catch (e: GeneralSecurityException) {
            // HmacSHA1 is mandatory in every JVM/Android JCE provider; this would
            // be an environment bug, so fail loudly instead of misreporting data.
            throw IllegalStateException("HmacSHA1 unavailable", e)
        }
    }

    // ------------------------------------------------------------------
    // FPLY record helpers, C lines 363-394
    // ------------------------------------------------------------------

    private fun validRecord(record: ByteArray, type: Int, payloadLength: Int): Boolean {
        if (record.size < RECORD_HEADER_SIZE) return false
        return (record[0].toInt() and 0xFF) == 'F'.code &&
            (record[1].toInt() and 0xFF) == 'P'.code &&
            (record[2].toInt() and 0xFF) == 'L'.code &&
            (record[3].toInt() and 0xFF) == 'Y'.code &&
            (record[4].toInt() and 0xFF) == RECORD_VERSION_MAJOR &&
            (record[5].toInt() and 0xFF) == RECORD_VERSION_MINOR &&
            (record[6].toInt() and 0xFF) == type &&
            (record[7].toInt() and 0xFF) == 0 &&
            loadBe32(record, 8) == payloadLength
    }

    private fun recordHeader(record: ByteArray, type: Int, payloadLength: Int) {
        record[0] = 'F'.code.toByte()
        record[1] = 'P'.code.toByte()
        record[2] = 'L'.code.toByte()
        record[3] = 'Y'.code.toByte()
        record[4] = RECORD_VERSION_MAJOR.toByte()
        record[5] = RECORD_VERSION_MINOR.toByte()
        record[6] = type.toByte()
        record[7] = 0
        storeBe32(record, 8, payloadLength)
    }

    /** C `load_be32`, lines 363-367. */
    private fun loadBe32(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
    }

    /** C `store_be32`, lines 369-376. */
    private fun storeBe32(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value ushr 24).toByte()
        data[offset + 1] = (value ushr 16).toByte()
        data[offset + 2] = (value ushr 8).toByte()
        data[offset + 3] = value.toByte()
    }

    /** C lines 572-575: magic, payload length 60, reserved 0, key length 16. */
    private fun hasEncryptedKeyHeader(encryptedKey: ByteArray): Boolean {
        return (encryptedKey[0].toInt() and 0xFF) == 'F'.code &&
            (encryptedKey[1].toInt() and 0xFF) == 'P'.code &&
            (encryptedKey[2].toInt() and 0xFF) == 'L'.code &&
            (encryptedKey[3].toInt() and 0xFF) == 'Y'.code &&
            (encryptedKey[4].toInt() and 0xFF) == EKEY_VERSION_MEDIA &&
            (encryptedKey[5].toInt() and 0xFF) == EKEY_VERSION_MINOR &&
            (encryptedKey[6].toInt() and 0xFF) == EKEY_TYPE_KEY &&
            (encryptedKey[7].toInt() and 0xFF) == 0 &&
            loadBe32(encryptedKey, 8) == EKEY_PAYLOAD_SIZE &&
            loadBe32(encryptedKey, 12) == 0 &&
            loadBe32(encryptedKey, 32) == MEDIA_KEY_SIZE
    }

    companion object {
        /** SAP length in bytes (C: `uint8_t receiver_sap[128]`). */
        const val SAP_SIZE = 128

        /** First `/fp-setup` request/response sizes (C header + 130-byte payload). */
        const val SETUP_REQUEST_SIZE = 16
        const val SETUP_RESPONSE_SIZE = 142

        /** Second `/fp-setup` request/response sizes (C header + 152/20-byte payloads). */
        const val HANDSHAKE_REQUEST_SIZE = 164
        const val HANDSHAKE_RESPONSE_SIZE = 32

        /** SETUP ekey blob and unwrapped media key sizes. */
        const val ENCRYPTED_KEY_SIZE = 72
        const val MEDIA_KEY_SIZE = 16

        /** Number of supported normalisation modes; C rejects `mode >= 4`. */
        const val MAX_MODE = 4

        private const val RECORD_HEADER_SIZE = 12
        private const val RECORD_VERSION_MAJOR = 2
        private const val RECORD_VERSION_MINOR = 1
        private const val TYPE_SETUP = 1
        private const val TYPE_SETUP_RESPONSE = 2
        private const val TYPE_HANDSHAKE = 3
        private const val TYPE_HANDSHAKE_RESPONSE = 4
        private const val SETUP_PAYLOAD_SIZE = 4
        private const val SETUP_RESPONSE_PAYLOAD_SIZE = 130
        private const val HANDSHAKE_PAYLOAD_SIZE = 152
        private const val HANDSHAKE_RESPONSE_PAYLOAD_SIZE = 20
        private const val SETUP_CONSTANT = 2
        private const val CONFIRMATION_SIZE = 20

        private const val EKEY_VERSION_MEDIA = 1
        private const val EKEY_VERSION_MINOR = 2
        private const val EKEY_TYPE_KEY = 1
        private const val EKEY_PAYLOAD_SIZE = 60

        /** C lines 128-139: fixed HMAC/wrapping key prefixes and suffixes. */
        private val MAC_PREFIX = "asdiuAD8AKA9a>/?".encodeToByteArray()
        private val MAC_SUFFIX = "!D4H&2*203kjgha9".encodeToByteArray()
        private val WRAPPING_PREFIX = "#l*GY&cqnwo*&5sd".encodeToByteArray()
        private val WRAPPING_SUFFIX = "57bv&%niulqpdg3z".encodeToByteArray()

        /** C line 452: HMAC input `{2, 2}`. */
        private val CONFIRMATION_INPUT = byteArrayOf(2, 2)

        /**
         * Creates an engine whose receiver SAP is fixed to [receiverSap] instead
         * of being generated from [random]. Used by deterministic vector tests
         * (`tools/crypto/fpv2_ref/vectors.json`) and cross-implementation checks.
         */
        fun withReceiverSap(receiverSap: ByteArray, random: SecureRandom = SecureRandom()): FairPlayV2 {
            require(receiverSap.size == SAP_SIZE) {
                "receiver SAP must be $SAP_SIZE bytes, got ${receiverSap.size}"
            }
            return FairPlayV2(random).also { engine -> receiverSap.copyInto(engine.receiverSap) }
        }
    }
}
