package com.airplay.tv.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.airplay.tv.core.Logs
import com.airplay.tv.settings.ReceiverPreferences

/**
 * Starts the receiver after a cold boot when the user enabled "Iniciar con el TV" (V-14).
 * Foreground-service launch restrictions depend on the Android version/manufacturer, so the
 * start is guarded: if the system rejects it the receiver simply stays stopped and the error is
 * logged instead of crashing at boot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = runCatching { ReceiverPreferences(context) }.getOrNull() ?: return
        if (!prefs.autoStartOnBoot) return
        Logs.i("Boot", "Auto starting receiver after boot")
        try {
            AirPlayService.start(context)
        } catch (t: Throwable) {
            // e.g. ForegroundServiceStartNotAllowedException on restricted boot paths.
            Logs.w("Boot", "Auto start after boot not allowed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}
