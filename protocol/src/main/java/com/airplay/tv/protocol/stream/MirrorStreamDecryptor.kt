package com.airplay.tv.protocol.stream

import java.math.BigInteger
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Continuous AES-128-CTR keystream used by the AirPlay mirroring video channel.
 *
 * Each 128 byte packet header is followed by a payload; payload bytes are encrypted as one
 * continuous byte stream (the AES-CTR counter does not reset between packets, partial blocks
 * simply continue in the next packet). OpenSSL's EVP AES-CTR increments the full 128 bit
 * counter big-endian, which is what this implementation reproduces.
 */
class MirrorStreamDecryptor(key: ByteArray, iv: ByteArray) {

    private val cipher = Cipher.getInstance("AES/ECB/NoPadding")
    private val aesKey = SecretKeySpec(key.copyOf(16).let { if (it.size < 16) it.copyOf(16) else it }, "AES")
    private val ivBytes = iv.copyOf(16)

    private var totalBytes: Long = 0
    private var counters = ByteArray(0)
    private var keystream = ByteArray(0)

    init {
        cipher.init(Cipher.ENCRYPT_MODE, aesKey)
    }

    fun reset() {
        totalBytes = 0
    }

    fun decrypt(payload: ByteArray): ByteArray {
        val out = ByteArray(payload.size)
        decryptInto(payload, 0, payload.size, out)
        return out
    }

    /** Decrypts [length] bytes of [buffer] in place. */
    fun decryptInPlace(buffer: ByteArray, length: Int) {
        decryptInto(buffer, 0, length, buffer)
    }

    fun decryptInto(input: ByteArray, inputOffset: Int, length: Int, output: ByteArray) {
        if (length <= 0) return
        val startBlock = totalBytes / 16
        val skip = (totalBytes % 16).toInt()
        val blocksNeeded = (skip + length + 15) / 16
        ensureCapacity(blocksNeeded * 16)

        // First counter block = IV + startBlock (mod 2^128), big-endian.
        val base = BigInteger(1, ivBytes).add(BigInteger.valueOf(startBlock)).mod(TWO_POW_128)
        val baseBytes = toFixedBigEndian(base, 16)
        System.arraycopy(baseBytes, 0, counters, 0, 16)
        for (i in 1 until blocksNeeded) {
            System.arraycopy(counters, (i - 1) * 16, counters, i * 16, 16)
            incrementCounter(counters, i * 16)
        }
        val ksLength = blocksNeeded * 16
        cipher.doFinal(counters, 0, ksLength, keystream, 0)
        for (i in 0 until length) {
            output[i] = (input[inputOffset + i].toInt() xor keystream[skip + i].toInt()).toByte()
        }
        totalBytes += length
    }

    private fun ensureCapacity(size: Int) {
        if (counters.size < size) {
            counters = ByteArray(size)
            keystream = ByteArray(size)
        }
    }

    companion object {
        val TWO_POW_128: BigInteger = BigInteger.ONE.shiftLeft(128)

        fun toFixedBigEndian(value: BigInteger, length: Int): ByteArray {
            val raw = value.toByteArray()
            val out = ByteArray(length)
            val copyLen = minOf(raw.size, length)
            // BigInteger.toByteArray() may include a leading sign byte
            val srcStart = raw.size - copyLen
            System.arraycopy(raw, srcStart, out, length - copyLen, copyLen)
            return out
        }

        private fun incrementCounter(buffer: ByteArray, offset: Int) {
            for (i in 15 downTo 0) {
                val index = offset + i
                val value = (buffer[index].toInt() and 0xFF) + 1
                buffer[index] = value.toByte()
                if (value <= 0xFF) return
            }
        }

        fun deriveVideoKeys(audioAesKey: ByteArray, streamConnectionId: Long): Pair<ByteArray, ByteArray> {
            val sha = MessageDigest.getInstance("SHA-512")
            val id = java.lang.Long.toUnsignedString(streamConnectionId)
            sha.update("AirPlayStreamKey$id".toByteArray(Charsets.US_ASCII))
            sha.update(audioAesKey)
            val key = sha.digest().copyOfRange(0, 16)
            sha.reset()
            sha.update("AirPlayStreamIV$id".toByteArray(Charsets.US_ASCII))
            sha.update(audioAesKey)
            val iv = sha.digest().copyOfRange(0, 16)
            return key to iv
        }

        fun mixFairPlayKeyWithPairingSecret(fairPlayKey: ByteArray, ecdhSecret: ByteArray): ByteArray {
            val sha = MessageDigest.getInstance("SHA-512")
            sha.update(fairPlayKey.copyOf(16))
            sha.update(ecdhSecret)
            return sha.digest().copyOfRange(0, 16)
        }

        fun combineAudioKey(fairPlayKey: ByteArray, ecdhSecret: ByteArray?): ByteArray =
            if (ecdhSecret != null) mixFairPlayKeyWithPairingSecret(fairPlayKey, ecdhSecret) else fairPlayKey.copyOf(16)
    }
}
