package com.airplay.tv.app.settings

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.MediaCodecList
import android.os.Build
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import com.airplay.tv.app.R
import com.airplay.tv.core.Logs

/**
 * "Diagnóstico" section: real device/decoder info plus the shared in-memory log ring buffer
 * (`Logs`), with auto-scroll, copy-to-clipboard and clear actions. This is the on-TV
 * counterpart of `adb logcat`, useful on a physical Chromecast.
 */
internal object DiagnosticsSection {

    private const val MAX_LOG_LINES = 400

    fun build(activity: SettingsActivity, ui: SettingsUi, root: LinearLayout): () -> Unit {
        ui.sectionHeader(
            root,
            "Diagnóstico",
            "Información real del dispositivo y visor del log interno del receptor.",
        )

        // ------------------------------------------------------------------ dispositivo
        val device = ui.card(root, "DISPOSITIVO Y CODECS")
        ui.infoRow(device, "Modelo", Build.MODEL)
        ui.infoRow(device, "Fabricante", Build.MANUFACTURER)
        ui.infoRow(device, "Dispositivo", Build.DEVICE)
        ui.infoRow(device, "Android", "API ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})")
        ui.infoRow(device, "ABI principal", Build.SUPPORTED_ABIS.firstOrNull() ?: "—")
        ui.infoRow(device, "ABIs soportadas", Build.SUPPORTED_ABIS.joinToString(", "))
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        activity.windowManager.defaultDisplay.getRealMetrics(metrics)
        ui.infoRow(device, "Pantalla", "${metrics.widthPixels}x${metrics.heightPixels} · ${metrics.densityDpi} dpi")
        ui.infoRow(device, "Decoder H.264", avcDecoderName())
        ui.infoRow(device, "Memoria total", totalMemoryMb(activity))
        ui.infoRow(device, "Sepolicy / build", Build.FINGERPRINT)

        // --------------------------------------------------------------------- logs
        val logs = ui.card(root, "LOG EN MEMORIA")

        val logText = TextView(activity)
        logText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        logText.setTextColor(activity.getColor(R.color.text_secondary))
        logText.typeface = android.graphics.Typeface.MONOSPACE
        logText.setLineSpacing(ui.dp(1).toFloat(), 1f)
        logText.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))

        val scroll = ScrollView(activity)
        scroll.setBackgroundResource(R.drawable.bg_log_panel)
        scroll.isFillViewport = true
        scroll.addView(
            logText,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        val scrollLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(215))
        scrollLp.setMargins(ui.dp(6), ui.dp(4), ui.dp(6), ui.dp(8))
        logs.addView(scroll, scrollLp)

        var autoScroll = true
        var lastEntryTimestamp = -1L

        fun renderLogs(force: Boolean = false) {
            val entries = Logs.recent(MAX_LOG_LINES)
            if (!force && !autoScroll) return
            val newest = entries.lastOrNull()?.timestamp ?: 0L
            if (!force && newest == lastEntryTimestamp) return
            lastEntryTimestamp = newest
            logText.text = if (entries.isEmpty()) {
                "(sin entradas de log todavía)"
            } else {
                entries.joinToString("\n") { it.formatted() }
            }
            if (autoScroll) {
                scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }

        val autoScrollRow = ui.toggleRow(
            card = logs,
            title = "Auto-scroll",
            summary = "Mantén el log pegado a las últimas líneas.",
            initial = true,
        ) { enabled ->
            autoScroll = enabled
            if (enabled) renderLogs(force = true)
        }

        ui.actionRow(logs, "Copiar log al portapapeles", "Copia las últimas ${MAX_LOG_LINES} líneas de log.") {
            val text = Logs.recent(MAX_LOG_LINES).joinToString("\n") { it.formatted() }
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (text.isEmpty()) {
                ui.toast("No hay log que copiar")
            } else if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("AirPlay log", text))
                ui.toast("Log copiado (${text.lines().size} líneas)")
            } else {
                ui.toast("Portapapeles no disponible")
            }
        }

        ui.actionRow(logs, "Limpiar log", "Vacía el buffer de log en memoria (el logcat continúa).") {
            Logs.clear()
            lastEntryTimestamp = -1L
            renderLogs(force = true)
            ui.toast("Log borrado")
        }

        renderLogs(force = true)

        return {
            renderLogs()
            // Mantiene el toggle sincronizado si algo externo lo cambia.
            autoScrollRow.setChecked(autoScroll)
        }
    }

    private fun avcDecoderName(): String = runCatching {
        val codecList = MediaCodecList(MediaCodecList.ALL_CODECS)
        val decoders = codecList.codecInfos
            .filter { info ->
                !info.isEncoder && info.supportedTypes.any { it.equals("video/avc", ignoreCase = true) }
            }
            .map { it.name }
        if (decoders.isEmpty()) "No disponible" else decoders.joinToString(", ")
    }.getOrDefault("No disponible")

    private fun totalMemoryMb(activity: SettingsActivity): String = runCatching {
        val manager = activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        "${info.totalMem / (1024 * 1024)} MB (libres ${info.availMem / (1024 * 1024)} MB)"
    }.getOrDefault("—")
}
