package com.airplay.tv.protocol.fairplay

import com.airplay.tv.core.Logs

/**
 * JNI bridge to the vendored playfair FairPlay v3 implementation. Unwraps the 16 byte
 * AES media key from the 72 byte encrypted key blob sent during SETUP.
 */
object PlayFair {

    @Volatile private var loaded = false
    @Volatile private var loadError: String? = null

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        synchronized(this) {
            if (loaded) return true
            return try {
                System.loadLibrary("airplayfair")
                loaded = true
                true
            } catch (t: Throwable) {
                loadError = t.message ?: t.javaClass.simpleName
                Logs.e("PlayFair", "Unable to load native library: $loadError")
                false
            }
        }
    }

    val isAvailable: Boolean get() = ensureLoaded()

    fun decryptKey(keyMessage: ByteArray, encryptedKey: ByteArray): ByteArray? {
        if (!ensureLoaded()) return null
        if (keyMessage.size < 164 || encryptedKey.size < 72) return null
        return runCatching { nativeDecrypt(keyMessage, encryptedKey) }
            .onFailure { Logs.e("PlayFair", "nativeDecrypt failed", it) }
            .getOrNull()
    }

    @JvmStatic
    private external fun nativeDecrypt(keyMessage: ByteArray, input: ByteArray): ByteArray
}
