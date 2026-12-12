package com.airplay.tv.core

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Central in-memory log ring buffer shared by every module. It mirrors to logcat and
 * feeds the on-screen diagnostics panel, so real hardware behaviour can be inspected
 * both remotely (adb logcat) and from the TV UI.
 */
object Logs {

    enum class Level { DEBUG, INFO, WARN, ERROR }

    data class Entry(
        val timestamp: Long,
        val level: Level,
        val tag: String,
        val message: String,
    ) {
        fun formatted(): String = "${TIME_FORMAT.format(Date(timestamp))} ${level.name.first()} [$tag] $message"
    }

    private val TIME_FORMAT = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private const val MAX_ENTRIES = 3000
    private const val LOGCAT_CHUNK = 3500

    private val entries = ArrayDeque<Entry>()
    private val listeners = CopyOnWriteArrayList<(Entry) -> Unit>()

    fun d(tag: String, message: String) = log(Level.DEBUG, tag, message)
    fun i(tag: String, message: String) = log(Level.INFO, tag, message)
    fun w(tag: String, message: String) = log(Level.WARN, tag, message)
    fun e(tag: String, message: String) = log(Level.ERROR, tag, message)
    fun e(tag: String, message: String, throwable: Throwable) {
        log(Level.ERROR, tag, "$message: ${throwable.javaClass.simpleName}: ${throwable.message}")
    }

    private fun log(level: Level, tag: String, message: String) {
        when (level) {
            Level.DEBUG -> Log.d("AirPlay/$tag", message.take(LOGCAT_CHUNK))
            Level.INFO -> Log.i("AirPlay/$tag", message.take(LOGCAT_CHUNK))
            Level.WARN -> Log.w("AirPlay/$tag", message.take(LOGCAT_CHUNK))
            Level.ERROR -> Log.e("AirPlay/$tag", message.take(LOGCAT_CHUNK))
        }
        val entry = Entry(System.currentTimeMillis(), level, tag, message)
        synchronized(entries) {
            entries.addLast(entry)
            while (entries.size > MAX_ENTRIES) entries.removeFirst()
        }
        for (listener in listeners) {
            runCatching { listener(entry) }
        }
    }

    fun snapshot(): List<Entry> = synchronized(entries) { entries.toList() }

    fun recent(count: Int): List<Entry> = synchronized(entries) {
        entries.toList().takeLast(count.coerceAtLeast(0))
    }

    fun addListener(listener: (Entry) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (Entry) -> Unit) {
        listeners.remove(listener)
    }

    fun clear() {
        synchronized(entries) { entries.clear() }
    }
}
