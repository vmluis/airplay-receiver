package com.airplay.tv.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.airplay.tv.core.Logs
import com.airplay.tv.settings.ReceiverPreferences

/**
 * DEBUG-ONLY testing hook (never shipped in the release APK): applies a preference as if the
 * settings screen had been used, so the "hot settings" behaviour can be verified over ADB:
 *
 *   adb shell am broadcast -a com.airplay.tv.debug.SET_SETTING \
 *       -n com.airplay.tv.debug/com.airplay.tv.app.DebugSettingsReceiver \
 *       --es key mirror_resolution --es value 720p
 */
class DebugSettingsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SET_SETTING) return
        val key = intent.getStringExtra("key") ?: return
        val prefs = ReceiverPreferences(context)
        val value = when (key) {
            "mirror_resolution" -> intent.getStringExtra("value") ?: return
            "latency_profile" -> intent.getStringExtra("value") ?: return
            "quality_profile" -> intent.getStringExtra("value") ?: return
            "receiver_name" -> intent.getStringExtra("value") ?: return
            "mirror_max_fps" -> intent.getStringExtra("value")?.toIntOrNull() ?: return
            "audio_buffer_frames" -> intent.getStringExtra("value")?.toIntOrNull() ?: return
            "volume" -> intent.getStringExtra("value")?.toFloatOrNull() ?: return
            "audio_boost_db" -> intent.getStringExtra("value")?.toFloatOrNull() ?: return
            "audio_enabled" -> intent.getStringExtra("value")?.toBooleanStrictOrNull() ?: return
            else -> return
        }
        when (key) {
            "mirror_resolution" -> prefs.mirrorResolution = value as String
            "latency_profile" -> prefs.latencyProfile = value as String
            "quality_profile" -> prefs.qualityProfile = value as String
            "receiver_name" -> prefs.receiverName = value as String
            "mirror_max_fps" -> prefs.mirrorMaxFps = value as Int
            "audio_buffer_frames" -> prefs.audioBufferFrames = value as Int
            "volume" -> prefs.volume = value as Float
            "audio_boost_db" -> prefs.audioBoostDb = value as Float
            "audio_enabled" -> prefs.audioEnabled = value as Boolean
        }
        Logs.i("DebugSettings", "Preference '$key' set to '$value' via debug broadcast (hot apply)")
    }

    companion object {
        const val ACTION_SET_SETTING = "com.airplay.tv.debug.SET_SETTING"
    }
}
