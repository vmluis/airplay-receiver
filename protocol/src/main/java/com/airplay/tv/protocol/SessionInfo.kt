package com.airplay.tv.protocol

import com.airplay.tv.core.ReceiverIdentity

/** Snapshot of the current AirPlay session, exposed to the UI and diagnostics screens. */
data class SessionInfo(
    val clientAddress: String? = null,
    val clientName: String? = null,
    val connected: Boolean = false,
    val setupPhase: String = "idle",
    val mirroring: Boolean = false,
    val sourceWidth: Int = 0,
    val sourceHeight: Int = 0,
    val sourceFps: Int = 0,
    val videoPort: Int = 0,
    val audioPort: Int = 0,
    val connectedAtMillis: Long = 0,
    val videoPackets: Long = 0,
    val videoFrames: Long = 0,
    val audioPackets: Long = 0,
    val bytesReceived: Long = 0,
    val videoBitrateKbps: Long = 0,
    /** Control connection ("ip:port") that owns the session; foreign peers cannot control it. */
    val ownerConnection: String? = null,
)

/** Immutable description of this receiver used by the HTTP handlers. */
data class ReceiverInfo(
    val identity: ReceiverIdentity,
    val displayWidth: Int,
    val displayHeight: Int,
    val refreshRateHz: Double,
    val maxFps: Int,
    val airplayTxtRecord: ByteArray,
    val raopTxtRecord: ByteArray,
    val audioEnabled: Boolean,
)
