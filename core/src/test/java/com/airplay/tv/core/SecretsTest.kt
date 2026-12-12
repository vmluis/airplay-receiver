package com.airplay.tv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** V-11: secrets must never be logged raw, only as a short fingerprint, and must be wipeable. */
class SecretsTest {

    @Test
    fun describeNeverContainsTheSecret() {
        val key = ByteArray(16) { (it + 1).toByte() }
        val description = Secrets.describe(key)

        assertTrue(description.startsWith("len=16 sha256="))
        // The full hex of the key must not be part of the description.
        assertFalse(description.contains(key.toHex()))
        // Fingerprint is deterministic and short (8 hex chars).
        assertEquals(description, Secrets.describe(key.copyOf()))
        assertEquals("len=16 sha256=".length + 8, description.length)
    }

    @Test
    fun describeIsNullSafe() {
        assertEquals("null", Secrets.describe(null))
    }

    @Test
    fun wipeZeroesEveryBuffer() {
        val key = ByteArray(16) { 0x5A }
        val iv = ByteArray(16) { 0x5A }
        Secrets.wipe(key, iv, null)
        assertTrue(key.all { it == 0.toByte() })
        assertTrue(iv.all { it == 0.toByte() })
    }

    @Test
    fun differentSecretsHaveDifferentFingerprints() {
        assertFalse(
            Secrets.describe(ByteArray(16) { 1 }) == Secrets.describe(ByteArray(16) { 2 }),
        )
    }
}
