package com.airplay.tv.protocol.fairplay

import com.airplay.tv.core.Logs
import com.airplay.tv.core.Secrets
import com.airplay.tv.core.toHex
import com.airplay.tv.protocol.fairplay.v2.FairPlayV2

/**
 * State machine for the FairPlay handshake used by AirPlay senders before streaming.
 *
 * v3 (selector 3, legacy Apple TV 3 / AirPlay 1 style):
 *   POST /fp-setup 16 bytes  -> 142 byte fixed reply (mode = request[14])
 *   POST /fp-setup 164 bytes -> 32 byte reply (12 byte header + bytes 144..163 of request)
 *   ekey (72 bytes) in SETUP -> playfair_decrypt -> 16 byte AES key
 *
 * v2 (selector 2, newer senders, SAP based):
 *   POST /fp-setup 16 bytes  -> 142 byte reply (encrypted receiver SAP, mode = request[14])
 *   POST /fp-setup 164 bytes -> 32 byte reply (type-4 header + confirmation HMAC)
 *   ekey (72 bytes) in SETUP -> 16 byte AES key (AES-128-ECB unwrap + HMAC-SHA1 auth)
 *
 * The v2 primitives live in [FairPlayV2]; both paths are dispatched from the same
 * methods so callers (HTTP control handler) stay protocol-version agnostic.
 */
class FairPlayEngine {

    enum class Version { NONE, V2, V3 }

    private var version = Version.NONE
    private var keyMessage: ByteArray? = null
    private var v2: FairPlayV2? = null

    @Synchronized
    fun reset() {
        version = Version.NONE
        keyMessage?.let { Secrets.wipe(it) }
        keyMessage = null
        v2 = null
    }

    @Synchronized
    fun setup(request: ByteArray): ByteArray? {
        reset()
        if (request.size != 16) {
            Logs.w("FairPlay", "fp-setup with unexpected length ${request.size}")
            return null
        }
        val selector = request[4].toInt() and 0xFF
        return when (selector) {
            0x02 -> {
                val engine = FairPlayV2()
                val response = engine.setup(request)
                if (response == null) {
                    Logs.w("FairPlay", "FairPlay v2 setup rejected")
                    return null
                }
                v2 = engine
                version = Version.V2
                Logs.d("FairPlay", "FairPlay v2 setup mode=${engine.mode} (${request.size}B)")
                response
            }
            0x03 -> {
                val mode = request[14].toInt() and 0xFF
                if (mode >= FairPlayTables.SETUP_REPLIES.size) {
                    Logs.w("FairPlay", "FairPlay v3 unsupported mode $mode")
                    return null
                }
                version = Version.V3
                Logs.d("FairPlay", "FairPlay v3 setup mode=$mode (${request.size}B)")
                FairPlayTables.SETUP_REPLIES[mode]
            }
            else -> {
                Logs.w("FairPlay", "Unsupported fp-setup selector $selector")
                null
            }
        }
    }

    @Synchronized
    fun handshake(request: ByteArray): ByteArray? {
        if (request.size != 164) {
            Logs.w("FairPlay", "fp-setup handshake with unexpected length ${request.size}")
            return null
        }
        if (version == Version.V2) {
            val engine = v2
            if (engine == null) {
                Logs.w("FairPlay", "fp-setup handshake without an active v2 setup")
                return null
            }
            val response = engine.handshake(request)
            if (response == null) {
                Logs.w("FairPlay", "FairPlay v2 handshake rejected")
                reset()
                return null
            }
            Logs.i("FairPlay", "FairPlay v2 handshake OK")
            return response
        }
        if (version != Version.V3) {
            Logs.w("FairPlay", "fp-setup handshake in state $version")
            return null
        }
        val selector = request[4].toInt() and 0xFF
        val mode = request[12].toInt() and 0xFF
        if (selector != 0x03 || mode >= FairPlayTables.SETUP_REPLIES.size) {
            Logs.w("FairPlay", "Invalid handshake selector=$selector mode=$mode")
            reset()
            return null
        }
        keyMessage = request.copyOf()
        val reply = ByteArray(32)
        System.arraycopy(FairPlayTables.HANDSHAKE_HEADER, 0, reply, 0, 12)
        System.arraycopy(request, 144, reply, 12, 20)
        Logs.i("FairPlay", "FairPlay v3 handshake OK (key message stored)")
        return reply
    }

    @Synchronized
    fun decryptKey(encryptedKey: ByteArray): ByteArray? {
        if (version == Version.V2) {
            val engine = v2
            if (engine == null) {
                Logs.w("FairPlay", "decryptKey called without an active v2 setup")
                return null
            }
            if (encryptedKey.size != 72) {
                Logs.w("FairPlay", "decryptKey with unexpected key length ${encryptedKey.size}")
                return null
            }
            val key = engine.decryptKey(encryptedKey)
            if (key == null) {
                Logs.e("FairPlay", "FairPlay v2 key decryption failed")
            } else {
                Logs.i("FairPlay", "FairPlay v2 media key decrypted: ${Secrets.describe(key)}")
            }
            return key
        }
        val km = keyMessage
        if (version != Version.V3 || km == null) {
            Logs.w("FairPlay", "decryptKey called without completed v3 handshake (state=$version)")
            return null
        }
        if (encryptedKey.size != 72) {
            Logs.w("FairPlay", "decryptKey with unexpected key length ${encryptedKey.size}")
            return null
        }
        val key = PlayFair.decryptKey(km, encryptedKey)
        if (key == null) {
            Logs.e("FairPlay", "FairPlay key decryption failed (native library unavailable?)")
        } else {
            Logs.i("FairPlay", "FairPlay media key decrypted: ${Secrets.describe(key)}")
        }
        return key
    }

    val currentVersion: Version get() = version

    @Synchronized
    fun hasCompletedHandshake(): Boolean = when (version) {
        Version.V3 -> keyMessage != null
        Version.V2 -> v2?.hasHandshake == true
        Version.NONE -> false
    }
}
