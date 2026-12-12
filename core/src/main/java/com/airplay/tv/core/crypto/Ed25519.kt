package com.airplay.tv.core.crypto

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Ed25519 puro en Kotlin (RFC 8032, "EdDSA: Ed25519 and Ed448").
 *
 * Motivación: Android TV / Android 14 no expone Ed25519 en la JCE del dispositivo, así que
 * el handshake AirPlay (pair-setup / pair-verify) necesita una implementación propia.
 * Solo se delegan en la JCE las primitivas disponibles de serie: SHA-512. Toda la aritmética
 * de curva es BigInteger en Kotlin.
 *
 * Parámetros (RFC 8032 §5.1):
 *  - p = 2^255 - 19 (primo del campo)
 *  - curva twisted Edwards: -x^2 + y^2 = 1 + d*x^2*y^2, con d = -121665/121666 mod p
 *  - L = 2^252 + 27742317777372353535851937790883648493 (orden del subgrupo base)
 *  - punto base B = (x, 4/5), con x recuperado como raíz par.
 *
 * Representación interna: coordenadas extendidas (X, Y, Z, T) con x = X/Z, y = Y/Z,
 * T = X*Y/Z, usando las fórmulas completas "add-2008-hwcd-3"/"dbl-2008-hwcd" de
 * Hisil-Wong-Carter-Dawson para a = -1. El rendimiento no es crítico (el handshake se
 * ejecuta una vez por conexión), la corrección sí: los tests de [CryptoVectorsTest]
 * comprueban los vectores oficiales de RFC 8032 §7.1.
 *
 * Referencias:
 *  - RFC 8032 §5.1 (parámetros y algoritmo de referencia) y §7.1 (vectores de test).
 *  - RFC 8032 §6 (Ed25519ph/ctx no implementados: AirPlay usa Ed25519 "puro").
 *  - Hisil, Wong, Carter, Dawson, "Twisted Edwards Curves Revisited" (ASIACRYPT 2008).
 */
object Ed25519 {

    /**
     * Par de claves Ed25519.
     * [privateSeed] son los 32 bytes de semilla (la "secret key" de RFC 8032) y
     * [publicKey] es la codificación comprimida de 32 bytes de [privateSeed]·B.
     */
    data class KeyPair(val privateSeed: ByteArray, val publicKey: ByteArray)

    // ------------------------------------------------------------------ constantes

    /** p = 2^255 - 19. */
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))

    /** L = 2^252 + 27742317777372353535851937790883648493 (orden del subgrupo base). */
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))

    private val ZERO: BigInteger = BigInteger.ZERO
    private val ONE: BigInteger = BigInteger.ONE

    /** d = -121665/121666 mod p. */
    private val D: BigInteger = BigInteger.valueOf(121665).negate().mod(P)
        .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)

    /** 2*d mod p (constante de las fórmulas extendidas). */
    private val D2: BigInteger = D.shiftLeft(1).mod(P)

    /** sqrt(-1) = 2^((p-1)/4) mod p. */
    private val SQRT_M1: BigInteger = BigInteger.valueOf(2)
        .modPow(P.subtract(ONE).shiftRight(2), P)

    /** Exponente (p+3)/8 usado para la raíz cuadrada en la descompresión de puntos. */
    private val SQRT_EXP: BigInteger = P.add(BigInteger.valueOf(3)).shiftRight(3)

    /** Coordenada y del punto base: 4/5 mod p. */
    private val BASE_Y: BigInteger = BigInteger.valueOf(4)
        .multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)

    /** Coordenada x del punto base (raíz par de (y^2-1)/(d*y^2+1)). */
    private val BASE_X: BigInteger = recoverX(BASE_Y, 0) ?: error("Ed25519: base point inválido")

    /** Punto base en coordenadas extendidas. */
    private val BASE = Point(BASE_X, BASE_Y, ONE, BASE_X.multiply(BASE_Y).mod(P))

    /** Elemento neutro (0, 1, 1, 0). */
    private val IDENTITY = Point(ZERO, ONE, ONE, ZERO)

    // ------------------------------------------------------------------ tipos internos

    /** Punto en coordenadas extendidas: x = X/Z, y = Y/Z, T = X*Y/Z (todo mod p). */
    private class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    // ------------------------------------------------------------------ API pública

    /**
     * Deriva el par de claves Ed25519 a partir de una semilla de 32 bytes.
     *
     * @throws IllegalArgumentException si [seed] no mide exactamente 32 bytes.
     */
    fun keyPairFromSeed(seed: ByteArray): KeyPair {
        require(seed.size == 32) { "Ed25519: la semilla debe tener 32 bytes (recibidos ${seed.size})" }
        val h = sha512(seed)
        val scalar = secretScalar(h)
        val publicKey = encodePoint(scalarMult(scalar, BASE))
        return KeyPair(seed.copyOf(), publicKey)
    }

    /**
     * Genera un par de claves nuevo con [secureRandom] (32 bytes aleatorios como semilla).
     */
    fun generateKeyPair(secureRandom: SecureRandom = SecureRandom()): KeyPair {
        val seed = ByteArray(32)
        secureRandom.nextBytes(seed)
        return keyPairFromSeed(seed)
    }

    /**
     * Firma [message] con la semilla privada [privateSeed] (32 bytes).
     *
     * @return firma de 64 bytes: R (32) || S (32, little-endian).
     * @throws IllegalArgumentException si [privateSeed] no mide 32 bytes.
     */
    fun sign(message: ByteArray, privateSeed: ByteArray): ByteArray {
        require(privateSeed.size == 32) {
            "Ed25519: la semilla privada debe tener 32 bytes (recibidos ${privateSeed.size})"
        }
        val h = sha512(privateSeed)
        val a = secretScalar(h)                       // escalar secreto clampado
        val prefix = h.copyOfRange(32, 64)            // "prefix" del hash de la semilla
        val publicKey = encodePoint(scalarMult(a, BASE))

        val r = reduceModL(sha512(prefix, message))   // r = SHA-512(prefix || M) mod L
        val rEncoded = encodePoint(scalarMult(r, BASE))
        val k = reduceModL(sha512(rEncoded, publicKey, message))
        val s = r.add(k.multiply(a)).mod(L)           // S = (r + k*a) mod L

        return rEncoded + toLittleEndian(s, 32)
    }

    /**
     * Verifica una firma Ed25519 (64 bytes) sobre [message] con [publicKey] (32 bytes).
     *
     * Verificación "cofactorless" de RFC 8032 §5.1.7: se comprueba [S]B == R + [k]A,
     * rechazando S >= L y puntos no canónicos o fuera de curva. Nunca lanza excepción:
     * cualquier entrada malformada devuelve false (apto para datos de red).
     *
     * Endurecimiento adicional sobre RFC 8032: se rechazan las claves públicas de orden
     * bajo (neutro, orden 2, 4 u 8). Con verificación cofactorless una clave como el neutro
     * permitiría forjar firmas para cualquier mensaje; las claves legítimas se generan en
     * el subgrupo de orden primo L (el escalar clampado es múltiplo de 8) y nunca se rechazan.
     */
    fun verify(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean {
        if (signature.size != 64 || publicKey.size != 32) return false
        return try {
            val a = decodePoint(publicKey) ?: return false
            if (isSmallOrder(a)) return false
            val rEncoded = signature.copyOfRange(0, 32)
            val r = decodePoint(rEncoded) ?: return false
            val s = fromLittleEndian(signature.copyOfRange(32, 64))
            if (s >= L) return false
            val k = reduceModL(sha512(rEncoded, publicKey, message))
            val sB = scalarMult(s, BASE)
            val kA = scalarMult(k, a)
            pointEquals(add(r, kA), sB)
        } catch (t: Exception) {
            false
        }
    }

    /**
     * Comprueba que [publicKey] (32 bytes) es una clave pública de firma utilizable:
     * codificación canónica de un punto de la curva Ed25519 que no es de orden bajo
     * (se descartan el elemento neutro y los puntos de orden 2, 4 y 8, que permitirían
     * forjar firmas con verificación cofactorless).
     */
    fun isOnCurve(publicKey: ByteArray): Boolean {
        if (publicKey.size != 32) return false
        return try {
            val point = decodePoint(publicKey) ?: return false
            // La codificación es la inversa exacta de encodePoint: detecta bit de signo
            // incoherente para x = 0 y cualquier representación no canónica.
            encodePoint(point).contentEquals(publicKey) && !isSmallOrder(point)
        } catch (t: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------ codificación de puntos

    /**
     * Decodifica un punto comprimido de 32 bytes (RFC 8032 §5.1.3).
     * Devuelve null si no es canónico, si y >= p o si no existe raíz cuadrada para x.
     */
    private fun decodePoint(encoded: ByteArray): Point? {
        if (encoded.size != 32) return null
        val sign = (encoded[31].toInt() ushr 7) and 1
        val yBytes = encoded.copyOf()
        yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()
        val y = fromLittleEndian(yBytes)
        if (y >= P) return null
        val x = recoverX(y, sign) ?: return null
        return Point(x, y, ONE, x.multiply(y).mod(P))
    }

    /**
     * Comprime un punto a 32 bytes: y en little-endian (32 bytes) con el bit 255 igual al
     * bit menos significativo de x (RFC 8032 §5.1.2).
     */
    private fun encodePoint(point: Point): ByteArray {
        val zInv = point.z.modInverse(P)
        val x = point.x.multiply(zInv).mod(P)
        val y = point.y.multiply(zInv).mod(P)
        val out = toLittleEndian(y, 32)
        if (x.testBit(0)) {
            out[31] = (out[31].toInt() or 0x80).toByte()
        }
        return out
    }

    /**
     * Recupera x a partir de y y del bit de signo (RFC 8032 §5.1.3):
     * x^2 = (y^2 - 1) / (d*y^2 + 1). Devuelve null si no es un punto de la curva
     * o si la codificación del signo es inválida para x = 0.
     */
    private fun recoverX(y: BigInteger, sign: Int): BigInteger? {
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(ONE).mod(P)
        val v = D.multiply(y2).add(ONE).mod(P)
        val x2 = u.multiply(v.modInverse(P)).mod(P)
        if (x2.signum() == 0) {
            // x = 0: RFC 8032 exige que el bit de signo sea 0.
            return if (sign == 0) ZERO else null
        }
        var x = x2.modPow(SQRT_EXP, P)
        if (x.multiply(x).subtract(x2).mod(P).signum() != 0) {
            x = x.multiply(SQRT_M1).mod(P)
        }
        if (x.multiply(x).subtract(x2).mod(P).signum() != 0) return null
        if ((if (x.testBit(0)) 1 else 0) != sign) {
            x = P.subtract(x)
        }
        return x
    }

    // ------------------------------------------------------------------ aritmética de curva

    /** Suma de puntos en coordenadas extendidas (fórmula completa para a = -1). */
    private fun add(p: Point, q: Point): Point {
        val a = p.y.subtract(p.x).mod(P).multiply(q.y.subtract(q.x).mod(P)).mod(P)
        val b = p.y.add(p.x).mod(P).multiply(q.y.add(q.x).mod(P)).mod(P)
        val c = p.t.multiply(D2).mod(P).multiply(q.t).mod(P)
        val d = p.z.multiply(q.z).shiftLeft(1).mod(P)
        val e = b.subtract(a).mod(P)
        val f = d.subtract(c).mod(P)
        val g = d.add(c).mod(P)
        val h = b.add(a).mod(P)
        return Point(
            e.multiply(f).mod(P),
            g.multiply(h).mod(P),
            f.multiply(g).mod(P),
            e.multiply(h).mod(P),
        )
    }

    /** Duplicación de punto en coordenadas extendidas (fórmula completa para a = -1). */
    private fun double(p: Point): Point {
        val a = p.x.multiply(p.x).mod(P)
        val b = p.y.multiply(p.y).mod(P)
        val c = p.z.multiply(p.z).shiftLeft(1).mod(P)
        val d = a.negate().mod(P)
        val e = p.x.add(p.y).mod(P).let { it.multiply(it) }.subtract(a).subtract(b).mod(P)
        val g = d.add(b).mod(P)
        val f = g.subtract(c).mod(P)
        val h = d.subtract(b).mod(P)
        return Point(
            e.multiply(f).mod(P),
            g.multiply(h).mod(P),
            f.multiply(g).mod(P),
            e.multiply(h).mod(P),
        )
    }

    /**
     * Multiplicación escalar k·P mediante double-and-add (las fórmulas son completas,
     * así que el elemento neutro y el caso k = 0 se manejan sin ramas especiales).
     */
    private fun scalarMult(scalar: BigInteger, point: Point): Point {
        var result = IDENTITY
        var addend = point
        var k = scalar
        while (k.signum() > 0) {
            if (k.testBit(0)) {
                result = add(result, addend)
            }
            addend = double(addend)
            k = k.shiftRight(1)
        }
        return result
    }

    /** Igualdad de puntos en coordenadas extendidas (comparación proyectiva). */
    private fun pointEquals(p: Point, q: Point): Boolean =
        p.x.multiply(q.z).mod(P) == q.x.multiply(p.z).mod(P) &&
            p.y.multiply(q.z).mod(P) == q.y.multiply(p.z).mod(P)

    /**
     * Comprueba si [point] es de orden bajo (8·P = neutro). Los puntos de la curva
     * Curve25519/Ed25519 tienen orden 1, 2, 4, 8 o L; [scalarMult] con 8 es barato
     * (tres duplicaciones) y descarta los cuatro subgrupos pequeños.
     */
    private fun isSmallOrder(point: Point): Boolean =
        pointEquals(scalarMult(BigInteger.valueOf(8), point), IDENTITY)

    // ------------------------------------------------------------------ utilidades

    /** SHA-512 de la concatenación de [chunks] (JCE: única primitiva delegada al sistema). */
    private fun sha512(vararg chunks: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        for (chunk in chunks) md.update(chunk)
        return md.digest()
    }

    /**
     * Aplica el clamp de RFC 8032 §5.1.5 a los 32 primeros bytes de [h] y devuelve el
     * escalar: a = h[0..31] con los 3 bits bajos a 0, el bit 255 a 0 y el bit 254 a 1.
     */
    private fun secretScalar(h: ByteArray): BigInteger {
        val a = h.copyOfRange(0, 32)
        a[0] = (a[0].toInt() and 0xF8).toByte()
        a[31] = ((a[31].toInt() and 0x7F) or 0x40).toByte()
        return fromLittleEndian(a)
    }

    /** Reduce un hash SHA-512 (64 bytes, little-endian) modulo L. */
    private fun reduceModL(hash: ByteArray): BigInteger = fromLittleEndian(hash).mod(L)

    /** Interpreta [bytes] como entero little-endian sin signo. */
    private fun fromLittleEndian(bytes: ByteArray): BigInteger {
        val bigEndian = ByteArray(bytes.size)
        for (i in bytes.indices) {
            bigEndian[bytes.size - 1 - i] = bytes[i]
        }
        return BigInteger(1, bigEndian)
    }

    /** Serializa [value] como entero little-endian sin signo en [length] bytes. */
    private fun toLittleEndian(value: BigInteger, length: Int): ByteArray {
        val out = ByteArray(length)
        for (i in 0 until length) {
            out[i] = (value.shiftRight(8 * i).toInt() and 0xFF).toByte()
        }
        return out
    }
}
