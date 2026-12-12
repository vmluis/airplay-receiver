package com.airplay.tv.core.crypto

import com.airplay.tv.core.Logs
import java.security.KeyPairGenerator
import java.security.Signature
import javax.crypto.Cipher
import javax.crypto.KeyAgreement

/** Diagnostic helper: reports which crypto primitives the platform JCE actually provides. */
object CryptoProbe {

    data class Report(
        val ed25519KeyPair: Boolean,
        val ed25519Signature: Boolean,
        val x25519KeyPair: Boolean,
        val xdhKeyAgreement: Boolean,
        val aesCtr: Boolean,
        val detail: String,
    )

    @Volatile private var cached: Report? = null

    fun report(): Report {
        cached?.let { return it }
        val detail = StringBuilder()
        val edKpg = probe("Ed25519-KeyPair") {
            KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        }.also { detail.append("Ed25519 KPG=$it; ") }
        val edSig = probe("Ed25519-Sign") {
            val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            Signature.getInstance("Ed25519").run {
                initSign(kp.private)
                update(ByteArray(32))
                sign()
            }
        }.also { detail.append("Ed25519 Sig=$it; ") }
        val edSigRaw = probe("Ed25519-Sign-RawKeys") {
            // Try importing a raw seed as PKCS#8 / SPKI and signing (some providers expose
            // Signature/KeyFactory even when KeyPairGenerator is unavailable).
            val seed = ByteArray(32) { it.toByte() }
            val pkcs8 = byteArrayOf(0x30, 0x2E, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70,
                0x04, 0x22, 0x04, 0x20) + seed
            val priv = java.security.KeyFactory.getInstance("Ed25519")
                .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(pkcs8))
            Signature.getInstance("Ed25519").run {
                initSign(priv)
                update(ByteArray(32))
                sign()
            }
        }.also { detail.append("Ed25519 RawSign=$it; ") }
        val edVerifyRaw = probe("Ed25519-Verify-RawKeys") {
            val seed = ByteArray(32) { it.toByte() }
            val pkcs8 = byteArrayOf(0x30, 0x2E, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70,
                0x04, 0x22, 0x04, 0x20) + seed
            val priv = java.security.KeyFactory.getInstance("Ed25519")
                .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(pkcs8))
            val sig = Signature.getInstance("Ed25519").run {
                initSign(priv); update(ByteArray(16)); sign()
            }
            val pub = Signature.getInstance("Ed25519").let {
                // derive public key via provider not possible; just verify probe with empty key fails
                false
            }
            if (!pub) throw IllegalStateException("skip")
            Unit
        }.also { detail.append("Ed25519 RawVerify=$it; ") }
        val xdhNamed = probe("XDH-Named-X25519") {
            // NamedParameterSpec.X25519 is API 33; this is a best-effort diagnostic probe only.
            if (android.os.Build.VERSION.SDK_INT < 33) {
                throw UnsupportedOperationException("NamedParameterSpec requires API 33")
            }
            val kpg = KeyPairGenerator.getInstance("XDH")
            kpg.initialize(java.security.spec.NamedParameterSpec.X25519)
            val kp = kpg.generateKeyPair()
            KeyAgreement.getInstance("XDH").run {
                init(kp.private); doPhase(kp.public, true); generateSecret()
            }
        }.also { detail.append("XDH named=$it; ") }
        val xKpg = probe("X25519-KeyPair") {
            KeyPairGenerator.getInstance("X25519").generateKeyPair()
        }.also { detail.append("X25519 KPG=$it; ") }
        val xdh = probe("XDH-KeyAgree") {
            val kp = KeyPairGenerator.getInstance("XDH").generateKeyPair()
            KeyAgreement.getInstance("XDH").run {
                init(kp.private)
                doPhase(kp.public, true)
                generateSecret()
            }
        }.also { detail.append("XDH KA=$it; ") }
        val aesCtr = probe("AES-CTR") {
            Cipher.getInstance("AES/CTR/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(ByteArray(16), "AES"),
                    javax.crypto.spec.IvParameterSpec(ByteArray(16)))
                update(ByteArray(64))
            }
        }.also { detail.append("AES-CTR=$it; ") }
        val report = Report(edKpg, edSig, xKpg, xdh, aesCtr, detail.toString())
        cached = report
        Logs.i("CryptoProbe", "Platform crypto: $detail")
        return report
    }

    private fun probe(name: String, block: () -> Unit): Boolean = try {
        block()
        true
    } catch (t: Throwable) {
        Logs.w("CryptoProbe", "$name unavailable: ${t.javaClass.simpleName}: ${t.message}")
        false
    }
}
