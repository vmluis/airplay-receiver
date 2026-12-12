package com.airplay.tv.core.crypto

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * AES-128-CTR continuo con desplazamiento (offset) del keystream (RFC 3686 / NIST SP 800-38A §6.5).
 *
 * Motivación: el handshake AirPlay (pair-verify) usa AES-128-CTR y necesita descifrar datos
 * cuyo keystream empieza avanzado: el intercambio de claves ya consumió 64 bytes del stream,
 * por lo que el descifrado debe arrancar en el byte 64 del keystream. Esta clase permite
 * indicar el offset en bytes (sin exigir múltiplo de 16) y devuelve el mismo cifrado
 * simétrico: crypt(k, iv, crypt(k, iv, x, off), off) = x.
 *
 * La JCE del dispositivo solo se usa como primitiva de bloque: Cipher "AES/ECB/NoPadding".
 * El modo contador se construye aquí:
 *  - bloque de contador = IV (16 bytes) interpretado como entero de 128 bits big-endian,
 *    incrementado en 1 por cada bloque de 16 bytes de keystream;
 *  - keystream = AES-ECB(contador) para bloques consecutivos;
 *  - cifrar = descifrar = XOR con el keystream.
 *
 * Nota: AES/ECB/NoPadding está disponible en todas las versiones de Android soportadas
 * (API 23+, AndroidOpenSSL/Conscrypt), mientras que AES/CTR/NoPadding no es fiable en
 * todos los proveedores.
 */
object AesCtr {

    /** Tamaño de bloque AES en bytes. */
    private const val BLOCK_SIZE = 16

    /** Número de bloques de keystream generados por llamada a Cipher (lotes de 1 KiB). */
    private const val BATCH_BLOCKS = 64

    /**
     * Cifra o descifra [data] con AES-128-CTR.
     *
     * @param key clave AES de 16 bytes.
     * @param iv contador inicial de 16 bytes (interpretado como entero big-endian).
     * @param data datos a cifrar/descifrar (puede estar vacío).
     * @param keystreamOffsetBytes número de bytes de keystream a descartar antes del primer
     *        byte de [data]. Puede no ser múltiplo de 16. Por defecto 0.
     * @return [data].size bytes cifrados/descifrados (la operación es su propia inversa).
     * @throws IllegalArgumentException si [key] no mide 16 bytes, [iv] no mide 16 bytes,
     *         o [keystreamOffsetBytes] es negativo.
     */
    fun crypt(
        key: ByteArray,
        iv: ByteArray,
        data: ByteArray,
        keystreamOffsetBytes: Int = 0,
    ): ByteArray {
        require(key.size == 16) { "AesCtr: la clave AES-128 debe tener 16 bytes (recibidos ${key.size})" }
        require(iv.size == 16) { "AesCtr: el IV debe tener 16 bytes (recibidos ${iv.size})" }
        require(keystreamOffsetBytes >= 0) {
            "AesCtr: el offset del keystream no puede ser negativo ($keystreamOffsetBytes)"
        }
        if (data.isEmpty()) return ByteArray(0)

        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))

        val blockOffset = keystreamOffsetBytes / BLOCK_SIZE
        val skip = keystreamOffsetBytes % BLOCK_SIZE

        // Contador de 128 bits big-endian: IV + blockOffset.
        val counter = iv.copyOf()
        addBlocks(counter, blockOffset.toLong())

        // Keystream necesario para cubrir el offset parcial + todos los datos.
        val neededBytes = skip + data.size
        val neededBlocks = (neededBytes + BLOCK_SIZE - 1) / BLOCK_SIZE
        val keystream = ByteArray(neededBlocks * BLOCK_SIZE)

        val batch = ByteArray(BATCH_BLOCKS * BLOCK_SIZE)
        var produced = 0
        while (produced < keystream.size) {
            val remainingBlocks = (keystream.size - produced) / BLOCK_SIZE
            val blocks = if (remainingBlocks < BATCH_BLOCKS) remainingBlocks else BATCH_BLOCKS
            for (b in 0 until blocks) {
                counter.copyInto(batch, b * BLOCK_SIZE)
                incrementCounter(counter)
            }
            cipher.doFinal(batch, 0, blocks * BLOCK_SIZE).copyInto(keystream, produced)
            produced += blocks * BLOCK_SIZE
        }

        return ByteArray(data.size) { i ->
            (data[i].toInt() xor keystream[skip + i].toInt()).toByte()
        }
    }

    /** Incrementa en uno el bloque de contador de 128 bits big-endian (con desbordamiento). */
    private fun incrementCounter(counter: ByteArray) {
        for (i in counter.indices.reversed()) {
            counter[i] = (counter[i] + 1).toByte()
            if (counter[i].toInt() != 0) return
        }
        // Desbordamiento a cero: el contador vuelve a empezar (comportamiento de CTR).
    }

    /** Suma [blocks] al contador de 128 bits big-endian [counter] (módulo 2^128). */
    private fun addBlocks(counter: ByteArray, blocks: Long) {
        var carry = blocks
        var i = counter.size - 1
        while (i >= 0 && carry != 0L) {
            val sum = (counter[i].toLong() and 0xFFL) + (carry and 0xFFL)
            counter[i] = (sum and 0xFFL).toByte()
            carry = (carry ushr 8) + (sum ushr 8)
            i--
        }
        // Si aún queda carry, el contador desborda 2^128 (se descarta, igual que CTR).
    }
}
