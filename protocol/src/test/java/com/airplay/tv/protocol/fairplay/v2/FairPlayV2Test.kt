package com.airplay.tv.protocol.fairplay.v2

import com.airplay.tv.core.hexToBytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cross-implementation verification of the FairPlay v2 (selector 2 / SAP) port.
 *
 * The expected values come from the *upstream C reference* compiled on macOS
 * (`tools/crypto/fpv2_ref/vectors.c` -> `vectors.json` -> generated
 * [FairPlayV2Vectors]); they are not produced by the Kotlin code. Coverage:
 *
 *  - the custom SAP block transform (all four modes), including decrypt round-trip;
 *  - setup (16 B -> 142 B), handshake (164 B -> 32 B) and decryptKey (72 B -> 16 B)
 *    for every mode;
 *  - state machine and record validation/negative paths;
 *  - an independent JCE reconstruction of the sender side (no C vectors involved)
 *    that exercises encrypt/decrypt symmetry and the unwrap inverse.
 *
 * C line references point to `tools/crypto/fpv2_ref/fairplay_v2.c`.
 */
class FairPlayV2Test {

    // ---------------------------------------------------------------- helpers

    private fun hex(value: String): ByteArray = value.hexToBytes()

    /** Engine with the same receiver SAP the C harness used (deterministic). */
    private fun cVectorEngine(): FairPlayV2 =
        FairPlayV2.withReceiverSap(hex(FairPlayV2Vectors.RECEIVER_SAP))

    private fun randomSap(): ByteArray =
        ByteArray(FairPlayV2.SAP_SIZE).also { SecureRandom().nextBytes(it) }

    private fun loadBe32(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    private fun storeBe32(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value ushr 24).toByte()
        data[offset + 1] = (value ushr 16).toByte()
        data[offset + 2] = (value ushr 8).toByte()
        data[offset + 3] = value.toByte()
    }

    private fun recordHeader(destination: ByteArray, offset: Int, type: Int, payloadLength: Int) {
        destination[offset] = 'F'.code.toByte()
        destination[offset + 1] = 'P'.code.toByte()
        destination[offset + 2] = 'L'.code.toByte()
        destination[offset + 3] = 'Y'.code.toByte()
        destination[offset + 4] = 2
        destination[offset + 5] = 1
        destination[offset + 6] = type.toByte()
        destination[offset + 7] = 0
        storeBe32(destination, offset + 8, payloadLength)
    }

    private fun buildSetupRequest(mode: Int): ByteArray {
        val request = ByteArray(FairPlayV2.SETUP_REQUEST_SIZE)
        recordHeader(request, 0, 1, 4)
        request[12] = 2
        request[13] = 0
        request[14] = mode.toByte()
        request[15] = 0xBB.toByte()
        return request
    }

    private fun digest(algorithm: String, vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance(algorithm)
        for (part in parts) digest.update(part)
        return digest.digest()
    }

    private fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        return mac.doFinal(data)
    }

    private fun aesEcbEncryptBlock(key: ByteArray, block: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(block)
    }

    // Constants from the C reference (lines 128-139) duplicated here on purpose:
    // the point is to rebuild sender-side records without reusing production code.
    private val macPrefix = "asdiuAD8AKA9a>/?".encodeToByteArray()
    private val macSuffix = "!D4H&2*203kjgha9".encodeToByteArray()
    private val wrappingPrefix = "#l*GY&cqnwo*&5sd".encodeToByteArray()
    private val wrappingSuffix = "57bv&%niulqpdg3z".encodeToByteArray()

    /** C `confirmation` (lines 449-465). */
    private fun confirmationFor(senderSap: ByteArray, receiverSap: ByteArray): ByteArray {
        val key = digest("SHA-1", macPrefix, senderSap, receiverSap, macSuffix)
        return hmacSha1(key, byteArrayOf(2, 2))
    }

    /**
     * Builds a 72-byte ekey record the way a sender does, i.e. the exact inverse
     * of `fairplay_v2_decrypt_key` (C lines 556-616), using only JCE.
     */
    private fun buildEncryptedKeyJce(
        senderSap: ByteArray,
        receiverSap: ByteArray,
        rawKey: ByteArray,
        xorPad: ByteArray,
    ): ByteArray {
        val wrappingKey = digest("MD5", wrappingPrefix, senderSap, receiverSap, wrappingSuffix)
        val macKey = digest("SHA-1", macPrefix, senderSap, receiverSap, macSuffix)
        val masked = ByteArray(16) { i -> (rawKey[i].toInt() xor xorPad[i].toInt()).toByte() }
        val wrapped = aesEcbEncryptBlock(wrappingKey, masked)

        val ekey = ByteArray(FairPlayV2.ENCRYPTED_KEY_SIZE)
        recordHeader(ekey, 0, 1, 60)
        ekey[4] = 1
        ekey[5] = 2
        ekey[6] = 1
        ekey[7] = 0
        storeBe32(ekey, 8, 60)
        storeBe32(ekey, 12, 0)
        xorPad.copyInto(ekey, 16)
        storeBe32(ekey, 32, 16)
        wrapped.copyInto(ekey, 56)

        val authenticated = ByteArray(52)
        ekey.copyInto(authenticated, 0, 0, 36)
        rawKey.copyInto(authenticated, 36)
        hmacSha1(macKey, authenticated).copyInto(ekey, 36)
        return ekey
    }

    // ------------------------------------------------------------- C vectors

    @Test
    fun `SAP cipher transform matches C reference for all modes`() {
        val plaintext = hex(FairPlayV2Vectors.SAP_PLAINTEXT)
        assertEquals(FairPlayV2SapCipher.SAP_SIZE, plaintext.size)
        for (mode in 0 until FairPlayV2SapCipher.MODE_COUNT) {
            val expectedCiphertext = hex(FairPlayV2Vectors.SAP_CIPHERTEXT[mode])
            val actualCiphertext = FairPlayV2SapCipher.encryptSap(mode, plaintext)
            assertArrayEquals("mode $mode encrypt_sap", expectedCiphertext, actualCiphertext)
            assertArrayEquals(
                "mode $mode decrypt_sap of C ciphertext",
                plaintext,
                FairPlayV2SapCipher.decryptSap(mode, expectedCiphertext),
            )
            assertArrayEquals(
                "mode $mode Kotlin round-trip",
                plaintext,
                FairPlayV2SapCipher.decryptSap(mode, actualCiphertext!!),
            )
        }
    }

    @Test
    fun `SAP cipher rejects unknown modes and wrong lengths`() {
        val plaintext = hex(FairPlayV2Vectors.SAP_PLAINTEXT)
        assertNull(FairPlayV2SapCipher.encryptSap(-1, plaintext))
        assertNull(FairPlayV2SapCipher.encryptSap(FairPlayV2SapCipher.MODE_COUNT, plaintext))
        assertNull(FairPlayV2SapCipher.encryptSap(2, plaintext.copyOf(127)))
        assertNull(FairPlayV2SapCipher.decryptSap(-1, plaintext))
        assertNull(FairPlayV2SapCipher.decryptSap(FairPlayV2SapCipher.MODE_COUNT, plaintext))
        assertNull(FairPlayV2SapCipher.decryptSap(2, plaintext.copyOf(129)))
    }

    @Test
    fun `setup matches C reference for all modes`() {
        for (modeVectors in FairPlayV2Vectors.MODES) {
            val engine = cVectorEngine()
            val response = engine.setup(hex(modeVectors.setupRequest))
            assertNotNull("mode ${modeVectors.mode}: setup response", response)
            assertEquals(FairPlayV2.SETUP_RESPONSE_SIZE, response!!.size)
            assertArrayEquals(
                "mode ${modeVectors.mode}: setup response",
                hex(modeVectors.setupResponse),
                response,
            )
            assertEquals(modeVectors.mode, engine.mode)
            assertTrue(engine.hasSetup)
            assertFalse(engine.hasHandshake)
        }
    }

    @Test
    fun `handshake matches C reference for all modes`() {
        for (modeVectors in FairPlayV2Vectors.MODES) {
            val engine = cVectorEngine()
            assertNotNull(engine.setup(hex(modeVectors.setupRequest)))
            val response = engine.handshake(hex(modeVectors.handshakeRequest))
            assertNotNull("mode ${modeVectors.mode}: handshake response", response)
            assertEquals(FairPlayV2.HANDSHAKE_RESPONSE_SIZE, response!!.size)
            assertArrayEquals(
                "mode ${modeVectors.mode}: handshake response",
                hex(modeVectors.handshakeResponse),
                response,
            )
            assertTrue(engine.hasHandshake)
        }
    }

    @Test
    fun `decryptKey matches C reference`() {
        val modeVectors = FairPlayV2Vectors.MODES[2] // the C harness stores mode 2 ekey fixtures
        val engine = cVectorEngine()
        assertNotNull(engine.setup(hex(modeVectors.setupRequest)))
        assertNotNull(engine.handshake(hex(modeVectors.handshakeRequest)))
        val key = engine.decryptKey(hex(FairPlayV2Vectors.ENCRYPTED_KEY))
        assertNotNull("decryptKey result", key)
        assertEquals(FairPlayV2.MEDIA_KEY_SIZE, key!!.size)
        assertArrayEquals(hex(FairPlayV2Vectors.RAW_KEY), key)
    }

    @Test
    fun `full selector-2 session matches C reference for all modes`() {
        for (modeVectors in FairPlayV2Vectors.MODES) {
            val engine = cVectorEngine()
            val setupResponse = engine.setup(hex(modeVectors.setupRequest))
            assertArrayEquals(
                "mode ${modeVectors.mode}: setup",
                hex(modeVectors.setupResponse),
                setupResponse,
            )
            val handshakeResponse = engine.handshake(hex(modeVectors.handshakeRequest))
            assertArrayEquals(
                "mode ${modeVectors.mode}: handshake",
                hex(modeVectors.handshakeResponse),
                handshakeResponse,
            )
            assertArrayEquals(
                "mode ${modeVectors.mode}: media key",
                hex(FairPlayV2Vectors.RAW_KEY),
                engine.decryptKey(hex(FairPlayV2Vectors.ENCRYPTED_KEY)),
            )
        }
    }

    // --------------------------------------------------------------- state

    @Test
    fun `receiver SAP layout mirrors fairplay_v2_init`() {
        val engine = FairPlayV2()
        val sap = engine.receiverSapSnapshot()
        assertEquals(FairPlayV2.SAP_SIZE, sap.size)
        assertEquals("byte 0 comes from calloc", 0, sap[0].toInt())
        assertEquals("byte 1 is forced to 1", 1, sap[1].toInt())
        val other = FairPlayV2()
        assertFalse("two engines must get different SAPs", sap.contentEquals(other.receiverSapSnapshot()))
        assertArrayEquals(
            "fixed SAP override is honoured",
            hex(FairPlayV2Vectors.RECEIVER_SAP),
            cVectorEngine().receiverSapSnapshot(),
        )
    }

    @Test
    fun `setup is deterministic for a fixed receiver SAP`() {
        val request = buildSetupRequest(2)
        val first = cVectorEngine().setup(request)
        val second = cVectorEngine().setup(request)
        assertArrayEquals(first, second)
    }

    @Test
    fun `setup clears a previous handshake session`() {
        val engine = cVectorEngine()
        val modeVectors = FairPlayV2Vectors.MODES[2]
        assertNotNull(engine.setup(hex(modeVectors.setupRequest)))
        assertNotNull(engine.handshake(hex(modeVectors.handshakeRequest)))
        assertTrue(engine.hasHandshake)

        assertNotNull(engine.setup(hex(modeVectors.setupRequest)))
        assertTrue(engine.hasSetup)
        assertFalse("re-setup must invalidate the handshake", engine.hasHandshake)
        assertNull("decryptKey must fail after re-setup", engine.decryptKey(hex(FairPlayV2Vectors.ENCRYPTED_KEY)))
    }

    @Test
    fun `reset clears session state but keeps the SAP`() {
        val engine = cVectorEngine()
        val sapBefore = engine.receiverSapSnapshot()
        val modeVectors = FairPlayV2Vectors.MODES[2]
        assertNotNull(engine.setup(hex(modeVectors.setupRequest)))
        assertNotNull(engine.handshake(hex(modeVectors.handshakeRequest)))
        engine.reset()
        assertFalse(engine.hasSetup)
        assertFalse(engine.hasHandshake)
        assertArrayEquals(sapBefore, engine.receiverSapSnapshot())
        assertNull(engine.decryptKey(hex(FairPlayV2Vectors.ENCRYPTED_KEY)))
    }

    @Test
    fun `withReceiverSap validates the SAP length`() {
        assertThrows(IllegalArgumentException::class.java) {
            FairPlayV2.withReceiverSap(ByteArray(127))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FairPlayV2.withReceiverSap(ByteArray(129))
        }
    }

    // ----------------------------------------------------------- negative

    @Test
    fun `setup rejects malformed selector-2 records`() {
        val valid = buildSetupRequest(2)
        val malformed = linkedMapOf<String, ByteArray>(
            "wrong length" to valid.copyOf(15),
            "bad magic" to valid.copyOf().also { it[0] = 'X'.code.toByte() },
            "bad record version" to valid.copyOf().also { it[4] = 3 },
            "bad record type" to valid.copyOf().also { it[6] = 2 },
            "bad payload length" to valid.copyOf().also { storeBe32(it, 8, 5) },
            "bad constant byte" to valid.copyOf().also { it[12] = 3 },
            "bad reserved byte" to valid.copyOf().also { it[13] = 1 },
            "mode out of range" to valid.copyOf().also { it[14] = 4 },
            "bad trailing byte" to valid.copyOf().also { it[15] = 0xBA.toByte() },
        )
        for ((label, request) in malformed) {
            val engine = cVectorEngine()
            assertNull("$label: setup must be rejected", engine.setup(request))
            assertFalse("$label: engine must not be in setup state", engine.hasSetup)
        }
    }

    @Test
    fun `handshake rejects without setup and malformed handshake records`() {
        val modeVectors = FairPlayV2Vectors.MODES[2]
        val handshakeRequest = hex(modeVectors.handshakeRequest)

        // No setup yet.
        assertNull(cVectorEngine().handshake(handshakeRequest))

        val validSetup = hex(modeVectors.setupRequest)
        val mutations = linkedMapOf<String, ByteArray>(
            "wrong length" to handshakeRequest.copyOf(163),
            "bad magic" to handshakeRequest.copyOf().also { it[0] = 'X'.code.toByte() },
            "bad record type" to handshakeRequest.copyOf().also { it[6] = 2 },
            "bad payload length" to handshakeRequest.copyOf().also { storeBe32(it, 8, 151) },
            "wrong mode" to handshakeRequest.copyOf().also { it[12] = 1 },
            "bad magic payload" to handshakeRequest.copyOf().also { it[13] = 0 },
        )
        for ((label, request) in mutations) {
            val engine = cVectorEngine()
            assertNotNull(engine.setup(validSetup))
            assertNull("$label: handshake must be rejected", engine.handshake(request))
            assertFalse("$label: handshake state must stay clear", engine.hasHandshake)
        }
    }

    @Test
    fun `handshake rejects a tampered confirmation and clears the session`() {
        val modeVectors = FairPlayV2Vectors.MODES[2]
        val engine = cVectorEngine()
        assertNotNull(engine.setup(hex(modeVectors.setupRequest)))
        assertNull(engine.handshake(hex(FairPlayV2Vectors.TAMPERED_HANDSHAKE_REQUEST)))
        assertFalse(engine.hasHandshake)
        assertNull("decryptKey after a rejected handshake", engine.decryptKey(hex(FairPlayV2Vectors.ENCRYPTED_KEY)))
        // The context must still be usable: a fresh setup+handshake succeeds.
        assertNotNull(engine.setup(hex(modeVectors.setupRequest)))
        assertNotNull(engine.handshake(hex(modeVectors.handshakeRequest)))
        assertNotNull(engine.decryptKey(hex(FairPlayV2Vectors.ENCRYPTED_KEY)))
    }

    @Test
    fun `decryptKey rejects before handshake and malformed ekey blobs`() {
        assertNull(cVectorEngine().decryptKey(hex(FairPlayV2Vectors.ENCRYPTED_KEY)))

        val modeVectors = FairPlayV2Vectors.MODES[2]
        val validKey = hex(FairPlayV2Vectors.ENCRYPTED_KEY)
        val mutations = linkedMapOf<String, ByteArray>(
            "wrong length" to validKey.copyOf(71),
            "bad magic" to validKey.copyOf().also { it[0] = 'X'.code.toByte() },
            "bad payload length" to validKey.copyOf().also { storeBe32(it, 8, 61) },
            "bad reserved word" to validKey.copyOf().also { storeBe32(it, 12, 1) },
            "bad key length" to validKey.copyOf().also { storeBe32(it, 32, 15) },
            "tampered mac" to hex(FairPlayV2Vectors.TAMPERED_ENCRYPTED_KEY),
            "tampered wrapped block" to validKey.copyOf().also { it[71] = (it[71].toInt() xor 1).toByte() },
        )
        for ((label, encryptedKey) in mutations) {
            val engine = cVectorEngine()
            assertNotNull(engine.setup(hex(modeVectors.setupRequest)))
            assertNotNull(engine.handshake(hex(modeVectors.handshakeRequest)))
            assertNull("$label: decryptKey must be rejected", engine.decryptKey(encryptedKey))
            // C keeps has_handshake on a failed decryptKey, so a valid call still works.
            assertArrayEquals(
                "$label: handshake survives a failed decryptKey",
                hex(FairPlayV2Vectors.RAW_KEY),
                engine.decryptKey(validKey),
            )
        }
    }

    // ------------------------------------- independent (no C vectors) round-trip

    @Test
    fun `independent JCE reconstruction exercises encrypt decrypt and unwrap inverse`() {
        val receiverSap = randomSap()
        val engine = FairPlayV2.withReceiverSap(receiverSap)
        val setupResponse = engine.setup(buildSetupRequest(2))
        assertNotNull("setup with a random SAP", setupResponse)
        assertEquals(2, setupResponse!![13].toInt())

        // The setup response carries encrypt_sap(receiver_sap); feeding it back as the
        // handshake's "sender SAP" makes the C-side decrypted sender SAP == receiverSap,
        // so the confirmation can be derived in the test with plain JCE.
        val senderSapCiphertext = setupResponse.copyOfRange(14, 14 + FairPlayV2.SAP_SIZE)
        val expectedConfirmation = confirmationFor(receiverSap, receiverSap)
        val handshakeRequest = ByteArray(FairPlayV2.HANDSHAKE_REQUEST_SIZE)
        recordHeader(handshakeRequest, 0, 3, 152)
        handshakeRequest[12] = 2
        handshakeRequest[13] = 0x8F.toByte()
        handshakeRequest[14] = 0x1A.toByte()
        handshakeRequest[15] = 0x9C.toByte()
        senderSapCiphertext.copyInto(handshakeRequest, 16)
        expectedConfirmation.copyInto(handshakeRequest, 144)

        val handshakeResponse = engine.handshake(handshakeRequest)
        assertNotNull("handshake with reconstructed confirmation", handshakeResponse)
        assertArrayEquals(
            "handshake echoes the confirmation",
            expectedConfirmation,
            handshakeResponse!!.copyOfRange(12, 32),
        )

        val rawKey = ByteArray(16) { i -> (i * 0x11 + 0x7F).toByte() }
        val xorPad = ByteArray(16) { i -> (0xA0 + i).toByte() }
        val ekey = buildEncryptedKeyJce(receiverSap, receiverSap, rawKey, xorPad)
        assertArrayEquals("decryptKey inverse", rawKey, engine.decryptKey(ekey))

        val tampered = ekey.copyOf()
        tampered[36] = (tampered[36].toInt() xor 1).toByte()
        assertNull("tampered HMAC", engine.decryptKey(tampered))
    }

    @Test
    fun `C vector sizes are the documented protocol sizes`() {
        for (modeVectors in FairPlayV2Vectors.MODES) {
            assertEquals(16, hex(modeVectors.setupRequest).size)
            assertEquals(142, hex(modeVectors.setupResponse).size)
            assertEquals(164, hex(modeVectors.handshakeRequest).size)
            assertEquals(32, hex(modeVectors.handshakeResponse).size)
        }
        assertEquals(72, hex(FairPlayV2Vectors.ENCRYPTED_KEY).size)
        assertEquals(16, hex(FairPlayV2Vectors.RAW_KEY).size)
        // Sanity: the C vectors actually differ between modes.
        val setupResponses = FairPlayV2Vectors.MODES.map { it.setupResponse }.toSet()
        assertEquals(4, setupResponses.size)
        assertEquals(4, FairPlayV2Vectors.SAP_CIPHERTEXT.toSet().size)
        // Derived-key fixtures use the sizes from C lines 397-430.
        assertEquals(20, hex(FairPlayV2Vectors.MAC_KEY).size)
        assertEquals(16, hex(FairPlayV2Vectors.WRAPPING_KEY).size)
    }
}
