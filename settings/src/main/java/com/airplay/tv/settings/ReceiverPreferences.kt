package com.airplay.tv.settings

import android.content.Context
import com.airplay.tv.core.AirPlayConstants
import com.airplay.tv.core.ReceiverIdentity
import com.airplay.tv.core.toHex
import java.security.SecureRandom
import java.util.Locale

/**
 * Persistent receiver configuration (device identity, display name, network and playback
 * preferences). SharedPreferences is intentional: it is immediately readable from every
 * process/thread and survives reboots without async initialisation races in the receiver service.
 */
class ReceiverPreferences(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val random = SecureRandom()

    fun identity(): ReceiverIdentity {
        var deviceId = prefs.getString(KEY_DEVICE_ID, null)
        var pkHex = prefs.getString(KEY_PK, null)
        var name = prefs.getString(KEY_NAME, null)
        var ed25519Seed = prefs.getString(KEY_ED25519_SEED, null)
        var changed = false
        if (deviceId.isNullOrBlank()) {
            deviceId = generateDeviceId()
            changed = true
        }
        if (pkHex.isNullOrBlank() || pkHex.length != 64) {
            pkHex = generatePkHex()
            changed = true
        }
        if (ed25519Seed.isNullOrBlank() || ed25519Seed.length != 64) {
            ed25519Seed = generateEd25519SeedHex()
            changed = true
        }
        if (name.isNullOrBlank()) {
            name = AirPlayConstants.RECEIVER_DISPLAY_NAME_DEFAULT
            changed = true
        }
        if (changed) {
            prefs.edit()
                .putString(KEY_DEVICE_ID, deviceId)
                .putString(KEY_PK, pkHex)
                .putString(KEY_ED25519_SEED, ed25519Seed)
                .putString(KEY_NAME, name)
                .apply()
        }
        return ReceiverIdentity(deviceId = deviceId, name = name, pkHex = pkHex, ed25519SeedHex = ed25519Seed)
    }

    var receiverName: String
        get() = identity().name
        set(value) {
            prefs.edit().putString(KEY_NAME, value.trim().ifEmpty { AirPlayConstants.RECEIVER_DISPLAY_NAME_DEFAULT }).apply()
        }

    var port: Int
        get() = prefs.getInt(KEY_PORT, AirPlayConstants.AIRPLAY_PORT)
        set(value) = prefs.edit().putInt(KEY_PORT, value).apply()

    var advertiseOnStart: Boolean
        get() = prefs.getBoolean(KEY_ADVERTISE, true)
        set(value) = prefs.edit().putBoolean(KEY_ADVERTISE, value).apply()

    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean(KEY_AUTO_START, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_START, value).apply()

    var audioEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUDIO_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_AUDIO_ENABLED, value).apply()

    var volume: Float
        get() = prefs.getFloat(KEY_VOLUME, 0.8f).coerceIn(0f, 1f)
        set(value) = prefs.edit().putFloat(KEY_VOLUME, value.coerceIn(0f, 1f)).apply()

    var qualityProfile: String
        get() = prefs.getString(KEY_QUALITY, "balanced") ?: "balanced"
        set(value) = prefs.edit().putString(KEY_QUALITY, value).apply()

    var preferredResolution: String
        get() = prefs.getString(KEY_RESOLUTION, "auto") ?: "auto"
        set(value) = prefs.edit().putString(KEY_RESOLUTION, value).apply()

    var targetFps: Int
        get() = prefs.getInt(KEY_TARGET_FPS, 60)
        set(value) = prefs.edit().putInt(KEY_TARGET_FPS, value).apply()

    /**
     * Resolution advertised to AirPlay senders ("auto", "1080p", "720p", "576p"). Lower values
     * reduce bandwidth and latency at the cost of sharpness; applied on the next session because
     * the sender reads it from GET /info when it connects.
     */
    var mirrorResolution: String
        get() = prefs.getString(KEY_MIRROR_RESOLUTION, "auto") ?: "auto"
        set(value) = prefs.edit().putString(KEY_MIRROR_RESOLUTION, value).apply()

    /** Max FPS advertised to senders (0 = auto/display, 60, 50, 30). */
    var mirrorMaxFps: Int
        get() = prefs.getInt(KEY_MIRROR_MAX_FPS, 0)
        set(value) = prefs.edit().putInt(KEY_MIRROR_MAX_FPS, value).apply()

    /** Latency profile: "ultra", "balanced" or "quality". */
    var latencyProfile: String
        get() = prefs.getString(KEY_LATENCY_PROFILE, "balanced") ?: "balanced"
        set(value) = prefs.edit().putString(KEY_LATENCY_PROFILE, value).apply()

    /** AudioTrack buffer size in AAC frames (2..16, 480 samples each; 1 frame = 10.88 ms). */
    var audioBufferFrames: Int
        get() = prefs.getInt(KEY_AUDIO_BUFFER_FRAMES, DEFAULT_AUDIO_BUFFER_FRAMES).coerceIn(2, 16)
        set(value) = prefs.edit().putInt(KEY_AUDIO_BUFFER_FRAMES, value.coerceIn(2, 16)).apply()

    /** Frame pacing: align rendering to display vsync (recommended on). */
    var framePacing: Boolean
        get() = prefs.getBoolean(KEY_FRAME_PACING, true)
        set(value) = prefs.edit().putBoolean(KEY_FRAME_PACING, value).apply()

    /** Ask the display to switch to a mode matching the source frame rate (reduces judder). */
    var matchDisplayFrameRate: Boolean
        get() = prefs.getBoolean(KEY_MATCH_DISPLAY_RATE, true)
        set(value) = prefs.edit().putBoolean(KEY_MATCH_DISPLAY_RATE, value).apply()

    /** True once the Android 13+ notification runtime permission was requested (V-15). */
    var notificationPermissionRequested: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, false)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, value).apply()

    /** Extra digital gain applied to the AirPlay audio (0..12 dB). */
    var audioBoostDb: Float
        get() = prefs.getFloat(KEY_AUDIO_BOOST_DB, 0f).coerceIn(0f, 12f)
        set(value) = prefs.edit().putFloat(KEY_AUDIO_BOOST_DB, value.coerceIn(0f, 12f)).apply()

    // ---------------------------------------------------------------- live change listeners

    /** Registers a SharedPreferences change listener (same process, synchronous delivery). */
    fun addChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun removeChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    private fun generateDeviceId(): String {
        val bytes = ByteArray(6)
        random.nextBytes(bytes)
        bytes[0] = ((bytes[0].toInt() and 0xFC) or 0x02).toByte() // locally administered unicast
        return bytes.joinToString(":") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }
    }

    private fun generatePkHex(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return bytes.toHex()
    }

    private fun generateEd25519SeedHex(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return bytes.toHex()
    }

    companion object {
        const val DEFAULT_AUDIO_BUFFER_FRAMES = 8

        private const val PREFS_NAME = "airplay_receiver_prefs"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_PK = "pk_hex"
        private const val KEY_ED25519_SEED = "ed25519_seed_hex"
        private const val KEY_NAME = "receiver_name"
        private const val KEY_PORT = "port"
        private const val KEY_ADVERTISE = "advertise"
        private const val KEY_AUTO_START = "auto_start"
        private const val KEY_AUDIO_ENABLED = "audio_enabled"
        private const val KEY_VOLUME = "volume"
        private const val KEY_QUALITY = "quality_profile"
        private const val KEY_RESOLUTION = "preferred_resolution"
        private const val KEY_TARGET_FPS = "target_fps"
        private const val KEY_MIRROR_RESOLUTION = "mirror_resolution"
        private const val KEY_MIRROR_MAX_FPS = "mirror_max_fps"
        private const val KEY_LATENCY_PROFILE = "latency_profile"
        private const val KEY_AUDIO_BUFFER_FRAMES = "audio_buffer_frames"
        private const val KEY_AUDIO_BOOST_DB = "audio_boost_db"
        private const val KEY_FRAME_PACING = "frame_pacing"
        private const val KEY_MATCH_DISPLAY_RATE = "match_display_frame_rate"
        private const val KEY_NOTIFICATION_PERMISSION_REQUESTED = "notification_permission_requested"
    }
}
