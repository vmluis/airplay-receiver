package com.airplay.tv.protocol.pairing

import com.airplay.tv.core.Logs
import com.airplay.tv.core.crypto.AesCtr
import com.airplay.tv.core.crypto.Ed25519
import com.airplay.tv.core.crypto.X25519
import com.airplay.tv.core.Secrets
import com.airplay.tv.core.toHex
import java.security.MessageDigest

/**
 * Implements the legacy AirPlay 1 pairing handshake used by macOS/iOS senders before the
 * FairPlay key exchange:
 *
 *  POST /pair-setup  32 byte request  -> 32 byte receiver Ed25519 public key
 *  POST /pair-verify (type 1)         -> receiver X25519 public key + encrypted Ed25519 signature (96 bytes)
 *  POST /pair-verify (type 0)         -> empty 200 on successful signature verification
 *
 * The ECDH secret produced here is mixed into the FairPlay media key later (SHA-512), exactly
 * as Apple TV 3 firmware and the open source receivers do.
 */
class PairingManager(private val ed25519PrivateSeed: ByteArray) {

    companion object {
        private const val SALT_KEY = "Pair-Verify-AES-Key"
        private const val SALT_IV = "Pair-Verify-AES-IV"
        private const val X25519_KEY_SIZE = 32
        private const val ED25519_KEY_SIZE = 32
        private const val SIGNATURE_SIZE = 64
    }

    private data class VerifySession(
        val ourEcdhPrivate: ByteArray,
        val ourEcdhPublic: ByteArray,
        val peerEcdhPublic: ByteArray,
        val peerEd25519Public: ByteArray,
        val sharedSecret: ByteArray,
    )

    private var session: VerifySession? = null

    @Volatile var setupReceived = false
        private set

    val publicKey: ByteArray = Ed25519.keyPairFromSeed(normalizedSeed()).publicKey

    val ecdhSecret: ByteArray?
        get() = session?.sharedSecret

    val hasVerifiedPeer: Boolean
        get() = session != null

    private fun normalizedSeed(): ByteArray {
        require(ed25519PrivateSeed.size >= 32) { "Ed25519 seed must be 32 bytes" }
        return ed25519PrivateSeed.copyOfRange(0, 32)
    }

    @Synchronized
    fun reset() {
        session?.sharedSecret?.let { Secrets.wipe(it) }
        session = null
        setupReceived = false
    }

    /** Handles the 32 byte pair-setup request, returns our 32 byte Ed25519 public key. */
    @Synchronized
    fun handlePairSetup(request: ByteArray): ByteArray? {
        if (request.size != 32) {
            Logs.w("Pairing", "pair-setup with unexpected request length ${request.size}")
            return null
        }
        session = null
        setupReceived = true
        Logs.i("Pairing", "pair-setup received, sending Ed25519 public key ${Secrets.describe(publicKey)}")
        return publicKey.copyOf()
    }

    /** Handles both steps of pair-verify. Returns null when the request must be rejected. */
    @Synchronized
    fun handlePairVerify(request: ByteArray): ByteArray? {
        if (request.size < 4) {
            Logs.w("Pairing", "pair-verify too short (${request.size})")
            return null
        }
        return when (request[0].toInt() and 0xFF) {
            0x01 -> handleVerifyStepOne(request)
            0x00 -> handleVerifyStepTwo(request)
            else -> {
                Logs.w("Pairing", "pair-verify unknown step ${request[0]}")
                null
            }
        }
    }

    private fun handleVerifyStepOne(request: ByteArray): ByteArray? {
        if (request.size != 4 + X25519_KEY_SIZE + ED25519_KEY_SIZE) {
            Logs.w("Pairing", "pair-verify step 1 bad length ${request.size}")
            return null
        }
        val peerEcdh = request.copyOfRange(4, 4 + X25519_KEY_SIZE)
        val peerEd = request.copyOfRange(4 + X25519_KEY_SIZE, 4 + X25519_KEY_SIZE + ED25519_KEY_SIZE)
        val ourKeys = X25519.generateKeyPair()
        val shared = X25519.sharedSecret(ourKeys.privateKey, peerEcdh)
        val session = VerifySession(
            ourEcdhPrivate = ourKeys.privateKey,
            ourEcdhPublic = ourKeys.publicKey,
            peerEcdhPublic = peerEcdh,
            peerEd25519Public = peerEd,
            sharedSecret = shared,
        )
        this.session = session

        val signatureMessage = ourKeys.publicKey + peerEcdh
        val signature = Ed25519.sign(signatureMessage, normalizedSeed())
        val key = deriveKey(SALT_KEY, shared)
        val iv = deriveKey(SALT_IV, shared)
        val encryptedSignature = AesCtr.crypt(key, iv, signature)
        Logs.i(
            "Pairing",
            "pair-verify step 1 ok: ecdh secret=${Secrets.describe(shared)} " +
                "ourPub=${Secrets.describe(ourKeys.publicKey)}",
        )
        return ourKeys.publicKey + encryptedSignature
    }

    private fun handleVerifyStepTwo(request: ByteArray): ByteArray? {
        val session = session ?: run {
            Logs.w("Pairing", "pair-verify step 2 without session")
            return null
        }
        if (request.size != 4 + SIGNATURE_SIZE) {
            Logs.w("Pairing", "pair-verify step 2 bad length ${request.size}")
            return null
        }
        val key = deriveKey(SALT_KEY, session.sharedSecret)
        val iv = deriveKey(SALT_IV, session.sharedSecret)
        // The sender encrypts its signature continuing the AES-CTR keystream after the 64
        // bytes used in step one, so the receiver must skip one signature worth of keystream.
        val decrypted = AesCtr.crypt(key, iv, request.copyOfRange(4, 4 + SIGNATURE_SIZE), SIGNATURE_SIZE)
        val expectedMessage = session.peerEcdhPublic + session.ourEcdhPublic
        val valid = Ed25519.verify(decrypted, expectedMessage, session.peerEd25519Public)
        if (!valid) {
            Logs.e("Pairing", "pair-verify signature INVALID")
            return null
        }
        Logs.i("Pairing", "pair-verify signature verified: client paired")
        return ByteArray(0)
    }

    private fun deriveKey(salt: String, secret: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-512")
        digest.update(salt.toByteArray(Charsets.US_ASCII))
        digest.update(secret)
        return digest.digest().copyOfRange(0, 16)
    }
}
