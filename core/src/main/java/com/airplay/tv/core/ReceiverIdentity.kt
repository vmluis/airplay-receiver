package com.airplay.tv.core

/**
 * Stable identity of this receiver.
 *
 * - deviceId: AirPlay hardware address string (AA:BB:CC:DD:EE:FF)
 * - pkHex: 32 byte public key announced in the mDNS TXT record / GET /info
 * - ed25519SeedHex: persistent 32 byte Ed25519 seed used by the legacy pairing handshake;
 *   the public key derived from it is returned by POST /pair-setup.
 */
data class ReceiverIdentity(
    val deviceId: String,
    val name: String,
    val pkHex: String,
    val ed25519SeedHex: String,
) {
    val pkBytes: ByteArray get() = pkHex.hexToBytes()

    val ed25519SeedBytes: ByteArray get() = ed25519SeedHex.hexToBytes()

    fun normalizedName(): String = name.trim().ifEmpty { AirPlayConstants.RECEIVER_DISPLAY_NAME_DEFAULT }
}
