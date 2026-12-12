package com.airplay.tv.protocol

import com.dd.plist.BinaryPropertyListWriter
import com.dd.plist.NSArray
import com.dd.plist.NSData
import com.dd.plist.NSDictionary
import com.dd.plist.NSNumber
import com.dd.plist.NSObject
import com.dd.plist.NSString
import com.dd.plist.PropertyListParser

/** Thin, allocation-friendly helpers over dd-plist (binary plist encoding used by AirPlay). */
object Plists {

    fun string(value: String): NSString = NSString(value)

    fun data(bytes: ByteArray): NSData = NSData(bytes)

    fun int(value: Long): NSNumber = NSNumber(value)

    fun int(value: Int): NSNumber = NSNumber(value.toLong())

    fun bool(value: Boolean): NSNumber = NSNumber(value)

    fun real(value: Double): NSNumber = NSNumber(value)

    fun array(items: List<NSObject>): NSArray = NSArray(*items.toTypedArray())

    fun dict(vararg entries: Pair<String, NSObject>): NSDictionary {
        val d = NSDictionary()
        for ((k, v) in entries) d.put(k, v)
        return d
    }

    fun writeBinary(root: NSObject): ByteArray = BinaryPropertyListWriter.writeToArray(root)

    fun parseDictionary(bytes: ByteArray): NSDictionary? = runCatching {
        PropertyListParser.parse(bytes) as? NSDictionary
    }.getOrNull()

    fun parseAny(bytes: ByteArray): NSObject? = runCatching {
        PropertyListParser.parse(bytes)
    }.getOrNull()

    /** Human readable rendering of a plist value used for diagnostics/logcat. */
    fun describe(value: NSObject?, indent: Int = 0): String {
        val pad = " ".repeat(indent)
        return when (value) {
            null -> "null"
            is NSDictionary -> buildString {
                append("{\n")
                for ((k, v) in value.entries) {
                    append(pad).append("  ").append(k).append(" = ")
                    append(describe(v, indent + 2)).append("\n")
                }
                append(pad).append("}")
            }
            is NSArray -> buildString {
                append("[\n")
                for (item in value.array) {
                    append(pad).append("  ").append(describe(item, indent + 2)).append("\n")
                }
                append(pad).append("]")
            }
            is NSData -> "data(${value.bytes().size}B:${value.bytes().take(16).joinToString("") { "%02x".format(it) }})"
            is NSString -> "\"${value.content}\""
            is NSNumber -> value.toJavaObject()?.toString() ?: value.toString()
            else -> value.toString()
        }
    }

    fun getString(dict: NSDictionary, key: String): String? =
        (dict.get(key) as? NSString)?.content

    fun getLong(dict: NSDictionary, key: String): Long? =
        (dict.get(key) as? NSNumber)?.longValue()

    fun getDict(dict: NSDictionary, key: String): NSDictionary? = dict.get(key) as? NSDictionary

    fun getArray(dict: NSDictionary, key: String): NSArray? = dict.get(key) as? NSArray

    fun getData(dict: NSDictionary, key: String): ByteArray? = (dict.get(key) as? NSData)?.bytes()
}
