package com.airplay.tv.core

import java.security.MessageDigest

/**
 * Helpers for cryptographic material (session AES keys, FairPlay media keys, ECDH secrets).
 *
 * Session keys must never reach logcat nor the in-memory diagnostics ring: both are readable
 * over ADB and `DiagnosticsSection` can copy the ring to the clipboard. Instead of the raw
 * bytes, use [describe] which returns the length plus a short SHA-256 fingerprint (useful to
 * correlate the receiver key with the sender's in a test without disclosing the key itself).
 *
 * [wipe] zeroes key buffers when a session ends so the material does not linger in the heap.
 */
object Secrets {

    /** Short, non-reversible description of a secret buffer: `len=16 sha256=1a2b3c4d`. */
    fun describe(bytes: ByteArray?): String {
        if (bytes == null) return "null"
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(28)
        sb.append("len=").append(bytes.size).append(" sha256=")
        for (i in 0 until 4) {
            val v = digest[i].toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    /** Convenience for logs that must never include the raw secret. */
    fun describeShort(bytes: ByteArray?): String = describe(bytes)

    /** Zeroes the given key buffers (null-safe). Once wiped, the array can no longer be used. */
    fun wipe(vararg buffers: ByteArray?) {
        for (buffer in buffers) {
            buffer?.fill(0)
        }
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
