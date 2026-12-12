package com.airplay.tv.protocol.handlers

import com.airplay.tv.core.ReceiverIdentity
import com.airplay.tv.network.http.HttpRequest
import com.airplay.tv.protocol.AirPlayServer
import com.airplay.tv.protocol.Plists
import com.airplay.tv.protocol.ReceiverInfo
import com.dd.plist.NSDictionary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the session-ownership bugs:
 *  - V-06: pairing/FairPlay state is per control connection (two handshakes do not reset each
 *    other).
 *  - V-07: session commands from a foreign connection are rejected.
 *  - V-08: an invalid SETUP is rejected *before* starting NTP/audio/video.
 */
class ControlHandlersTest {

    private fun identity(): ReceiverIdentity = ReceiverIdentity(
        deviceId = "AA:BB:CC:DD:EE:FF",
        name = "Test Receiver",
        pkHex = "11".repeat(32),
        ed25519SeedHex = "22".repeat(32),
    )

    private fun receiverInfo(): ReceiverInfo = ReceiverInfo(
        identity = identity(),
        displayWidth = 1920,
        displayHeight = 1080,
        refreshRateHz = 60.0,
        maxFps = 60,
        airplayTxtRecord = ByteArray(0),
        raopTxtRecord = ByteArray(0),
        audioEnabled = true,
    )

    private fun request(
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        ip: String,
        port: Int,
        protocol: String = "HTTP/1.1",
    ): HttpRequest = HttpRequest(
        method = method,
        target = path,
        protocol = protocol,
        headerMap = emptyMap(),
        body = body,
        remoteIp = ip,
        remotePort = port,
    )

    private class Fixture {
        val info = ReceiverInfo(
            identity = ReceiverIdentity(
                deviceId = "AA:BB:CC:DD:EE:FF",
                name = "Test Receiver",
                pkHex = "11".repeat(32),
                ed25519SeedHex = "22".repeat(32),
            ),
            displayWidth = 1920,
            displayHeight = 1080,
            refreshRateHz = 60.0,
            maxFps = 60,
            airplayTxtRecord = ByteArray(0),
            raopTxtRecord = ByteArray(0),
            audioEnabled = true,
        )
        val server = AirPlayServer(info)
        val handlers = ControlHandlers(info, server, null)
    }

    private fun pairVerifyStepOne(): ByteArray {
        val body = ByteArray(4 + 32 + 32)
        body[0] = 1
        for (i in 4 until body.size) body[i] = (i * 7 + 1).toByte()
        return body
    }

    @Test
    fun twoConcurrentHandshakesKeepTheirOwnPairingState() {
        val fixture = Fixture()
        val peerA = Pair("192.168.1.10", 50001)
        val peerB = Pair("192.168.1.11", 50002)

        // Both senders start pairing at the same time (pair-setup + pair-verify step 1).
        fixture.handlers.handlePairSetup(request("POST", "/pair-setup", ByteArray(32), peerA.first, peerA.second))
        fixture.handlers.handlePairVerify(
            request("POST", "/pair-verify", pairVerifyStepOne(), peerA.first, peerA.second),
        )
        fixture.handlers.handlePairSetup(request("POST", "/pair-setup", ByteArray(32), peerB.first, peerB.second))
        fixture.handlers.handlePairVerify(
            request("POST", "/pair-verify", pairVerifyStepOne(), peerB.first, peerB.second),
        )

        // The second handshake must not reset the ECDH session of the first one.
        assertTrue(
            "peer A lost its pairing session after peer B handshaked",
            fixture.handlers.peerHasVerifiedPeerForTest(peerA.first, peerA.second),
        )
        assertTrue(
            "peer B did not complete its own handshake",
            fixture.handlers.peerHasVerifiedPeerForTest(peerB.first, peerB.second),
        )
        val secretA = fixture.handlers.peerEcdhSecretForTest(peerA.first, peerA.second)
        val secretB = fixture.handlers.peerEcdhSecretForTest(peerB.first, peerB.second)
        assertNotNull(secretA)
        assertNotNull(secretB)
        assertNotEquals(secretA!!.toList(), secretB!!.toList())
    }

    @Test
    fun setupWithoutSessionKeyIsRejectedBeforeStartingResources() {
        val fixture = Fixture()
        val plist = NSDictionary()
        val videoStream = NSDictionary()
        videoStream.put("type", com.dd.plist.NSNumber(110))
        videoStream.put("streamConnectionID", com.dd.plist.NSNumber(999L))
        plist.put("streams", com.dd.plist.NSArray(videoStream))
        val body = Plists.writeBinary(plist)

        val response = fixture.handlers.handleSetup(
            request("SETUP", "rtsp://192.168.1.10/1", body, "192.168.1.10", 50001, "RTSP/1.0"),
        )

        assertEquals(403, response.status)
        assertFalse(fixture.server.currentSession.connected)
        assertFalse(fixture.server.isSessionActive)
        assertFalse("SETUP must not leak a video receiver", fixture.handlers.hasVideoReceiverForTest())
        assertFalse("SETUP must not leak an audio receiver", fixture.handlers.hasAudioReceiverForTest())
        assertEquals("SETUP must not start NTP", 0, fixture.handlers.ntpPortForTest())
    }

    @Test
    fun foreignConnectionCannotStopTheSession() {
        val fixture = Fixture()
        fixture.handlers.markSessionActiveForTest("192.168.1.10", 50001)

        val foreignStop = fixture.handlers.handleStop(
            request("POST", "/stop", ByteArray(0), "192.168.1.10", 55555),
        )
        assertEquals("foreign /stop must be rejected", 403, foreignStop.status)
        assertTrue("session must survive a foreign /stop", fixture.handlers.isSessionActive)

        val foreignTeardown = fixture.handlers.handleTeardown(
            request("TEARDOWN", "rtsp://192.168.1.10/1", ByteArray(0), "192.168.1.10", 55555, "RTSP/1.0"),
        )
        assertEquals("foreign TEARDOWN must be rejected", 403, foreignTeardown.status)
        assertTrue(fixture.handlers.isSessionActive)

        val ownerStop = fixture.handlers.handleStop(
            request("POST", "/stop", ByteArray(0), "192.168.1.10", 50001),
        )
        assertEquals(200, ownerStop.status)
        assertFalse("the owner must be able to stop the session", fixture.handlers.isSessionActive)
    }

    @Test
    fun foreignConnectionCannotChangeTheVolume() {
        val fixture = Fixture()
        fixture.handlers.markSessionActiveForTest("192.168.1.10", 50001)
        val foreignVolume = fixture.handlers.handleVolume(
            request("POST", "/volume", "volume: -144.0\r\n".toByteArray(), "192.168.1.10", 55555),
        )
        assertEquals(403, foreignVolume.status)
    }

    @Test
    fun teardownWipesSessionState() {
        val fixture = Fixture()
        fixture.handlers.markSessionActiveForTest("192.168.1.10", 50001)
        fixture.handlers.teardownSession()
        assertFalse(fixture.handlers.isSessionActive)
        assertNull(fixture.server.currentSession.ownerConnection)
        assertFalse(fixture.server.currentSession.connected)
        assertEquals("idle", fixture.server.currentSession.setupPhase)
    }
}
