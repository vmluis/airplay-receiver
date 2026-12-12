package com.airplay.tv.app.playback

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * Observable state of the local playback pipeline (independent from network/session state).
 *
 * [update] is a compare-and-set loop over an [AtomicReference]: the decoder thread, the
 * renderer statistics thread and the UI can publish different fields concurrently without
 * losing each other's changes (the previous read-modify-write pattern could drop updates).
 */
object PlaybackState {

    data class State(
        val active: Boolean = false,
        val width: Int = 0,
        val height: Int = 0,
        val decoderFps: Double = 0.0,
        val renderFps: Double = 0.0,
        val pipelineLatencyMs: Double = 0.0,
        val bitrateKbps: Long = 0,
        val decodedFrames: Long = 0,
        val droppedFrames: Long = 0,
        val lastError: String? = null,
    )

    private val currentRef = AtomicReference(State())

    val current: State get() = currentRef.get()

    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()

    fun update(transform: (State) -> State) {
        // compareAndSet loop instead of AtomicReference.updateAndGet (API 24; minSdk is 23).
        var previous: State
        var updated: State
        do {
            previous = currentRef.get()
            updated = transform(previous)
        } while (!currentRef.compareAndSet(previous, updated))
        for (listener in listeners) runCatching { listener(updated) }
    }

    fun addListener(listener: (State) -> Unit) {
        listeners.addIfAbsent(listener)
        listener(currentRef.get())
    }

    fun removeListener(listener: (State) -> Unit) {
        listeners.remove(listener)
    }
}
