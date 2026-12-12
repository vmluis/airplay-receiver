package com.airplay.tv.core

private val HEX_CHARS = "0123456789abcdef".toCharArray()

fun ByteArray.toHex(): String {
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = HEX_CHARS[v ushr 4]
        out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
    }
    return String(out)
}

fun String.hexToBytes(): ByteArray {
    val clean = filterNot { it.isWhitespace() || it == ':' || it == '-' }
    require(clean.length % 2 == 0) { "Invalid hex string length ${clean.length}" }
    return ByteArray(clean.length / 2) {
        ((Character.digit(clean[it * 2], 16) shl 4) or Character.digit(clean[it * 2 + 1], 16)).toByte()
    }
}

fun ByteArray.startsWithAscii(prefix: String): Boolean {
    if (size < prefix.length) return false
    return prefix.indices.all { this[it] == prefix[it].code.toByte() }
}

fun ByteArray.indexOfAscii(needle: String): Int {
    if (needle.isEmpty() || size < needle.length) return -1
    outer@ for (i in 0..(size - needle.length)) {
        for (j in needle.indices) {
            if (this[i + j] != needle[j].code.toByte()) continue@outer
        }
        return i
    }
    return -1
}
