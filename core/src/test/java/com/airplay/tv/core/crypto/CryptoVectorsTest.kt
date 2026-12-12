package com.airplay.tv.core.crypto

import com.airplay.tv.core.hexToBytes
import com.airplay.tv.core.toHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.SecureRandom

/**
 * Vectores oficiales y tests de ida y vuelta de la criptografía AirPlay.
 *
 * Referencias:
 *  - RFC 8032 §7.1: vectores Ed25519 (TEST 1, TEST 2, TEST 3, TEST 1024 y TEST SHA(abc)).
 *  - RFC 7748 §5.2: vectores de la función X25519; §6.1: vector completo de ECDH.
 *  - NIST SP 800-38A, Apéndice F.5.1: AES-128-CTR (bloques 1-4).
 *
 * Todos los vectores están copiados literalmente de los documentos oficiales; los tests
 * comparan tanto la firma calculada como la verificación de la firma del RFC.
 */
class CryptoVectorsTest {

    // =====================================================================================
    // Ed25519 — vectores oficiales RFC 8032 §7.1
    // =====================================================================================

    private fun assertEd25519RfcVector(
        name: String,
        secretKeyHex: String,
        publicKeyHex: String,
        messageHex: String,
        signatureHex: String,
    ) {
        val seed = secretKeyHex.hexToBytes()
        val expectedPublicKey = publicKeyHex.hexToBytes()
        val message = messageHex.hexToBytes()
        val expectedSignature = signatureHex.hexToBytes()

        assertEquals("$name: tamaño de la semilla", 32, seed.size)
        assertEquals("$name: tamaño de la clave pública", 32, expectedPublicKey.size)
        assertEquals("$name: tamaño de la firma", 64, expectedSignature.size)

        // Derivación de la clave pública desde la semilla.
        val keyPair = Ed25519.keyPairFromSeed(seed)
        assertEquals("$name: clave pública", publicKeyHex, keyPair.publicKey.toHex())
        assertEquals("$name: semilla preservada", secretKeyHex, keyPair.privateSeed.toHex())

        // Firma determinista.
        val signature = Ed25519.sign(message, seed)
        assertEquals("$name: firma generada", signatureHex, signature.toHex())

        // Verificación con la clave pública derivada y con la del RFC, y de la firma del RFC.
        assertTrue("$name: verify con clave derivada", Ed25519.verify(signature, message, keyPair.publicKey))
        assertTrue("$name: verify con clave del RFC", Ed25519.verify(signature, message, expectedPublicKey))
        assertTrue("$name: verify firma del RFC", Ed25519.verify(expectedSignature, message, expectedPublicKey))

        // El punto público debe ser un punto válido y canónico de la curva.
        assertTrue("$name: isOnCurve", Ed25519.isOnCurve(expectedPublicKey))
    }

    @Test
    fun rfc8032Test1EmptyMessage() {
        assertEd25519RfcVector(
            name = "RFC 8032 TEST 1",
            secretKeyHex = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
            publicKeyHex = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
            messageHex = "",
            signatureHex = "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
        )
    }

    @Test
    fun rfc8032Test2OneByteMessage() {
        assertEd25519RfcVector(
            name = "RFC 8032 TEST 2",
            secretKeyHex = "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
            publicKeyHex = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
            messageHex = "72",
            signatureHex = "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
        )
    }

    @Test
    fun rfc8032Test3TwoByteMessage() {
        assertEd25519RfcVector(
            name = "RFC 8032 TEST 3",
            secretKeyHex = "c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7",
            publicKeyHex = "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025",
            messageHex = "af82",
            signatureHex = "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac" +
                "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
        )
    }

    @Test
    fun rfc8032Test1024() {
        // TEST 1024 no significa 1024 bytes: RFC 8032 lista un mensaje de 1023 bytes.
        assertEd25519RfcVector(
            name = "RFC 8032 TEST 1024",
            secretKeyHex = "f5e5767cf153319517630f226876b86c8160cc583bc013744c6bf255f5cc0ee5",
            publicKeyHex = "278117fc144c72340f67d0f2316e8386ceffbf2b2428c9c51fef7c597f1d426e",
            messageHex = RFC8032_TEST_1024_MESSAGE_HEX,
            signatureHex = "0aab4c900501b3e24d7cdf4663326a3a87df5e4843b2cbdb67cbf6e460fec350" +
                "aa5371b1508f9f4528ecea23c436d94b5e8fcd4f681e30a6ac00a9704a188a03",
        )
    }

    @Test
    fun rfc8032TestShaAbc() {
        assertEd25519RfcVector(
            name = "RFC 8032 TEST SHA(abc)",
            secretKeyHex = "833fe62409237b9d62ec77587520911e9a759cec1d19755b7da901b96dca3d42",
            publicKeyHex = "ec172b93ad5e563bf4932c70e1245034c35467ef2efd4d64ebf819683467e2bf",
            messageHex = RFC8032_SHA_ABC_MESSAGE_HEX,
            signatureHex = "dc2a4459e7369633a52b1bf277839a00201009a3efbf3ecb69bea2186c26b589" +
                "09351fc9ac90b3ecfdfbc7c66431e0303dca179c138ac17ad9bef1177331a704",
        )
    }

    // =====================================================================================
    // Ed25519 — ida y vuelta y rechazo de firmas corruptas
    // =====================================================================================

    @Test
    fun signVerifyRoundTripWithRandomMessages() {
        val random = SecureRandom()
        val keyPair = Ed25519.generateKeyPair(random)
        assertEquals("semilla de 32 bytes", 32, keyPair.privateSeed.size)
        assertEquals("clave pública de 32 bytes", 32, keyPair.publicKey.size)
        assertEquals(
            "la clave pública se puede re-derivar de la semilla",
            keyPair.publicKey.toHex(),
            Ed25519.keyPairFromSeed(keyPair.privateSeed).publicKey.toHex(),
        )

        for (length in intArrayOf(0, 1, 2, 15, 16, 31, 32, 33, 63, 64, 65, 100, 255, 256, 1000)) {
            val message = ByteArray(length).also { random.nextBytes(it) }
            val signature = Ed25519.sign(message, keyPair.privateSeed)
            assertEquals("longitud de firma para mensaje de $length bytes", 64, signature.size)
            assertTrue("round-trip con mensaje de $length bytes", Ed25519.verify(signature, message, keyPair.publicKey))
        }

        // Una firma de un mensaje no debe validar otro mensaje.
        val first = ByteArray(32).also { random.nextBytes(it) }
        val second = ByteArray(32).also { random.nextBytes(it) }
        val firstSignature = Ed25519.sign(first, keyPair.privateSeed)
        assertFalse(Ed25519.verify(firstSignature, second, keyPair.publicKey))

        // Una clave distinta no debe validar la firma.
        val otherKeyPair = Ed25519.generateKeyPair(random)
        assertFalse(Ed25519.verify(firstSignature, first, otherKeyPair.publicKey))
    }

    @Test
    fun verifyRejectsTamperedSignature() {
        val seed = RFC8032_TEST_1_SECRET_KEY.hexToBytes()
        val keyPair = Ed25519.keyPairFromSeed(seed)
        val message = "AirPlay pair-verify handshake".toByteArray(Charsets.UTF_8)
        val signature = Ed25519.sign(message, seed)
        assertTrue(Ed25519.verify(signature, message, keyPair.publicKey))

        // Cualquier bit alterado de la firma (R o S) debe invalidarla.
        for (byteIndex in signature.indices) {
            for (bit in intArrayOf(0x01, 0x80)) {
                val corrupted = signature.copyOf()
                corrupted[byteIndex] = (corrupted[byteIndex].toInt() xor bit).toByte()
                assertFalse(
                    "firma corrupta (byte $byteIndex, máscara 0x%02x) aceptada".format(bit),
                    Ed25519.verify(corrupted, message, keyPair.publicKey),
                )
            }
        }

        // Mensaje alterado con firma correcta: rechazo.
        for (byteIndex in message.indices) {
            val corrupted = message.copyOf()
            corrupted[byteIndex] = (corrupted[byteIndex].toInt() xor 0x01).toByte()
            assertFalse(
                "mensaje corrupto (byte $byteIndex) aceptado",
                Ed25519.verify(signature, corrupted, keyPair.publicKey),
            )
        }

        // Clave pública alterada: rechazo.
        val corruptedPublicKey = keyPair.publicKey.copyOf()
        corruptedPublicKey[0] = (corruptedPublicKey[0].toInt() xor 0x01).toByte()
        assertFalse(Ed25519.verify(signature, message, corruptedPublicKey))
    }

    @Test
    fun verifyRejectsMalleableSPlusL() {
        val seed = RFC8032_TEST_1_SECRET_KEY.hexToBytes()
        val keyPair = Ed25519.keyPairFromSeed(seed)
        val message = "AirPlay pair-verify handshake".toByteArray(Charsets.UTF_8)
        val signature = Ed25519.sign(message, seed)

        // S' = S + L también satisface la ecuación escalar, pero S' >= L: RFC 8032 lo exige
        // rechazar para evitar maleabilidad de firmas.
        val s = fromLittleEndian(signature.copyOfRange(32, 64))
        val malleable = signature.copyOfRange(0, 32) + toLittleEndian(s.add(ED25519_L), 32)
        assertFalse("S + L debe rechazarse", Ed25519.verify(malleable, message, keyPair.publicKey))
    }

    @Test
    fun verifyRejectsMalformedAndNonCanonicalInputs() {
        val seed = RFC8032_TEST_1_SECRET_KEY.hexToBytes()
        val keyPair = Ed25519.keyPairFromSeed(seed)
        val message = "AirPlay".toByteArray(Charsets.UTF_8)
        val signature = Ed25519.sign(message, seed)

        // Longitudes incorrectas.
        assertFalse(Ed25519.verify(ByteArray(0), message, keyPair.publicKey))
        assertFalse(Ed25519.verify(ByteArray(63), message, keyPair.publicKey))
        assertFalse(Ed25519.verify(ByteArray(65), message, keyPair.publicKey))
        assertFalse(Ed25519.verify(signature, message, ByteArray(0)))
        assertFalse(Ed25519.verify(signature, message, ByteArray(31)))
        assertFalse(Ed25519.verify(signature, message, ByteArray(33)))

        // Firma de ceros y clave pública de ceros: nunca deben aceptarse por accidente.
        assertFalse(Ed25519.verify(ByteArray(64), message, keyPair.publicKey))
        assertFalse(Ed25519.verify(signature, message, ByteArray(32)))
        assertFalse(Ed25519.isOnCurve(ByteArray(32)))

        // Puntos de orden bajo: son puntos válidos de la curva (y = 0 es orden 4, y = -1
        // es orden 2, y = 1 es el neutro) pero nunca deben aceptarse como clave pública de
        // firma, porque con verificación cofactorless permiten forjar firmas.
        val identityEncoding = ByteArray(32).also { it[0] = 1 }
        assertFalse("el neutro debe rechazarse como clave pública", Ed25519.isOnCurve(identityEncoding))
        assertFalse("el neutro debe rechazarse en verify", Ed25519.verify(signature, message, identityEncoding))
        val orderTwoEncoding = toLittleEndian(ED25519_P.subtract(BigInteger.ONE), 32)
        assertFalse("el punto de orden 2 debe rechazarse", Ed25519.isOnCurve(orderTwoEncoding))
        assertFalse("el punto de orden 2 debe rechazarse en verify", Ed25519.verify(signature, message, orderTwoEncoding))

        // y >= p: P = 2^255 - 19 codificado en little-endian no es canónico.
        val nonCanonicalY = toLittleEndian(ED25519_P, 32)
        assertFalse("y = p debe rechazarse", Ed25519.isOnCurve(nonCanonicalY))
        assertFalse("y = p debe rechazarse en verify", Ed25519.verify(signature, message, nonCanonicalY))

        // x = 0 con bit de signo 1 (y = 1): codificación inválida según RFC 8032 §5.1.3.
        val invalidSignForZero = ByteArray(32).also { it[0] = 1; it[31] = 0x80.toByte() }
        assertFalse("x = 0 con signo 1 debe rechazarse", Ed25519.isOnCurve(invalidSignForZero))
        assertFalse("x = 0 con signo 1 debe rechazarse en verify", Ed25519.verify(signature, message, invalidSignForZero))

        // Longitudes de clave privada incorrectas: require explícito.
        assertThrows(IllegalArgumentException::class.java) { Ed25519.keyPairFromSeed(ByteArray(31)) }
        assertThrows(IllegalArgumentException::class.java) { Ed25519.sign(message, ByteArray(33)) }
    }

    // =====================================================================================
    // X25519 — vectores oficiales RFC 7748 §5.2 y §6.1
    // =====================================================================================

    @Test
    fun rfc7748Section52X25519Vector1() {
        // Función X25519(k, u): el escalar se clampea internamente (RFC 7748 §5).
        assertEquals(
            "RFC 7748 X25519 vector 1",
            "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552",
            X25519.sharedSecret(
                "a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4".hexToBytes(),
                "e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c".hexToBytes(),
            ).toHex(),
        )
    }

    @Test
    fun rfc7748Section52X25519Vector2() {
        assertEquals(
            "RFC 7748 X25519 vector 2",
            "95cbde9476e8907d7aade45cb4b873f88b595a68799fa152e6f8f7647aac7957",
            X25519.sharedSecret(
                "4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4169e7918ba0d".hexToBytes(),
                "e5210f12786811d3f4b7959d0538ae2c31dbe7106fc03c3efc4cd549c715a493".hexToBytes(),
            ).toHex(),
        )
    }

    @Test
    fun rfc7748Section61EcdhTestVector() {
        val alicePrivate = "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a".hexToBytes()
        val alicePublic = "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"
        val bobPrivate = "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb".hexToBytes()
        val bobPublic = "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
        val sharedSecret = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"

        assertEquals("clave pública de Alice", alicePublic, X25519.publicKeyFromPrivate(alicePrivate).toHex())
        assertEquals("clave pública de Bob", bobPublic, X25519.publicKeyFromPrivate(bobPrivate).toHex())
        assertEquals(
            "secreto compartido (Alice)",
            sharedSecret,
            X25519.sharedSecret(alicePrivate, bobPublic.hexToBytes()).toHex(),
        )
        assertEquals(
            "secreto compartido (Bob)",
            sharedSecret,
            X25519.sharedSecret(bobPrivate, alicePublic.hexToBytes()).toHex(),
        )
        assertFalse("el secreto no puede ser cero", X25519.isAllZero(sharedSecret.hexToBytes()))
    }

    @Test
    fun x25519DiffieHellmanRoundTrip() {
        val random = SecureRandom()
        repeat(4) {
            val alice = X25519.generateKeyPair(random)
            val bob = X25519.generateKeyPair(random)
            assertEquals(32, alice.privateKey.size)
            assertEquals(32, alice.publicKey.size)
            assertEquals(
                "la clave pública se deriva de la privada",
                alice.publicKey.toHex(),
                X25519.publicKeyFromPrivate(alice.privateKey).toHex(),
            )
            val aliceSide = X25519.sharedSecret(alice.privateKey, bob.publicKey)
            val bobSide = X25519.sharedSecret(bob.privateKey, alice.publicKey)
            assertEquals("ambos lados calculan el mismo secreto", aliceSide.toHex(), bobSide.toHex())
            assertFalse("el secreto no puede ser todo ceros", X25519.isAllZero(aliceSide))
        }

        // Longitudes inválidas: require explícito.
        assertThrows(IllegalArgumentException::class.java) { X25519.publicKeyFromPrivate(ByteArray(31)) }
        assertThrows(IllegalArgumentException::class.java) {
            X25519.sharedSecret(ByteArray(32), ByteArray(33))
        }
    }

    // =====================================================================================
    // AES-128-CTR — NIST SP 800-38A F.5.1 y offsets de keystream
    // =====================================================================================

    @Test
    fun nistSp80038aF51Aes128CtrEncrypt() {
        assertEquals(
            "NIST SP 800-38A F.5.1 CTR-AES128.Encrypt",
            NIST_F51_CIPHERTEXT,
            AesCtr.crypt(NIST_F51_KEY.hexToBytes(), NIST_F51_INITIAL_COUNTER.hexToBytes(),
                NIST_F51_PLAINTEXT.hexToBytes()).toHex(),
        )
    }

    @Test
    fun nistSp80038aF51Aes128CtrDecrypt() {
        assertEquals(
            "NIST SP 800-38A F.5.1 CTR-AES128.Decrypt",
            NIST_F51_PLAINTEXT,
            AesCtr.crypt(NIST_F51_KEY.hexToBytes(), NIST_F51_INITIAL_COUNTER.hexToBytes(),
                NIST_F51_CIPHERTEXT.hexToBytes()).toHex(),
        )
    }

    @Test
    fun aesCtrOffsetInWholeBlocksMatchesNistCounterIncrement() {
        val key = NIST_F51_KEY.hexToBytes()
        val iv = NIST_F51_INITIAL_COUNTER.hexToBytes()
        val plaintext = NIST_F51_PLAINTEXT.hexToBytes()
        val ciphertext = NIST_F51_CIPHERTEXT.hexToBytes()

        // Offset de un bloque: debe producir el ciphertext desde el bloque 2 en adelante.
        val offsetOneBlock = AesCtr.crypt(key, iv, plaintext.copyOfRange(16, 64), 16).toHex()
        assertEquals(ciphertext.toHex().substring(32, 128), offsetOneBlock)

        // Offset de tres bloques: único bloque restante.
        val offsetThreeBlocks = AesCtr.crypt(key, iv, plaintext.copyOfRange(48, 64), 48).toHex()
        assertEquals(ciphertext.toHex().substring(96, 128), offsetThreeBlocks)
    }

    @Test
    fun aesCtrNonBlockAlignedOffsetMatchesNistKeystream() {
        val key = NIST_F51_KEY.hexToBytes()
        val iv = NIST_F51_INITIAL_COUNTER.hexToBytes()
        val plaintext = NIST_F51_PLAINTEXT.hexToBytes()
        val ciphertextHex = NIST_F51_CIPHERTEXT

        // Offset de 5 bytes: el keystream empieza a mitad del primer bloque.
        val result = AesCtr.crypt(key, iv, plaintext.copyOfRange(5, 64), 5).toHex()
        assertEquals(ciphertextHex.substring(10), result)
    }

    @Test
    fun aesCtrOffsetIsConsistentWithPaddedZeroKeystream() {
        val random = SecureRandom()
        val key = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(16).also { random.nextBytes(it) }
        val data = ByteArray(64).also { random.nextBytes(it) }

        // crypt(padded, offset = 0) con padding de ceros equivale al keystream puro;
        // la parte posterior al padding debe coincidir con crypt(data, offset).
        for (offset in intArrayOf(1, 5, 15, 17, 23, 63, 64, 1000)) {
            val padded = ByteArray(offset) + data
            val reference = AesCtr.crypt(key, iv, padded).copyOfRange(offset, offset + data.size)
            assertEquals(
                "offset $offset",
                reference.toHex(),
                AesCtr.crypt(key, iv, data, offset).toHex(),
            )
        }
    }

    @Test
    fun aesCtrOffset64ForPairVerify() {
        val random = SecureRandom()
        val key = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(16).also { random.nextBytes(it) }
        val data = ByteArray(128).also { random.nextBytes(it) }

        // En pair-verify el keystream se consume 64 bytes (4 bloques) antes de descifrar;
        // saltar 64 bytes del keystream debe equivaler a empezar con el contador + 4.
        val advancedCounter = addToCounter(iv, 4)
        assertEquals(
            "offset de 64 bytes = contador incrementado 4 bloques",
            AesCtr.crypt(key, advancedCounter, data).toHex(),
            AesCtr.crypt(key, iv, data, 64).toHex(),
        )

        // Más offset: 80 bytes = bloque 5 exacto.
        assertEquals(
            "offset de 80 bytes = contador incrementado 5 bloques",
            AesCtr.crypt(key, addToCounter(iv, 5), data).toHex(),
            AesCtr.crypt(key, iv, data, 80).toHex(),
        )
    }

    @Test
    fun aesCtrRoundTripAndEdgeCases() {
        val random = SecureRandom()
        val key = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(16).also { random.nextBytes(it) }

        assertEquals("datos vacíos devuelven vacío", 0, AesCtr.crypt(key, iv, ByteArray(0)).size)

        for (length in intArrayOf(1, 15, 16, 17, 31, 100, 1000)) {
            val plaintext = ByteArray(length).also { random.nextBytes(it) }
            for (offset in intArrayOf(0, 1, 15, 16, 64)) {
                val ciphertext = AesCtr.crypt(key, iv, plaintext, offset)
                assertEquals("longitud cifrada $length/$offset", length, ciphertext.size)
                assertFalse("el ciphertext difiere del plaintext en $length/$offset", plaintext.contentEquals(ciphertext))
                assertTrue(
                    "round-trip $length/$offset",
                    plaintext.contentEquals(AesCtr.crypt(key, iv, ciphertext, offset)),
                )
            }
        }

        // Parámetros inválidos.
        assertThrows(IllegalArgumentException::class.java) { AesCtr.crypt(ByteArray(15), iv, ByteArray(16)) }
        assertThrows(IllegalArgumentException::class.java) { AesCtr.crypt(key, ByteArray(15), ByteArray(16)) }
        assertThrows(IllegalArgumentException::class.java) {
            AesCtr.crypt(key, iv, ByteArray(16), -1)
        }
    }

    // =====================================================================================
    // Constantes de los vectores oficiales
    // =====================================================================================

    private companion object {
        const val RFC8032_TEST_1_SECRET_KEY =
            "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"

        val ED25519_P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        val ED25519_L: BigInteger = BigInteger.ONE.shiftLeft(252)
            .add(BigInteger("27742317777372353535851937790883648493"))

        // NIST SP 800-38A, F.5.1 CTR-AES128.
        const val NIST_F51_KEY = "2b7e151628aed2a6abf7158809cf4f3c"
        const val NIST_F51_INITIAL_COUNTER = "f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff"
        const val NIST_F51_PLAINTEXT =
            "6bc1bee22e409f96e93d7e117393172a" +
                "ae2d8a571e03ac9c9eb76fac45af8e51" +
                "30c81c46a35ce411e5fbc1191a0a52ef" +
                "f69f2445df4f9b17ad2b417be66c3710"
        const val NIST_F51_CIPHERTEXT =
            "874d6191b620e3261bef6864990db6ce" +
                "9806f66b7970fdff8617187bb9fffdff" +
                "5ae4df3edbd5d35e5b4f09020db03eab" +
                "1e031dda2fbe03d1792170a0f3009cee"

        // RFC 8032 §7.1 TEST 1024: mensaje de 1023 bytes.
        val RFC8032_TEST_1024_MESSAGE_HEX =
            "08b8b2b733424243760fe426a4b54908632110a66c2f6591eabd3345e3e4eb98" +
            "fa6e264bf09efe12ee50f8f54e9f77b1e355f6c50544e23fb1433ddf73be84d8" +
            "79de7c0046dc4996d9e773f4bc9efe5738829adb26c81b37c93a1b270b20329d" +
            "658675fc6ea534e0810a4432826bf58c941efb65d57a338bbd2e26640f89ffbc" +
            "1a858efcb8550ee3a5e1998bd177e93a7363c344fe6b199ee5d02e82d522c4fe" +
            "ba15452f80288a821a579116ec6dad2b3b310da903401aa62100ab5d1a36553e" +
            "06203b33890cc9b832f79ef80560ccb9a39ce767967ed628c6ad573cb116dbef" +
            "efd75499da96bd68a8a97b928a8bbc103b6621fcde2beca1231d206be6cd9ec7" +
            "aff6f6c94fcd7204ed3455c68c83f4a41da4af2b74ef5c53f1d8ac70bdcb7ed1" +
            "85ce81bd84359d44254d95629e9855a94a7c1958d1f8ada5d0532ed8a5aa3fb2" +
            "d17ba70eb6248e594e1a2297acbbb39d502f1a8c6eb6f1ce22b3de1a1f40cc24" +
            "554119a831a9aad6079cad88425de6bde1a9187ebb6092cf67bf2b13fd65f270" +
            "88d78b7e883c8759d2c4f5c65adb7553878ad575f9fad878e80a0c9ba63bcbcc" +
            "2732e69485bbc9c90bfbd62481d9089beccf80cfe2df16a2cf65bd92dd597b07" +
            "07e0917af48bbb75fed413d238f5555a7a569d80c3414a8d0859dc65a46128ba" +
            "b27af87a71314f318c782b23ebfe808b82b0ce26401d2e22f04d83d1255dc51a" +
            "ddd3b75a2b1ae0784504df543af8969be3ea7082ff7fc9888c144da2af58429e" +
            "c96031dbcad3dad9af0dcbaaaf268cb8fcffead94f3c7ca495e056a9b47acdb7" +
            "51fb73e666c6c655ade8297297d07ad1ba5e43f1bca32301651339e22904cc8c" +
            "42f58c30c04aafdb038dda0847dd988dcda6f3bfd15c4b4c4525004aa06eeff8" +
            "ca61783aacec57fb3d1f92b0fe2fd1a85f6724517b65e614ad6808d6f6ee34df" +
            "f7310fdc82aebfd904b01e1dc54b2927094b2db68d6f903b68401adebf5a7e08" +
            "d78ff4ef5d63653a65040cf9bfd4aca7984a74d37145986780fc0b16ac451649" +
            "de6188a7dbdf191f64b5fc5e2ab47b57f7f7276cd419c17a3ca8e1b939ae49e4" +
            "88acba6b965610b5480109c8b17b80e1b7b750dfc7598d5d5011fd2dcc5600a3" +
            "2ef5b52a1ecc820e308aa342721aac0943bf6686b64b2579376504ccc493d97e" +
            "6aed3fb0f9cd71a43dd497f01f17c0e2cb3797aa2a2f256656168e6c496afc5f" +
            "b93246f6b1116398a346f1a641f3b041e989f7914f90cc2c7fff357876e506b5" +
            "0d334ba77c225bc307ba537152f3f1610e4eafe595f6d9d90d11faa933a15ef1" +
            "369546868a7f3a45a96768d40fd9d03412c091c6315cf4fde7cb68606937380d" +
            "b2eaaa707b4c4185c32eddcdd306705e4dc1ffc872eeee475a64dfac86aba41c" +
            "0618983f8741c5ef68d3a101e8a3b8cac60c905c15fc910840b94c00a0b9d0"

        // RFC 8032 §7.1 TEST SHA(abc): SHA-512("abc") (64 bytes).
        val RFC8032_SHA_ABC_MESSAGE_HEX =
            "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a" +
            "2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f"
    }

    // =====================================================================================
    // Utilidades de test
    // =====================================================================================

    private fun toLittleEndian(value: BigInteger, length: Int): ByteArray {
        val out = ByteArray(length)
        for (i in 0 until length) {
            out[i] = (value.shiftRight(8 * i).toInt() and 0xFF).toByte()
        }
        return out
    }

    private fun fromLittleEndian(bytes: ByteArray): BigInteger {
        val bigEndian = ByteArray(bytes.size)
        for (i in bytes.indices) {
            bigEndian[bytes.size - 1 - i] = bytes[i]
        }
        return BigInteger(1, bigEndian)
    }

    /** Devuelve [iv] con [blocks] bloques AES sumados al contador big-endian de 128 bits. */
    private fun addToCounter(iv: ByteArray, blocks: Int): ByteArray {
        val out = iv.copyOf()
        var carry = blocks
        var i = out.size - 1
        while (i >= 0 && carry != 0) {
            val sum = (out[i].toInt() and 0xFF) + (carry and 0xFF)
            out[i] = (sum and 0xFF).toByte()
            carry = (carry ushr 8) + (sum ushr 8)
            i--
        }
        return out
    }
}
