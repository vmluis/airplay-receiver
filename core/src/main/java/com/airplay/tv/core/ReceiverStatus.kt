package com.airplay.tv.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong

/**
 * Process wide observable status of the receiver. The service publishes into it and any UI
 * screen (home, settings, diagnostics) renders from it without coupling UI to the protocol
 * implementation.
 *
 * The state is stored in an [AtomicReference] and mutated with a compare-and-set loop, so two
 * threads publishing different fields at the same time (decoder stats + session events) cannot
 * lose updates.
 */
object ReceiverStatus {

    data class State(
        val serviceRunning: Boolean = false,
        val advertising: Boolean = false,
        val advertisementDetail: String = "",
        val serverRunning: Boolean = false,
        val localIp: String = "0.0.0.0",
        val port: Int = AirPlayConstants.AIRPLAY_PORT,
        val session: SessionStatus = SessionStatus(),
        val fps: Double = 0.0,
        val pipelineLatencyMs: Double = 0.0,
        val bitrateKbps: Long = 0,
        val droppedFrames: Long = 0,
        val decodedFrames: Long = 0,
        val audioActive: Boolean = false,
        val lastError: String? = null,
    )

    data class SessionStatus(
        val connected: Boolean = false,
        val clientAddress: String? = null,
        val clientName: String? = null,
        val mirroring: Boolean = false,
        val phase: String = "inactivo",
        val sourceWidth: Int = 0,
        val sourceHeight: Int = 0,
        /** Nominal source frame rate announced by the sender (0 when unknown). */
        val sourceFps: Int = 0,
    )

    private val currentRef = AtomicReference(State())
    private val updateCount = AtomicLong(0)

    val current: State get() = currentRef.get()

    fun update(transform: (State) -> State) {
        // compareAndSet loop instead of AtomicReference.updateAndGet: the latter is API 24 and
        // this receiver supports API 23 (Android TV minSdk).
        var previous: State
        var updated: State
        do {
            previous = currentRef.get()
            updated = transform(previous)
        } while (!currentRef.compareAndSet(previous, updated))
        updateCount.incrementAndGet()
        notifyListeners(updated)
    }

    fun set(state: State) {
        currentRef.set(state)
        updateCount.incrementAndGet()
        notifyListeners(state)
    }

    private fun notifyListeners(state: State) {
        for (listener in listeners) runCatching { listener(state) }
    }

    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()

    fun addListener(listener: (State) -> Unit) {
        listeners.addIfAbsent(listener)
        listener(currentRef.get())
    }

    fun removeListener(listener: (State) -> Unit) {
        listeners.remove(listener)
    }

    /** Number of successful state mutations (diagnostics/tests only). */
    internal fun mutationCount(): Long = updateCount.get()
}
