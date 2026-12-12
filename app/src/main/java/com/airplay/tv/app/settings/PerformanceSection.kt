package com.airplay.tv.app.settings

import android.widget.LinearLayout
import com.airplay.tv.app.playback.PlaybackState
import com.airplay.tv.core.ReceiverStatus

/**
 * "Rendimiento" section: live decoder/renderer counters, end-to-end pipeline latency, stream
 * throughput and frame-pacing fluidity (smoothness, jitter, late frames).
 *
 * Data sources: decoder FPS/frames (`PlaybackState`), render FPS/frames, real SurfaceTexture
 * latency and the frame-pacing counters (`RendererStats` → [StreamStatsStore]) and the received
 * bitrate published by the protocol layer in `ReceiverStatus.bitrateKbps`. Unknown values are
 * rendered as "—" instead of being invented.
 */
internal object PerformanceSection {

    fun build(activity: SettingsActivity, ui: SettingsUi, root: LinearLayout): () -> Unit {
        ui.sectionHeader(
            root,
            "Rendimiento",
            "Latencia real del pipeline, fluidez (frame pacing), bitrate, FPS y frames del decodificador y del renderer OpenGL.",
        )

        val refreshers = ArrayList<() -> Unit>()

        val live = ui.card(root, "SESIÓN EN VIVO")
        val latencyValue = ui.infoRow(live, "Latencia de pipeline (decoder → pantalla)")
        val bitrateValue = ui.infoRow(live, "Bitrate real del stream")
        val renderFpsValue = ui.infoRow(live, "FPS de render")
        val decoderFpsValue = ui.infoRow(live, "FPS de decodificación")
        val resolutionValue = ui.infoRow(live, "Resolución de origen")
        val decodedValue = ui.infoRow(live, "Frames decodificados")
        val droppedValue = ui.infoRow(live, "Frames descartados")
        val renderedValue = ui.infoRow(live, "Frames presentados")
        val frameIntervalValue = ui.infoRow(live, "Intervalo entre frames")

        val fluidity = ui.card(root, "FLUIDEZ (FRAME PACING)")
        val smoothnessValue = ui.infoRow(fluidity, "Fluidez (smoothness)")
        val jitterValue = ui.infoRow(fluidity, "Jitter entre frames")
        val lateFramesValue = ui.infoRow(fluidity, "Frames tardíos")
        val expectedIntervalValue = ui.infoRow(fluidity, "Intervalo esperado")
        val pacingStateValue = ui.infoRow(fluidity, "Frame pacing")
        val matchRateStateValue = ui.infoRow(fluidity, "Ajuste de pantalla al FPS de origen")

        val stateCard = ui.card(root, "ESTADO DEL PIPELINE")
        val stateValue = ui.infoRow(stateCard, "Estado")
        val sourceValue = ui.infoRow(stateCard, "Origen anunciado por el emisor")
        val qualityValue = ui.infoRow(stateCard, "Perfil de latencia configurado")
        val mirrorFormatValue = ui.infoRow(stateCard, "Formato anunciado al emisor")

        val renderer = ui.card(root, "CONFIGURACIÓN DE IMAGEN APLICADA")
        val modeValue = ui.infoRow(renderer, "Modo de imagen")
        val orientationValue = ui.infoRow(renderer, "Orientación")
        val zoomValue = ui.infoRow(renderer, "Zoom")
        val aspectValue = ui.infoRow(renderer, "Relación de aspecto")
        val colorValue = ui.infoRow(renderer, "Color (brillo / contraste / saturación)")

        refreshers += {
            StreamStatsStore.refresh()
            val stats = StreamStatsStore.current
            val playback = PlaybackState.current
            val receiver = ReceiverStatus.current
            val prefs = activity.prefs
            val width = if (stats.sourceWidth > 0) stats.sourceWidth else playback.width
            val height = if (stats.sourceHeight > 0) stats.sourceHeight else playback.height

            latencyValue.text = SettingsLabels.latencyMs(
                if (stats.latencyMs > 0) stats.latencyMs else playback.pipelineLatencyMs,
            )
            bitrateValue.text = SettingsLabels.bitrateMbps(
                if (stats.bitrateKbps > 0) stats.bitrateKbps else playback.bitrateKbps,
            )
            renderFpsValue.text = SettingsLabels.fps(if (stats.renderFps > 0) stats.renderFps else playback.renderFps)
            decoderFpsValue.text = SettingsLabels.fps(
                if (stats.decoderFps > 0) stats.decoderFps else playback.decoderFps,
            )
            resolutionValue.text = SettingsLabels.resolution(width, height)
            decodedValue.text = stats.decodedFrames.toString()
            droppedValue.text = stats.droppedFrames.toString()
            renderedValue.text = stats.renderedFrames.toString()
            frameIntervalValue.text = if (stats.lastFrameIntervalMs > 0.0) {
                "%.1f ms".format(stats.lastFrameIntervalMs)
            } else {
                "—"
            }

            // Fluidez: el renderer solo publica estos contadores cuando empieza a medir una
            // ventana completa; con expectedFrameIntervalMs == 0 se muestra "—".
            val hasFluidity = stats.active && stats.expectedFrameIntervalMs > 0.0
            smoothnessValue.text = if (hasFluidity) SettingsLabels.smoothnessPercent(stats.smoothnessPercent) else "—"
            jitterValue.text = if (hasFluidity) "%.2f ms".format(stats.frameIntervalJitterMs) else "—"
            lateFramesValue.text = if (hasFluidity) stats.lateFrames.toString() else "—"
            expectedIntervalValue.text = if (hasFluidity) SettingsLabels.frameIntervalMs(stats.expectedFrameIntervalMs) else "—"
            val displaySettings = FramePacingStore.current
            pacingStateValue.text = if (displaySettings.framePacing) "Activado (vsync)" else "Desactivado"
            matchRateStateValue.text = if (displaySettings.matchDisplayFrameRate) "Activado" else "Desactivado"

            stateValue.text = when {
                playback.active -> "Reproduciendo"
                receiver.session.mirroring -> "Conectado sin vídeo"
                receiver.serviceRunning -> "En espera"
                else -> "Detenido"
            }
            sourceValue.text = if (receiver.session.sourceWidth > 0) {
                "${receiver.session.sourceWidth}x${receiver.session.sourceHeight}"
            } else {
                "—"
            }
            qualityValue.text = SettingsLabels.latencyProfile(prefs.latencyProfile)
            mirrorFormatValue.text = "${SettingsLabels.mirrorResolution(prefs.mirrorResolution)} · " +
                SettingsLabels.mirrorMaxFps(prefs.mirrorMaxFps)

            val image = ImageSettingsStore.current
            modeValue.text = SettingsLabels.scaleMode(image.mode)
            orientationValue.text = "${SettingsLabels.cardinalRotation(image.rotationDegrees)} · " +
                SettingsLabels.mirror(image.flipHorizontal, image.flipVertical)
            zoomValue.text = SettingsLabels.zoom(image)
            aspectValue.text = SettingsLabels.aspect(image)
            colorValue.text = "%+.0f / %.2fx / %.2fx".format(
                image.brightness * 100f,
                image.contrast,
                image.saturation,
            )
        }

        val shortcuts = ui.card(root, "ATAJOS")
        ui.actionRow(shortcuts, "Ajustes de imagen", "Abre la sección de escalado, zoom y color.") {
            activity.jumpToSection(SettingsActivity.Section.IMAGE)
        }
        ui.actionRow(shortcuts, "Abrir diagnóstico", "Log interno, dispositivo y decodificador H.264.") {
            activity.jumpToSection(SettingsActivity.Section.DIAGNOSTICS)
        }

        ui.note(
            root,
            "La latencia es la diferencia real entre la marca de tiempo del frame en el " +
                "SurfaceTexture (la que fija el decodificador al presentarlo) y el momento en que el " +
                "renderer lo pinta en pantalla, promediada en ventanas de un segundo. El bitrate lo " +
                "mide el receptor de protocolo sobre el TCP de vídeo. \"Frames descartados\" incluye " +
                "los descartes del decodificador y del renderer. " +
                "\n\nFluidez: smoothness = 100 × (1 − frames tardíos / frames presentados); un frame " +
                "es \"tardío\" cuando su intervalo supera 1,5× el intervalo esperado. El jitter es la " +
                "desviación de los intervalos presentados en la ventana de 1 s. Con frame pacing " +
                "activado el renderer presenta en vsync; sin él dibuja en cuanto llega el frame.",
        )

        return { refreshers.forEach { it() } }
    }
}
