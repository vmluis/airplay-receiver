package com.airplay.tv.app.settings

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import android.widget.LinearLayout
import com.airplay.tv.app.playback.PlaybackState
import com.airplay.tv.core.ReceiverStatus

/**
 * "Vídeo" section: quality/latency profile and the mirroring format (resolution + max FPS)
 * announced to AirPlay senders through `GET /info`, plus the real values measured for the
 * current session.
 *
 * The announced format is read by the sender when it connects, so the new values are persisted
 * in [com.airplay.tv.settings.ReceiverPreferences] and only take effect on the next mirroring
 * session; the UI says so explicitly instead of pretending the live stream changed.
 */
internal object VideoSection {

    private val mirrorResolutionValues = listOf("auto", "1080p", "720p", "576p")

    private val mirrorFpsValues = listOf(0, 60, 50, 30)

    private val latencyProfileValues = listOf("ultra", "balanced", "quality")

    fun build(activity: SettingsActivity, ui: SettingsUi, root: LinearLayout): () -> Unit {
        ui.sectionHeader(
            root,
            "Vídeo",
            "Perfil de latencia, resolución y FPS anunciados al emisor, y métricas reales de la sesión.",
        )

        val refreshers = ArrayList<() -> Unit>()
        val prefs = activity.prefs
        val display = currentDisplay(activity)
        val displayWidth = if (display != null) maxOf(display.width, display.height) else 1920
        val displayHeight = if (display != null) minOf(display.width, display.height) else 1080
        val refreshRate = display?.refreshRate?.toDouble() ?: 60.0

        // ------------------------------------------------------- perfil de latencia
        // NOTE: the old "Perfil de calidad" setting was removed (V-12): the AirPlay 1 /info
        // protocol has no field that could convey it and no consumer existed, so the UI no
        // longer pretends it has an effect. The debug-only hook keeps writing the legacy pref.
        val quality = ui.card(root, "CALIDAD DE TRANSMISIÓN")
        lateinit var latencyProfileRow: SettingsUi.ChoiceRow
        latencyProfileRow = ui.choiceRow(
            quality,
            "Perfil de latencia",
            SettingsLabels.latencyProfileSummary(prefs.latencyProfile),
            SettingsLabels.latencyProfile(prefs.latencyProfile),
        ) {
            val choices = latencyProfileValues.map { value ->
                SettingsUi.Choice(SettingsLabels.latencyProfile(value), SettingsLabels.latencyProfileSummary(value))
            }
            val index = latencyProfileValues.indexOf(prefs.latencyProfile).takeIf { it >= 0 } ?: 1
            ui.showChoiceDialog("Perfil de latencia", choices, index) { selected ->
                val value = latencyProfileValues[selected]
                prefs.latencyProfile = value
                latencyProfileRow.setValue(SettingsLabels.latencyProfile(value))
                latencyProfileRow.setSummary(SettingsLabels.latencyProfileSummary(value))
                ui.toast("Perfil de latencia: ${SettingsLabels.latencyProfile(value)}")
            }
        }
        refreshers += {
            latencyProfileRow.setValue(SettingsLabels.latencyProfile(prefs.latencyProfile))
            latencyProfileRow.setSummary(SettingsLabels.latencyProfileSummary(prefs.latencyProfile))
        }

        // -------------------------------------------- formato anunciado al emisor
        val mirroring = ui.card(root, "FORMATO DE MIRRORING")
        lateinit var mirrorResolutionRow: SettingsUi.ChoiceRow
        mirrorResolutionRow = ui.choiceRow(
            mirroring,
            "Resolución de espejo",
            "El dispositivo soporta hasta ${displayWidth}x$displayHeight.",
            SettingsLabels.mirrorResolution(prefs.mirrorResolution),
        ) {
            val choices = mirrorResolutionValues.map { value ->
                SettingsUi.Choice(SettingsLabels.mirrorResolution(value), SettingsLabels.mirrorResolutionSummary(value))
            }
            val index = mirrorResolutionValues.indexOf(prefs.mirrorResolution).takeIf { it >= 0 } ?: 0
            ui.showChoiceDialog("Resolución de espejo", choices, index) { selected ->
                val value = mirrorResolutionValues[selected]
                prefs.mirrorResolution = value
                mirrorResolutionRow.setValue(SettingsLabels.mirrorResolution(value))
                mirrorResolutionRow.setSummary(SettingsLabels.mirrorResolutionSummary(value))
                ui.toast("Resolución anunciada: ${SettingsLabels.mirrorResolution(value)}")
            }
        }

        lateinit var mirrorFpsRow: SettingsUi.ChoiceRow
        mirrorFpsRow = ui.choiceRow(
            mirroring,
            "FPS de espejo",
            "La pantalla del receptor admite %.0f Hz.".format(refreshRate),
            SettingsLabels.mirrorMaxFps(prefs.mirrorMaxFps),
        ) {
            val choices = mirrorFpsValues.map { value ->
                SettingsUi.Choice(SettingsLabels.mirrorMaxFps(value), SettingsLabels.mirrorMaxFpsSummary(value))
            }
            val index = mirrorFpsValues.indexOf(prefs.mirrorMaxFps).takeIf { it >= 0 } ?: 0
            ui.showChoiceDialog("FPS de espejo", choices, index) { selected ->
                val value = mirrorFpsValues[selected]
                prefs.mirrorMaxFps = value
                mirrorFpsRow.setValue(SettingsLabels.mirrorMaxFps(value))
                mirrorFpsRow.setSummary(SettingsLabels.mirrorMaxFpsSummary(value))
                ui.toast("FPS anunciados: ${SettingsLabels.mirrorMaxFps(value)}")
            }
        }

        refreshers += {
            mirrorResolutionRow.setValue(SettingsLabels.mirrorResolution(prefs.mirrorResolution))
            mirrorFpsRow.setValue(SettingsLabels.mirrorMaxFps(prefs.mirrorMaxFps))
        }

        ui.note(
            root,
            "Estas opciones se publican en GET /info: el emisor (macOS/iPhone) las lee al conectar, " +
                "así que el cambio se aplica en la PRÓXIMA sesión de mirroring, no en la que está en curso. " +
                "Bajarlos reduce el ancho de banda y la latencia; subirlos mejora la nitidez.",
        )

        // ---------------------------------------------------------------------- fluidez
        val fluidity = ui.card(root, "FLUIDEZ DE REPRODUCCIÓN")
        val pacingRow = ui.toggleRow(
            card = fluidity,
            title = "Frame pacing (vsync)",
            summary = "Presenta cada frame en el vsync de la pantalla para un movimiento estable.",
            initial = FramePacingStore.current.framePacing,
        ) { enabled ->
            FramePacingStore.setFramePacing(enabled)
            ui.toast(if (enabled) "Frame pacing activado" else "Frame pacing desactivado")
        }

        val matchRateRow = ui.toggleRow(
            card = fluidity,
            title = "Ajustar pantalla al FPS de origen",
            summary = "Pide al TV cambiar a la frecuencia de la fuente (p. ej. 60,000 Hz) para evitar judder.",
            initial = FramePacingStore.current.matchDisplayFrameRate,
        ) { enabled ->
            FramePacingStore.setMatchDisplayFrameRate(enabled)
            ui.toast(
                if (enabled) {
                    "Ajuste de frecuencia activado (puede parpadear al cambiar de modo)"
                } else {
                    "Ajuste de frecuencia desactivado"
                },
            )
        }

        refreshers += {
            pacingRow.setChecked(FramePacingStore.current.framePacing)
            matchRateRow.setChecked(FramePacingStore.current.matchDisplayFrameRate)
        }

        ui.note(
            root,
            "Frame pacing, ajuste de frecuencia y perfil de latencia se aplican AHORA MISMO sin " +
                "reconectar. Resolución y FPS de espejo se aplican en la próxima conexión AirPlay " +
                "(el emisor los lee en /info; no hace falta reiniciar la app). (al " +
                "volver a la pantalla de reproducción o al empezar la siguiente sesión). Desactiva " +
                "frame pacing solo si el TV presenta micro-tirones con vsync; el ajuste de frecuencia " +
                "es útil cuando la fuente no va a la frecuencia nativa del TV.",
        )

        // ------------------------------------------------------------ sesión actual
        val live = ui.card(root, "SESIÓN ACTUAL")
        val resolutionValue = ui.infoRow(live, "Resolución real")
        val decoderFpsValue = ui.infoRow(live, "FPS de decodificación")
        val renderFpsValue = ui.infoRow(live, "FPS de render")
        val latencyValue = ui.infoRow(live, "Latencia de pipeline")
        val bitrateValue = ui.infoRow(live, "Bitrate real")
        val pacingValue = ui.infoRow(live, "Frame pacing aplicado")
        val matchRateValue = ui.infoRow(live, "Ajuste de frecuencia aplicado")
        val sourceValue = ui.infoRow(live, "Origen anunciado por el emisor")

        refreshers += {
            val playback = PlaybackState.current
            val status = ReceiverStatus.current
            val stats = StreamStatsStore.current
            val width = if (playback.width > 0) playback.width else status.session.sourceWidth
            val height = if (playback.height > 0) playback.height else status.session.sourceHeight
            resolutionValue.text = SettingsLabels.resolution(width, height)
            decoderFpsValue.text = SettingsLabels.fps(if (playback.decoderFps > 0) playback.decoderFps else status.fps)
            renderFpsValue.text = SettingsLabels.fps(if (stats.renderFps > 0) stats.renderFps else playback.renderFps)
            latencyValue.text = SettingsLabels.latencyMs(
                if (playback.pipelineLatencyMs > 0) playback.pipelineLatencyMs else stats.latencyMs,
            )
            bitrateValue.text = SettingsLabels.bitrateMbps(
                if (status.bitrateKbps > 0) status.bitrateKbps else playback.bitrateKbps,
            )
            val currentPacing = FramePacingStore.current
            pacingValue.text = if (currentPacing.framePacing) "Activado (vsync)" else "Desactivado"
            matchRateValue.text = if (currentPacing.matchDisplayFrameRate) "Activado (según origen)" else "Desactivado"
            sourceValue.text = if (status.session.sourceWidth > 0) {
                "${status.session.sourceWidth}x${status.session.sourceHeight}"
            } else {
                "—"
            }
        }

        return { refreshers.forEach { it() } }
    }

    private fun currentDisplay(activity: SettingsActivity): Display? = runCatching {
        val manager = activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        manager.getDisplay(Display.DEFAULT_DISPLAY)
    }.getOrNull()
}
