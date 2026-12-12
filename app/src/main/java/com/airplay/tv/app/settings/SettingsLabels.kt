package com.airplay.tv.app.settings

import com.airplay.tv.imageprocessing.AspectPreset
import com.airplay.tv.imageprocessing.ImageConfig
import com.airplay.tv.imageprocessing.ScaleMode
import kotlin.math.pow

/** Spanish labels shared by the settings screen, the quick overlay and the home screen. */
object SettingsLabels {

    fun scaleMode(mode: ScaleMode): String = when (mode) {
        ScaleMode.ORIGINAL -> "Original"
        ScaleMode.FIT -> "Ajustar (Fit)"
        ScaleMode.FILL -> "Rellenar (Fill)"
        ScaleMode.STRETCH -> "Estirar"
        ScaleMode.CROP -> "Recortar"
        ScaleMode.SMART_FIT -> "Ajuste inteligente"
        ScaleMode.CENTER_CROP -> "Recorte centrado"
        ScaleMode.CUSTOM -> "Personalizado"
        ScaleMode.PAN_SCAN -> "Zoom/Pan (sin bandas)"
    }

    fun scaleModeSummary(mode: ScaleMode): String = when (mode) {
        ScaleMode.ORIGINAL -> "Mantiene el tamaño original del vídeo cuando cabe en pantalla"
        ScaleMode.FIT -> "Muestra todo el fotograma con barras si es necesario"
        ScaleMode.FILL -> "Rellena la pantalla manteniendo la proporción (recorta bordes)"
        ScaleMode.STRETCH -> "Estira el vídeo para ocupar toda la pantalla sin mantener proporción"
        ScaleMode.CROP -> "Recorta la imagen según la relación de aspecto elegida"
        ScaleMode.SMART_FIT -> "Ajusta y rellena solo cuando las barras serían muy grandes"
        ScaleMode.CENTER_CROP -> "Recorte centrado clásico para eliminar barras"
        ScaleMode.CUSTOM -> "Usa la relación de aspecto personalizada"
        ScaleMode.PAN_SCAN -> "Zoom tipo visor: elimina bandas y permite desplazar la imagen"
    }

    fun aspect(preset: AspectPreset): String = when (preset) {
        AspectPreset.ORIGINAL -> "Original"
        AspectPreset.RATIO_4_3 -> "4:3"
        AspectPreset.RATIO_16_9 -> "16:9"
        AspectPreset.RATIO_18_9 -> "18:9"
        AspectPreset.RATIO_19_5_9 -> "19.5:9"
        AspectPreset.RATIO_20_9 -> "20:9"
        AspectPreset.CUSTOM -> "Personalizada"
    }

    fun aspect(config: ImageConfig): String =
        if (config.aspectPreset == AspectPreset.CUSTOM) {
            "Personalizada (%.2f:1)".format(config.customAspect)
        } else {
            aspect(config.aspectPreset)
        }

    fun zoom(config: ImageConfig): String = zoomPercent(config.zoom)

    fun zoomPercent(zoom: Float): String = "%.0f %%".format(zoom * 100f)

    fun percent01(value: Float): String = "%.0f %%".format(value * 100f)

    fun signedPercent(value: Float): String {
        val percent = value * 100f
        return if (percent > 0f) "+%.0f %%".format(percent) else "%.0f %%".format(percent)
    }

    fun factor(value: Float, default: Float): String {
        val percent = (value - default) / 1f * 100f
        return if (percent >= 0f) "+%.0f %%".format(percent) else "%.0f %%".format(percent)
    }

    /** Applies [delta] to [zoom] following the curated [ImageConfig.ZOOM_STEPS] ladder. */
    fun stepZoom(zoom: Float, delta: Int): Float {
        val steps = ImageConfig.ZOOM_STEPS
        val currentIndex = steps.indexOfFirst { kotlin.math.abs(it - zoom) < 0.004f }
        if (currentIndex >= 0) {
            val next = (currentIndex + delta).coerceIn(0, steps.size - 1)
            return steps[next]
        }
        val candidate = if (delta > 0) {
            steps.firstOrNull { it > zoom + 0.004f } ?: ImageConfig.MAX_ZOOM
        } else {
            steps.lastOrNull { it < zoom - 0.004f } ?: ImageConfig.MIN_ZOOM
        }
        return candidate.coerceIn(ImageConfig.MIN_ZOOM, ImageConfig.MAX_ZOOM)
    }

    fun nextScaleMode(mode: ScaleMode): ScaleMode {
        val modes = ScaleMode.entries
        return modes[(modes.indexOf(mode) + 1) % modes.size]
    }

    fun nextAspect(preset: AspectPreset): AspectPreset {
        val presets = AspectPreset.entries
        return presets[(presets.indexOf(preset) + 1) % presets.size]
    }

    fun fps(fps: Double): String = if (fps > 0.0) "%.1f fps".format(fps) else "—"

    fun resolution(width: Int, height: Int): String =
        if (width > 0 && height > 0) "${width}x$height" else "—"

    // ------------------------------------------------------- mirroring negotiation

    /** Resolution announced to AirPlay senders through GET /info. */
    fun mirrorResolution(value: String): String = when (value) {
        "1080p" -> "1080p (Full HD)"
        "720p" -> "720p (HD)"
        "576p" -> "576p (SD)"
        else -> "Automática"
    }

    fun mirrorResolutionSummary(value: String): String = when (value) {
        "1080p" -> "Máxima nitidez; requiere una red Wi-Fi estable"
        "720p" -> "Menos ancho de banda manteniendo buena nitidez"
        "576p" -> "Mínimo ancho de banda, útil con Wi-Fi débil"
        else -> "El emisor decide según la pantalla y la red"
    }

    /** Max FPS announced to AirPlay senders (0 = auto: display refresh rate). */
    fun mirrorMaxFps(value: Int): String = if (value in setOf(30, 50, 60)) "$value fps" else "Automática"

    fun mirrorMaxFpsSummary(value: Int): String = when (value) {
        60 -> "Movimiento más fluido; consume más ancho de banda"
        50 -> "Pensado para pantallas de 50 Hz"
        30 -> "La mitad de datos y menos calor"
        else -> "Usa la frecuencia de la pantalla del receptor"
    }

    /** Latency profile announced/negotiated with the sender. */
    fun latencyProfile(value: String): String = when (value) {
        "ultra" -> "Ultra baja latencia"
        "quality" -> "Alta calidad"
        else -> "Balanceado"
    }

    fun latencyProfileSummary(value: String): String = when (value) {
        "ultra" -> "Prioriza el mínimo retardo (buffers pequeños)"
        "quality" -> "Prioriza estabilidad y nitidez sobre el retardo"
        else -> "Equilibrio entre retardo, calidad y estabilidad"
    }

    // ------------------------------------------------------------------------ audio

    /** One AAC frame of 480 samples at 44.1 kHz lasts 10.88 ms. */
    const val AUDIO_FRAME_MS = 10.88

    /** AudioTrack buffer label in frames plus its equivalent latency. */
    fun audioBufferLabel(frames: Int): String = "%d frames · %.0f ms".format(frames, frames * AUDIO_FRAME_MS)

    fun audioBufferLatency(frames: Int): String = "≈ %.0f ms de latencia de buffer".format(frames * AUDIO_FRAME_MS)

    fun audioBoostDb(db: Float): String = if (db <= 0.01f) "Desactivado" else "+%.0f dB".format(db)

    /** Amplitude gain applied by the boost (linear factor, 1.0 = no boost). */
    fun audioBoostGain(db: Float): String = "%.2fx de ganancia".format(10.0.pow(db / 20.0))

    // -------------------------------------------------------------------- metrics

    fun latencyMs(ms: Double): String = if (ms > 0.0) "%.1f ms".format(ms) else "—"

    fun bitrateMbps(kbps: Long): String =
        if (kbps > 0L) "%.2f Mbps".format(kbps / 1000.0) else "—"

    fun bitrateMbpsShort(kbps: Long): String =
        if (kbps > 0L) "%.1f Mbps".format(kbps / 1000.0) else "—"

    // --------------------------------------------------------------------- fluidity

    fun smoothnessPercent(percent: Double): String = "%.1f %%".format(percent)

    fun frameIntervalMs(ms: Double): String = if (ms > 0.0) "%.1f ms".format(ms) else "—"

    /** Compact one-line metrics used by the quick overlay and the playback HUD (negative = unknown). */
    fun liveMetrics(smoothnessPercent: Double, latencyMs: Double, bitrateKbps: Long, fps: Double): String = buildString {
        append(if (smoothnessPercent >= 0.0) "Smoothness %.0f %%".format(smoothnessPercent) else "Smoothness —")
        append("  ·  Latencia ")
        append(if (latencyMs > 0.0) "%.1f ms".format(latencyMs) else "—")
        append("  ·  ")
        append(if (bitrateKbps > 0L) "%.1f Mbps".format(bitrateKbps / 1000.0) else "—")
        if (fps > 0.0) {
            append("  ·  %.1f fps".format(fps))
        }
    }

    // ------------------------------------------------------------ image orientation

    fun rotation(degrees: Int): String = when (degrees) {
        90 -> "90° (giro a la derecha)"
        180 -> "180° (boca abajo)"
        270 -> "270° (giro a la izquierda)"
        else -> "0° (sin girar)"
    }

    fun cardinalRotation(degrees: Int): String = when (degrees) {
        90 -> "90°"
        180 -> "180°"
        270 -> "270°"
        else -> "0°"
    }

    fun mirror(horizontal: Boolean, vertical: Boolean): String = when {
        horizontal && vertical -> "Espejo H+V"
        horizontal -> "Espejo horizontal"
        vertical -> "Espejo vertical"
        else -> "Sin espejo"
    }
}
