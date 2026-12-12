package com.airplay.tv.core.crypto

import java.math.BigInteger
import java.security.SecureRandom

/**
 * X25519 puro en Kotlin (RFC 7748, "Elliptic Curves for Security", §5 y §6.1).
 *
 * Motivación: Android 14 no ofrece X25519/XDH en la JCE del dispositivo, así que el
 * intercambio de claves del handshake AirPlay (pair-verify) se implementa aquí. No se usa
 * ninguna primitiva JCE: toda la aritmética es BigInteger en Kotlin.
 *
 * Implementación de la escalera de Montgomery sobre Curve25519:
 *  - p = 2^255 - 19
 *  - a24 = 121665 = (A - 2) / 4 para la curva A = 486662
 *  - la coordenada u se decodifica en little-endian enmascarando el bit 255 (RFC 7748 §5)
 *  - el escalar se "clampea" siempre: k[0] &= 248, k[31] &= 127, k[31] |= 64
 *  - la escalera se ejecuta con intercambio condicional enmascarado (sin ramas dependientes
 *    del bit secreto), y el resultado se invierte con z^(p-2) mod p.
 *
 * Referencias:
 *  - RFC 7748 §5 (X25519, pseudocódigo de la escalera de Montgomery).
 *  - RFC 7748 §5.2 (vectores de test de la función X25519) y §6.1 (test vector ECDH).
 *  - RFC 7748 §7 (consideraciones de seguridad: puntos de orden bajo).
 */
object X25519 {

    /**
     * Par de claves X25519.
     * [privateKey] son los 32 bytes aleatorios (sin clamp: el clamp se aplica al usarla) y
     * [publicKey] es X25519(privateKey, 9) codificada en 32 bytes little-endian.
     */
    data class KeyPair(val privateKey: ByteArray, val publicKey: ByteArray)

    /** p = 2^255 - 19. */
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))

    /** a24 = (486662 - 2) / 4 = 121665. */
    private val A24: BigInteger = BigInteger.valueOf(121665)

    private val ONE: BigInteger = BigInteger.ONE
    private val ZERO: BigInteger = BigInteger.ZERO

    /** Exponente p - 2 para la inversión de z (z^(p-2) = z^-1 mod p). */
    private val P_MINUS_2: BigInteger = P.subtract(BigInteger.valueOf(2))

    /** Codificación little-endian de la coordenada u del punto base: 9 || 0*31. */
    private val BASE_U: ByteArray = ByteArray(32).also { it[0] = 9 }

    /**
     * Genera un par de claves X25519 con [secureRandom] (32 bytes aleatorios).
     * La clave privada se guarda sin clamp; el clamp se aplica internamente al usarla.
     */
    fun generateKeyPair(secureRandom: SecureRandom = SecureRandom()): KeyPair {
        val privateKey = ByteArray(32)
        secureRandom.nextBytes(privateKey)
        return KeyPair(privateKey, publicKeyFromPrivate(privateKey))
    }

    /**
     * Calcula la clave pública X25519(privateKey, 9).
     *
     * @throws IllegalArgumentException si [privateKey] no mide 32 bytes.
     */
    fun publicKeyFromPrivate(privateKey: ByteArray): ByteArray {
        require(privateKey.size == 32) {
            "X25519: la clave privada debe tener 32 bytes (recibidos ${privateKey.size})"
        }
        return montgomeryLadder(clampScalar(privateKey), BASE_U)
    }

    /**
     * Calcula el secreto compartido X25519(privateKey, peerPublicKey).
     *
     * La clave privada se clampea internamente, igual que la función X25519 de RFC 7748.
     * No se valida aquí que el resultado no sea todo ceros (punto de orden bajo): RFC 7748
     * §6.1 permite al llamante abortar en ese caso; el protocolo AirPlay valida el
     * handshake aguas arriba. Ver [isAllZero].
     *
     * @throws IllegalArgumentException si alguna de las dos claves no mide 32 bytes.
     */
    fun sharedSecret(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        require(privateKey.size == 32) {
            "X25519: la clave privada debe tener 32 bytes (recibidos ${privateKey.size})"
        }
        require(peerPublicKey.size == 32) {
            "X25519: la clave pública del par debe tener 32 bytes (recibidos ${peerPublicKey.size})"
        }
        return montgomeryLadder(clampScalar(privateKey), peerPublicKey)
    }

    /** Devuelve true si [value] es todo ceros (chequeo opcional de RFC 7748 §6.1). */
    fun isAllZero(value: ByteArray): Boolean {
        var acc = 0
        for (b in value) acc = acc or b.toInt()
        return acc == 0
    }

    // ------------------------------------------------------------------ escalera de Montgomery

    /**
     * Función X25519 de RFC 7748 §5: recibe el escalar ya clampeado ([k]) y la coordenada u
     * del par ([u], 32 bytes little-endian) y devuelve [k]·u en 32 bytes little-endian.
     */
    private fun montgomeryLadder(k: ByteArray, u: ByteArray): ByteArray {
        val x1 = decodeUCoordinate(u)
        var x2 = ONE
        var z2 = ZERO
        var x3 = x1
        var z3 = ONE
        var swap = 0

        for (t in 254 downTo 0) {
            val bit = (k[t ushr 3].toInt() ushr (t and 7)) and 1
            swap = swap xor bit
            // Intercambio condicional enmascarado de (x2, x3) y (z2, z3).
            val mask = BigInteger.valueOf(if (swap == 1) -1L else 0L)
            var tmp = x2.xor(x3).and(mask)
            x2 = x2.xor(tmp)
            x3 = x3.xor(tmp)
            tmp = z2.xor(z3).and(mask)
            z2 = z2.xor(tmp)
            z3 = z3.xor(tmp)
            swap = bit

            val a = x2.add(z2).mod(P)
            val aa = a.multiply(a).mod(P)
            val b = x2.subtract(z2).mod(P)
            val bb = b.multiply(b).mod(P)
            val e = aa.subtract(bb).mod(P)
            val c = x3.add(z3).mod(P)
            val d = x3.subtract(z3).mod(P)
            val da = d.multiply(a).mod(P)
            val cb = c.multiply(b).mod(P)
            val daPlusCb = da.add(cb).mod(P)
            val daMinusCb = da.subtract(cb).mod(P)
            x3 = daPlusCb.multiply(daPlusCb).mod(P)
            z3 = x1.multiply(daMinusCb).mod(P).multiply(daMinusCb).mod(P)
            x2 = aa.multiply(bb).mod(P)
            z2 = e.multiply(aa.add(A24.multiply(e).mod(P)).mod(P)).mod(P)
        }

        // Intercambio condicional final (el flag corresponde al último bit procesado).
        val mask = BigInteger.valueOf(if (swap == 1) -1L else 0L)
        var tmp = x2.xor(x3).and(mask)
        x2 = x2.xor(tmp)
        x3 = x3.xor(tmp)
        tmp = z2.xor(z3).and(mask)
        z2 = z2.xor(tmp)
        z3 = z3.xor(tmp)

        val result = x2.multiply(z2.modPow(P_MINUS_2, P)).mod(P)
        return toLittleEndian(result, 32)
    }

    // ------------------------------------------------------------------ utilidades

    /**
     * Aplica el clamp de RFC 7748 §5 a una clave privada de 32 bytes:
     * k[0] &= 248; k[31] &= 127; k[31] |= 64.
     */
    private fun clampScalar(privateKey: ByteArray): ByteArray {
        val out = privateKey.copyOf()
        out[0] = (out[0].toInt() and 248).toByte()
        out[31] = ((out[31].toInt() and 127) or 64).toByte()
        return out
    }

    /**
     * Decodifica la coordenada u (RFC 7748 §5): little-endian, enmascarando el bit más
     * significativo. Si el valor es >= p también se reduce mod p porque toda la aritmética
     * posterior trabaja módulo p (RFC 7748 exige aceptar codificaciones no canónicas).
     */
    private fun decodeUCoordinate(u: ByteArray): BigInteger {
        val masked = u.copyOf()
        masked[31] = (masked[31].toInt() and 0x7F).toByte()
        return fromLittleEndian(masked).mod(P)
    }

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
