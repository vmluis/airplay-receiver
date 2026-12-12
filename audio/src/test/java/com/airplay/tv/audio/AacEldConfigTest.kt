package com.airplay.tv.audio

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM tests for the AAC/RTP helpers of the AirPlay mirroring audio stream. */
class AacEldConfigTest {

    // ------------------------------------------------------------ AudioSpecificConfig

    @Test
    fun `AAC-ELD 44100 Hz stereo ASC matches the known AirPlay vector`() {
        val asc = AacEldConfig.buildAudioSpecificConfig(ct = AacEldConfig.CT_AAC_ELD)
        // UxPlay renderers/audio_renderer.c:68-69 ("f8e85000").
        assertArrayEquals(byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x50, 0x00), asc)
        assertArrayEquals(AacEldConfig.ASC_AAC_ELD_44100_STEREO, asc)
    }

    @Test
    fun `AAC-LC 44100 Hz stereo ASC matches the known AirPlay vector`() {
        val asc = AacEldConfig.buildAudioSpecificConfig(ct = AacEldConfig.CT_AAC_LC)
        // UxPlay renderers/audio_renderer.c:65-66 ("1210").
        assertArrayEquals(byteArrayOf(0x12, 0x10), asc)
        assertArrayEquals(AacEldConfig.ASC_AAC_LC_44100_STEREO, asc)
    }

    @Test
    fun `AAC-ELD 512 sample frames encode frameLengthFlag 0`() {
        val asc = AacEldConfig.buildAudioSpecificConfig(
            ct = AacEldConfig.CT_AAC_ELD,
            eldFrameLength480 = false,
        )
        // Only bit 19 (GASpecificConfig frameLengthFlag) differs from f8e85000.
        assertArrayEquals(byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x40, 0x00), asc)
    }

    @Test
    fun `sampling frequency index is 4 for 44100 Hz`() {
        assertEquals(4, AacEldConfig.samplingFrequencyIndex(44100))
        assertEquals(3, AacEldConfig.samplingFrequencyIndex(48000))
        assertEquals(4, AacEldConfig.samplingFrequencyIndex(12345)) // sane default for this stream
    }

    @Test
    fun `audio object types follow the SETUP compression type`() {
        assertEquals(39, AacEldConfig.audioObjectType(AacEldConfig.CT_AAC_ELD))
        assertEquals(2, AacEldConfig.audioObjectType(AacEldConfig.CT_AAC_LC))
        assertEquals(480, AacEldConfig.defaultSamplesPerFrame(AacEldConfig.CT_AAC_ELD))
        assertTrue(AacEldConfig.isKnownCodec(8))
        assertTrue(AacEldConfig.isKnownCodec(2))
        assertFalse(AacEldConfig.isKnownCodec(0))
        assertFalse(AacEldConfig.isKnownCodec(16))
    }

    // ------------------------------------------------------------------ RTP parsing

    @Test
    fun `RTP header of an AAC-ELD audio packet is parsed`() {
        val payload = ByteArray(64) { (it + 1).toByte() }
        val packet = rtpPacket(
            sequenceNumber = 0x1234,
            rtpTimestamp = 0x01020304,
            payloadType = 96,
            payload = payload,
        )
        val rtp = AacEldConfig.parseRtp(packet, packet.size)
        assertNotNull(rtp)
        rtp!!
        assertEquals(2, rtp.version)
        assertEquals(96, rtp.payloadType)
        assertEquals(0x1234, rtp.sequenceNumber)
        assertEquals(0x01020304L, rtp.rtpTimestamp)
        assertEquals(0L, rtp.ssrc)
        assertEquals(12, rtp.payloadOffset)
        assertEquals(payload.size, rtp.payloadLength)
        assertArrayEquals(payload, packet.copyOfRange(rtp.payloadOffset, rtp.payloadOffset + rtp.payloadLength))
    }

    @Test
    fun `non RTP and too short packets are rejected`() {
        assertNull(AacEldConfig.parseRtp(ByteArray(11), 11))
        assertNull(AacEldConfig.parseRtp(byteArrayOf(0x00, 0x00, 0x00, 0x00), 4))
        // version 1
        assertNull(AacEldConfig.parseRtp(rtpPacket(1, 0, 96, ByteArray(4), version = 1), 16))
    }

    @Test
    fun `audio packet detection filters control and empty packets`() {
        val audio = rtpPacket(10, 480, 96, ByteArray(100))
        assertTrue(AacEldConfig.isAudioPacket(audio, audio.size))
        assertFalse(AacEldConfig.isControlPacket(audio, audio.size))

        val sync = byteArrayOf(0x90.toByte(), 0xD4.toByte(), 0x00, 0x04, 0, 0, 0, 0)
        assertTrue(AacEldConfig.isControlPacket(sync, sync.size))
        assertFalse(AacEldConfig.isAudioPacket(sync, sync.size))

        val resend = byteArrayOf(0x80.toByte(), 0xD6.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0)
        assertTrue(AacEldConfig.isControlPacket(resend, resend.size))

        // 12 byte empty RTP packet: valid RTP but no audio payload.
        val empty = rtpPacket(1, 0, 96, ByteArray(0))
        assertFalse(AacEldConfig.isAudioPacket(empty, empty.size))
    }

    @Test
    fun `no-data marker is recognised`() {
        val packet = rtpPacket(1, 0, 96, AacEldConfig.NO_DATA_MARKER)
        val rtp = AacEldConfig.parseRtp(packet, packet.size)!!
        assertTrue(AacEldConfig.isNoDataMarker(packet, rtp.payloadOffset, rtp.payloadLength))
        assertFalse(AacEldConfig.isNoDataMarker(packet, rtp.payloadOffset, 3))
        assertFalse(AacEldConfig.isNoDataMarker(byteArrayOf(1, 0x68, 0x34, 0x00), 0, 4))
    }

    @Test
    fun `codec payload signature detection`() {
        val frame = ByteArray(32).also { it[0] = 0x8C.toByte() }
        assertTrue(AacEldConfig.looksLikeCodecPayload(AacEldConfig.CT_AAC_ELD, frame, 0, frame.size))
        val garbage = ByteArray(32).also { it[0] = 0x42 }
        assertFalse(AacEldConfig.looksLikeCodecPayload(AacEldConfig.CT_AAC_ELD, garbage, 0, garbage.size))
    }

    @Test
    fun `RFC2198 redundancy headers yield the current AAC frame`() {
        val header0 = byteArrayOf(0xE0.toByte(), 0x05, 0x80.toByte(), 0x64) // F=1, PT=96, len=100
        val header1 = byteArrayOf(0x60) // F=0, PT=96 (last block header is one byte)
        val redundant = ByteArray(100) { 0x11 }
        val primary = ByteArray(95) { 0x22 }
        val payload = header0 + header1 + redundant + primary
        val result = AacEldConfig.extractPrimaryPayload(payload, 0, payload.size)
        assertNotNull(result)
        val (offset, length) = result!!
        assertEquals(5 + 100, offset)
        assertEquals(primary.size, length)
        assertArrayEquals(primary, payload.copyOfRange(offset, offset + length))
    }

    // ------------------------------------------------------------- CBC decryption

    @Test
    fun `AES-CBC decryption with the SETUP eiv recovers the AAC payload`() {
        val key = ByteArray(16) { (0x10 + it).toByte() }
        val eiv = ByteArray(16) { (0xA0 + it).toByte() }
        val plaintext = ByteArray(32) { (it * 3 + 1).toByte() }
        val ciphertext = encryptCbc(key, eiv, plaintext)

        val decryptor = AesCbcAudioDecryptor(key, eiv)
        assertArrayEquals(plaintext, decryptor.decrypt(ciphertext, 0, ciphertext.size))
    }

    @Test
    fun `CBC IV is reset for every packet`() {
        val key = ByteArray(16) { it.toByte() }
        val eiv = ByteArray(16) { (0x30 + it).toByte() }
        val first = ByteArray(16) { (it + 1).toByte() }
        val second = ByteArray(16) { (it + 101).toByte() }
        // Each packet is encrypted independently with the same IV (no CBC chaining across packets).
        val firstCipher = encryptCbc(key, eiv, first)
        val secondCipher = encryptCbc(key, eiv, second)

        val decryptor = AesCbcAudioDecryptor(key, eiv)
        assertArrayEquals(first, decryptor.decrypt(firstCipher, 0, firstCipher.size))
        assertArrayEquals(second, decryptor.decrypt(secondCipher, 0, secondCipher.size))
        // And again, in case the internal cipher state leaks between calls.
        assertArrayEquals(first, decryptor.decrypt(firstCipher, 0, firstCipher.size))
    }

    @Test
    fun `payload bytes below the last full block stay in clear`() {
        val key = ByteArray(16) { (0x7F - it).toByte() }
        val eiv = ByteArray(16) { (0x55).toByte() }
        val encryptedPart = ByteArray(16) { (it + 9).toByte() }
        val clearTail = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)
        val ciphertext = encryptCbc(key, eiv, encryptedPart) + clearTail

        val decryptor = AesCbcAudioDecryptor(key, eiv)
        assertEquals(16, decryptor.encryptedLength(ciphertext.size))
        assertArrayEquals(encryptedPart + clearTail, decryptor.decrypt(ciphertext, 0, ciphertext.size))
    }

    @Test
    fun `decrypting in place of a full datagram payload preserves the RTP header`() {
        val key = ByteArray(16) { (it + 3).toByte() }
        val eiv = ByteArray(16) { (it + 7).toByte() }
        val aacFrame = ByteArray(48) { (it * 5 + 1).toByte() }
        val encrypted = encryptCbc(key, eiv, aacFrame)
        val header = rtpPacket(7, 480, 96, encrypted).copyOfRange(0, 12)
        val datagram = header + encrypted

        val decryptor = AesCbcAudioDecryptor(key, eiv)
        val decrypted = decryptor.decrypt(datagram, 12, datagram.size - 12)
        assertArrayEquals(aacFrame, decrypted)
        val rtp = AacEldConfig.parseRtp(datagram, datagram.size)
        assertNotNull(rtp)
        assertEquals(7, rtp!!.sequenceNumber)
        // The caller decrypts into a separate buffer and forwards the decrypted payload.
        assertArrayEquals(encrypted, datagram.copyOfRange(rtp.payloadOffset, rtp.payloadOffset + rtp.payloadLength))
    }

    // ------------------------------------------------------------------- helpers

    private fun rtpPacket(
        sequenceNumber: Int,
        rtpTimestamp: Long,
        payloadType: Int,
        payload: ByteArray,
        version: Int = 2,
    ): ByteArray {
        val packet = ByteArray(12 + payload.size)
        packet[0] = (((version and 0x03) shl 6) or 0x00).toByte()
        packet[1] = (payloadType and 0x7F).toByte()
        packet[2] = (sequenceNumber ushr 8).toByte()
        packet[3] = sequenceNumber.toByte()
        packet[4] = (rtpTimestamp ushr 24).toByte()
        packet[5] = (rtpTimestamp ushr 16).toByte()
        packet[6] = (rtpTimestamp ushr 8).toByte()
        packet[7] = rtpTimestamp.toByte()
        System.arraycopy(payload, 0, packet, 12, payload.size)
        return packet
    }

    private fun encryptCbc(key: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray {
        require(plaintext.size % 16 == 0) { "CBC test helper expects block aligned plaintext" }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plaintext)
    }
}
