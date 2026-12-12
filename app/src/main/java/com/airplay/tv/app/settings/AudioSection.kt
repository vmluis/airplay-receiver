package com.airplay.tv.app.settings

import android.widget.LinearLayout
import com.airplay.tv.core.ReceiverStatus
import com.airplay.tv.settings.ReceiverPreferences

/**
 * "Audio" section. Besides on/off and volume it exposes the latency/headroom controls of the
 * local AAC-ELD pipeline:
 *
 *  - AudioTrack buffer size in AAC frames (one frame = 480 samples = 10.88 ms at 44.1 kHz).
 *  - Extra digital boost in dB (0..12) applied on top of the user volume.
 *
 * Both are persisted in [ReceiverPreferences]. Volume and boost are applied **immediately** to the
 * running audio pipeline (the service listens to preference changes); the AudioTrack buffer size
 * is rebuilt when the next audio stream starts (changing it live would drop the buffered audio).
 * Per-stream audio metrics (packets, underruns) are still not published to the app layer, so the
 * status card only reports what it really knows.
 */
internal object AudioSection {

    private val bufferFrameValues = listOf(2, 4, 8, 16)

    fun build(activity: SettingsActivity, ui: SettingsUi, root: LinearLayout): () -> Unit {
        ui.sectionHeader(
            root,
            "Audio",
            "Volumen y boost se aplican al instante; el buffer se reajusta al reconectar el audio.",
        )

        val prefs = activity.prefs
        val refreshers = ArrayList<() -> Unit>()

        val controls = ui.card(root, "CONTROLES")
        ui.toggleRow(
            card = controls,
            title = "Audio habilitado",
            summary = "Se anuncia al emisor y silencia/restaura el audio activo al instante.",
            initial = prefs.audioEnabled,
        ) { enabled ->
            prefs.audioEnabled = enabled
            ui.toast(if (enabled) "Audio habilitado (se anuncia al emisor)" else "Audio deshabilitado")
        }

        val volume = ui.sliderRow(
            card = controls,
            title = "Volumen",
            summary = "Se guarda en las preferencias del receptor.",
            min = 0f,
            max = 1f,
            step = 0.05f,
            initial = prefs.volume,
            defaultValue = 0.8f,
            formatter = { SettingsLabels.percent01(it) },
        ) { value ->
            prefs.volume = value
        }
        refreshers += { volume.setValue(prefs.volume) }

        // ------------------------------------------------- latencia del pipeline
        val bufferCard = ui.card(root, "LATENCIA DEL PIPELINE")
        lateinit var bufferRow: SettingsUi.ChoiceRow
        bufferRow = ui.choiceRow(
            bufferCard,
            "Buffer de audio",
            SettingsLabels.audioBufferLatency(prefs.audioBufferFrames),
            SettingsLabels.audioBufferLabel(prefs.audioBufferFrames),
        ) {
            val choices = bufferFrameValues.map { frames ->
                SettingsUi.Choice(
                    SettingsLabels.audioBufferLabel(frames),
                    "Latencia de buffer ≈ %.0f ms · %s".format(
                        frames * SettingsLabels.AUDIO_FRAME_MS,
                        if (frames <= 4) "menos retardo, más riesgo de cortes" else "más estable frente a cortes",
                    ),
                )
            }
            val index = bufferFrameValues.indexOf(prefs.audioBufferFrames).takeIf { it >= 0 }
                ?: bufferFrameValues.indexOf(ReceiverPreferences.DEFAULT_AUDIO_BUFFER_FRAMES).coerceAtLeast(0)
            ui.showChoiceDialog("Buffer de audio", choices, index) { selected ->
                val frames = bufferFrameValues[selected]
                prefs.audioBufferFrames = frames
                bufferRow.setValue(SettingsLabels.audioBufferLabel(frames))
                bufferRow.setSummary(SettingsLabels.audioBufferLatency(frames))
                ui.toast("Buffer de audio: ${SettingsLabels.audioBufferLabel(frames)}")
            }
        }
        refreshers += {
            bufferRow.setValue(SettingsLabels.audioBufferLabel(prefs.audioBufferFrames))
            bufferRow.setSummary(SettingsLabels.audioBufferLatency(prefs.audioBufferFrames))
        }

        lateinit var boostRow: SettingsUi.SliderRow
        boostRow = ui.sliderRow(
            card = bufferCard,
            title = "Boost de volumen",
            summary = "Ganancia extra sobre el volumen; se limita para evitar clipping.",
            min = 0f,
            max = 12f,
            step = 1f,
            initial = prefs.audioBoostDb,
            defaultValue = 0f,
            formatter = { SettingsLabels.audioBoostDb(it) },
        ) { value ->
            prefs.audioBoostDb = value
        }
        refreshers += { boostRow.setValue(prefs.audioBoostDb) }

        ui.note(
            root,
            "Un frame AAC-ELD son 480 muestras (10,88 ms a 44,1 kHz). Con 2-4 frames el retardo " +
                "baja ~22-44 ms a costa de sufrir cortes si la red oscila; con 16 frames el audio es " +
                "más estable pero llega ~174 ms más tarde. El boost se aplica después del volumen y " +
                "se recorta al máximo digital antes de enviarse al AudioTrack, así que +12 dB no " +
                "garantiza más sonido si el volumen ya está alto.",
        )

        // -------------------------------------------------------------------- estado
        val status = ui.card(root, "ESTADO")
        val pipelineValue = ui.infoRow(status, "Reproducción de audio")
        val senderAudioValue = ui.infoRow(status, "Audio del emisor")
        val bufferStatusValue = ui.infoRow(status, "Buffer configurado")
        val boostStatusValue = ui.infoRow(status, "Boost configurado")
        val outputValue = ui.infoRow(status, "Salida HDMI del receptor", "Volumen del receptor")
        val volumeValue = ui.infoRow(status, "Volumen guardado", "${(prefs.volume * 100).toInt()} %")

        refreshers += {
            val receiver = ReceiverStatus.current
            pipelineValue.text = when {
                receiver.session.mirroring -> "Pipeline AAC-ELD → AudioTrack"
                receiver.session.connected -> "Sesión conectada"
                else -> "En espera"
            }
            senderAudioValue.text = when {
                receiver.session.mirroring && receiver.audioActive -> "Activo"
                receiver.session.mirroring -> "Negociado / sin datos"
                else -> "—"
            }
            bufferStatusValue.text = SettingsLabels.audioBufferLabel(prefs.audioBufferFrames)
            boostStatusValue.text = if (prefs.audioBoostDb <= 0.01f) {
                SettingsLabels.audioBoostDb(prefs.audioBoostDb)
            } else {
                "${SettingsLabels.audioBoostDb(prefs.audioBoostDb)} · ${SettingsLabels.audioBoostGain(prefs.audioBoostDb)}"
            }
            volumeValue.text = "${(prefs.volume * 100).toInt()} %"
        }

        ui.note(
            root,
            "El receptor anuncia el canal AAC-ELD y crea el reproductor local cuando el emisor lo " +
                "negocia en el SETUP. Esta pantalla todavía no recibe métricas del reproductor de " +
                "audio (paquetes, underruns), por eso el estado es genérico y no se inventan cifras.",
        )

        return { refreshers.forEach { it() } }
    }
}
