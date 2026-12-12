package com.airplay.tv.protocol.fairplay

import com.airplay.tv.protocol.fairplay.v2.FairPlayV2
import com.airplay.tv.protocol.fairplay.v2.FairPlayV2SapCipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Integration of [FairPlayV2] into [FairPlayEngine] (selector dispatch), plus
 * regression coverage for the untouched v3 path.
 *
 * `testOptions.unitTests.isReturnDefaultValues = true` (protocol/build.gradle.kts)
 * lets the real engine run off-device even though `Logs` touches android.util.Log.
 */
class FairPlayEngineV2IntegrationTest {

    private fun storeBe32(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value ushr 24).toByte()
        data[offset + 1] = (value ushr 16).toByte()
        data[offset + 2] = (value ushr 8).toByte()
        data[offset + 3] = value.toByte()
    }

    private fun recordHeader(destination: ByteArray, type: Int, payloadLength: Int) {
        destination[0] = 'F'.code.toByte()
        destination[1] = 'P'.code.toByte()
        destination[2] = 'L'.code.toByte()
        destination[3] = 'Y'.code.toByte()
        destination[4] = 2
        destination[5] = 1
        destination[6] = type.toByte()
        destination[7] = 0
        storeBe32(destination, 8, payloadLength)
    }

    private fun selector2SetupRequest(mode: Int = 2): ByteArray {
        val request = ByteArray(16)
        recordHeader(request, 1, 4)
        request[12] = 2
        request[14] = mode.toByte()
        request[15] = 0xBB.toByte()
        return request
    }

    private fun selector3SetupRequest(mode: Int): ByteArray {
        val request = ByteArray(16)
        recordHeader(request, 1, 4)
        request[4] = 3
        request[12] = 2
        request[14] = mode.toByte()
        request[15] = 0xBB.toByte()
        return request
    }

    /** Reads the private [FairPlayEngine.v2] field; used only to drive a full session. */
    private fun engineV2(engine: FairPlayEngine): FairPlayV2 {
        val field = FairPlayEngine::class.java.getDeclaredField("v2")
        field.isAccessible = true
        return field.get(engine) as FairPlayV2
    }

    // -- sender-side crypto helpers (duplicated on purpose, see FairPlayV2Test) --

    private val macPrefix = "asdiuAD8AKA9a>/?".encodeToByteArray()
    private val macSuffix = "!D4H&2*203kjgha9".encodeToByteArray()
    private val wrappingPrefix = "#l*GY&cqnwo*&5sd".encodeToByteArray()
    private val wrappingSuffix = "57bv&%niulqpdg3z".encodeToByteArray()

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

    private fun encryptionConfirmation(senderSap: ByteArray, receiverSap: ByteArray): ByteArray {
        val key = digest("SHA-1", macPrefix, senderSap, receiverSap, macSuffix)
        return hmacSha1(key, byteArrayOf(2, 2))
    }

    private fun buildEncryptedKey(
        senderSap: ByteArray,
        receiverSap: ByteArray,
        rawKey: ByteArray,
        xorPad: ByteArray,
    ): ByteArray {
        val wrappingKey = digest("MD5", wrappingPrefix, senderSap, receiverSap, wrappingSuffix)
        val macKey = digest("SHA-1", macPrefix, senderSap, receiverSap, macSuffix)
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(wrappingKey, "AES"))
        val wrapped = cipher.doFinal(ByteArray(16) { i -> (rawKey[i].toInt() xor xorPad[i].toInt()).toByte() })

        val ekey = ByteArray(72)
        recordHeader(ekey, 1, 60)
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

    // ------------------------------------------------------------------ tests

    @Test
    fun `selector 2 setup is served by FairPlayV2`() {
        val engine = FairPlayEngine()
        val response = engine.setup(selector2SetupRequest(mode = 2))
        assertNotNull("selector-2 setup response", response)
        assertEquals(FairPlayV2.SETUP_RESPONSE_SIZE, response!!.size)
        assertEquals(FairPlayEngine.Version.V2, engine.currentVersion)
        assertFalse(engine.hasCompletedHandshake())

        // FPLY 02 01 02 00 len=130, constant 2, mode, then the 128-byte encrypted SAP.
        assertArrayEquals("FPLY".encodeToByteArray(), response.copyOfRange(0, 4))
        assertEquals(2, response[4].toInt())
        assertEquals(1, response[5].toInt())
        assertEquals(2, response[6].toInt()) // record type SETUP_RESPONSE
        assertEquals(0, response[7].toInt())
        val payloadLength = ((response[8].toInt() and 0xFF) shl 24) or
            ((response[9].toInt() and 0xFF) shl 16) or
            ((response[10].toInt() and 0xFF) shl 8) or
            (response[11].toInt() and 0xFF)
        assertEquals(130, payloadLength)
        assertEquals(2, response[12].toInt())
        assertEquals(2, response[13].toInt()) // mode echoed
    }

    @Test
    fun `selector 2 setup rejects malformed request and leaves engine idle`() {
        val engine = FairPlayEngine()
        val badMode = selector2SetupRequest(mode = 2).also { it[14] = 4 }
        assertNull(engine.setup(badMode))
        assertEquals(FairPlayEngine.Version.NONE, engine.currentVersion)

        assertNull(engine.setup(selector2SetupRequest(mode = 2).copyOf(15)))
        assertEquals(FairPlayEngine.Version.NONE, engine.currentVersion)
    }

    @Test
    fun `selector 2 handshake is rejected before a setup`() {
        val engine = FairPlayEngine()
        assertNull(engine.handshake(ByteArray(164)))
        assertFalse(engine.hasCompletedHandshake())
        assertNull(engine.decryptKey(ByteArray(72)))
    }

    @Test
    fun `selector 2 full session through FairPlayEngine`() {
        val engine = FairPlayEngine()
        assertNotNull(engine.setup(selector2SetupRequest(mode = 2)))
        assertEquals(FairPlayEngine.Version.V2, engine.currentVersion)

        val v2 = engineV2(engine)
        val receiverSap = v2.receiverSapSnapshot()
        val senderSap = ByteArray(FairPlayV2.SAP_SIZE) { i -> (0xC3 xor i).toByte() }

        val encryptedSenderSap = FairPlayV2SapCipher.encryptSap(v2.mode, senderSap)
        assertNotNull(encryptedSenderSap)
        val confirmation = encryptionConfirmation(senderSap, receiverSap)

        val handshakeRequest = ByteArray(164)
        recordHeader(handshakeRequest, 3, 152)
        handshakeRequest[12] = 2
        handshakeRequest[13] = 0x8F.toByte()
        handshakeRequest[14] = 0x1A.toByte()
        handshakeRequest[15] = 0x9C.toByte()
        encryptedSenderSap!!.copyInto(handshakeRequest, 16)
        confirmation.copyInto(handshakeRequest, 144)

        val handshakeResponse = engine.handshake(handshakeRequest)
        assertNotNull("selector-2 handshake response", handshakeResponse)
        assertEquals(32, handshakeResponse!!.size)
        assertEquals(4, handshakeResponse[6].toInt()) // record type HANDSHAKE_RESPONSE
        assertArrayEquals(confirmation, handshakeResponse.copyOfRange(12, 32))
        assertTrue(engine.hasCompletedHandshake())

        val rawKey = ByteArray(16) { i -> (0x40 + i).toByte() }
        val xorPad = ByteArray(16) { i -> (0x70 + i).toByte() }
        val ekey = buildEncryptedKey(senderSap, receiverSap, rawKey, xorPad)
        assertArrayEquals(rawKey, engine.decryptKey(ekey))

        val tampered = ekey.copyOf().also { it[36] = (it[36].toInt() xor 1).toByte() }
        assertNull("engine must reject a tampered ekey", engine.decryptKey(tampered))
        assertArrayEquals("handshake survives a rejected ekey", rawKey, engine.decryptKey(ekey))
    }

    @Test
    fun `selector 2 handshake failure resets the engine`() {
        val engine = FairPlayEngine()
        assertNotNull(engine.setup(selector2SetupRequest(mode = 2)))
        assertNull(engine.handshake(ByteArray(164).also { it[4] = 2 }))
        assertEquals(FairPlayEngine.Version.NONE, engine.currentVersion)
        assertFalse(engine.hasCompletedHandshake())
    }

    @Test
    fun `selector 3 path is unchanged`() {
        val engine = FairPlayEngine()
        for (mode in FairPlayTables.SETUP_REPLIES.indices) {
            val response = engine.setup(selector3SetupRequest(mode))
            assertArrayEquals(
                "v3 setup mode $mode",
                FairPlayTables.SETUP_REPLIES[mode],
                response,
            )
            assertEquals(FairPlayEngine.Version.V3, engine.currentVersion)
        }

        assertNotNull(engine.setup(selector3SetupRequest(0)))
        val v3Request = ByteArray(164)
        recordHeader(v3Request, 3, 152)
        v3Request[4] = 3
        v3Request[12] = 0
        for (i in 144 until 164) v3Request[i] = (i - 144).toByte()
        val reply = engine.handshake(v3Request)
        assertNotNull("v3 handshake reply", reply)
        assertEquals(32, reply!!.size)
        assertArrayEquals(FairPlayTables.HANDSHAKE_HEADER, reply.copyOfRange(0, 12))
        assertArrayEquals(v3Request.copyOfRange(144, 164), reply.copyOfRange(12, 32))
        assertTrue(engine.hasCompletedHandshake())
    }

    @Test
    fun `switching selectors resets the previous FairPlay version`() {
        val engine = FairPlayEngine()
        assertNotNull(engine.setup(selector2SetupRequest(mode = 0)))
        assertEquals(FairPlayEngine.Version.V2, engine.currentVersion)
        assertNotNull(engine.setup(selector3SetupRequest(1)))
        assertEquals(FairPlayEngine.Version.V3, engine.currentVersion)
        assertNotNull(engine.setup(selector2SetupRequest(mode = 3)))
        assertEquals(FairPlayEngine.Version.V2, engine.currentVersion)
    }

    @Test
    fun `unknown selectors are still rejected`() {
        val engine = FairPlayEngine()
        val request = selector2SetupRequest(mode = 2).also { it[4] = 7 }
        assertNull(engine.setup(request))
        assertEquals(FairPlayEngine.Version.NONE, engine.currentVersion)
    }
}
