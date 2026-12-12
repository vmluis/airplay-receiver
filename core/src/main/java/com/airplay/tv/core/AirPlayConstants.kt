package com.airplay.tv.core

/**
 * Constants that describe the AirPlay receiver as an Apple TV 3,2 class device.
 * Values follow the public reverse-engineered AirPlay protocol and the well known
 * open source receivers (UxPlay / RPiPlay); see docs/PROTOCOL_SPEC_INTERNAL.md.
 */
object AirPlayConstants {

    /** Main AirPlay control/HTTP port. */
    const val AIRPLAY_PORT = 7000

    /** Model reported to senders. AppleTV3,2 supports AirPlay 1 mirroring at 1080p. */
    const val DEVICE_MODEL = "AppleTV3,2"

    /** Advertised AirPlay source version (Apple TV 6.2 style). */
    const val SOURCE_VERSION = "220.68"

    /** AirPlay "vv" version, 2 selects the modern plist based protocol. */
    const val AIRPLAY_VV = "2"

    /**
     * 64 bit feature bitmask (low word first, as announced in DNS TXT).
     * 0x527FFEE6 is the UxPlay default: bit 7 (screen mirroring) set, bit 27 (legacy pairing)
     * cleared so macOS connects directly with the FairPlay handshake without pair-setup.
     * Set [LEGACY_PAIRING] to advertise 0x5A7FFEE6 instead.
     */
    const val FEATURES_LOW = 0x527FFEE6L
    const val FEATURES_HIGH = 0x0L
    const val FEATURES: Long = (FEATURES_HIGH shl 32) or FEATURES_LOW

    /** Status flags announced in the _airplay._tcp TXT record. */
    const val STATUS_FLAGS = "0x4"

    /** Feature bitmask returned by GET /server-info (AirPlay 1 video features). */
    const val SERVER_INFO_FEATURES = 0x27F

    /** Pairing identity used for HomeKit style pairing/verification. */
    const val PAIRING_IDENTITY = "2e388006-13ba-4041-9a67-25dd4a43d536"

    const val RECEIVER_DISPLAY_NAME_DEFAULT = "AirPlay Receiver"

    /** DNS-SD service types. */
    const val AIRPLAY_SERVICE_TYPE = "_airplay._tcp."
    const val RAOP_SERVICE_TYPE = "_raop._tcp."

    /** When true the receiver announces "supports legacy pairing" (bit 27) and implements pair-setup/pair-verify. */
    @Volatile var legacyPairingEnabled: Boolean = false

    fun effectiveFeaturesLow(): Long = if (legacyPairingEnabled) 0x5A7FFEE6L else FEATURES_LOW

    fun effectiveFeatures(): Long = (FEATURES_HIGH shl 32) or effectiveFeaturesLow()

    fun featuresTxt(): String = "0x%X,0x%X".format(effectiveFeaturesLow(), FEATURES_HIGH)
}
