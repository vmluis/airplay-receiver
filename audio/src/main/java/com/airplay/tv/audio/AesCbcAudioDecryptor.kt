package com.airplay.tv.audio

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Per-packet AES-128-CBC decryption of the AirPlay mirroring audio payload.
 *
 * UxPlay (`lib/raop_buffer.c:117-164`) decrypts only the complete 16 byte blocks of every
 * datagram and resets the CBC IV before each packet, i.e. each packet is decrypted
 * independently with the same IV: the 16 byte `eiv` announced in the SETUP request. Any
 * trailing bytes that do not fill a block are *not* encrypted and are copied as they are.
 *
 * The Cipher instance is reused: per `javax.crypto.Cipher` contract, `doFinal()` resets the
 * cipher to the state it had right after `init()`, which restores the CBC IV for the next
 * packet.
 */
class AesCbcAudioDecryptor(key: ByteArray, iv: ByteArray) {

    private val cipher: Cipher = Cipher.getInstance("AES/CBC/NoPadding").apply {
        val secret = key.copyOf(16).also { require(key.size >= 16) { "AES-128 key must be 16 bytes" } }
        val ivBytes = iv.copyOf(16).also { require(iv.size >= 16) { "AES-CBC IV must be 16 bytes" } }
        init(Cipher.DECRYPT_MODE, SecretKeySpec(secret, "AES"), IvParameterSpec(ivBytes))
    }

    /** Number of leading bytes of a [length] byte payload that are AES encrypted. */
    fun encryptedLength(length: Int): Int = length / 16 * 16

    /**
     * Decrypts [length] bytes of [input] starting at [offset] and returns them in a new array.
     * The same number of bytes is returned: complete blocks are decrypted, the trailing
     * partial block is copied verbatim (it is transmitted in clear).
     */
    fun decrypt(input: ByteArray, offset: Int, length: Int): ByteArray {
        val output = ByteArray(length)
        decryptInto(input, offset, length, output, 0)
        return output
    }

    /**
     * Decrypts [length] bytes of [input] at [offset] into [output] at [outputOffset].
     * [output] must have room for [length] bytes; the trailing clear bytes are copied.
     */
    fun decryptInto(input: ByteArray, offset: Int, length: Int, output: ByteArray, outputOffset: Int) {
        require(length >= 0) { "length must not be negative" }
        val encrypted = encryptedLength(length)
        if (encrypted > 0) {
            cipher.doFinal(input, offset, encrypted, output, outputOffset)
        }
        if (encrypted < length) {
            System.arraycopy(input, offset + encrypted, output, outputOffset + encrypted, length - encrypted)
        }
    }
}
