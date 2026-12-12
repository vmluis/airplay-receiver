package com.airplay.tv.imageprocessing

/** Scaling modes exposed in the "Imagen" settings screen. */
enum class ScaleMode {
    ORIGINAL,       // original pixel size when possible, otherwise fit
    FIT,            // letterbox: whole frame visible
    FILL,           // crop to fill the screen (keeps source aspect ratio)
    STRETCH,        // ignore aspect ratio, fill the screen
    CROP,           // center crop after applying the selected aspect ratio
    SMART_FIT,      // fit, but fill when letterbox bars would be too large
    CENTER_CROP,    // classic center crop
    CUSTOM,         // user selected aspect ratio
    PAN_SCAN,       // photo-viewer zoom/pan: the viewport grows with zoom and bars disappear
}

/** Aspect ratio presets. */
enum class AspectPreset(val label: String, val ratio: Float?) {
    ORIGINAL("Original", null),
    RATIO_4_3("4:3", 4f / 3f),
    RATIO_16_9("16:9", 16f / 9f),
    RATIO_18_9("18:9", 18f / 9f),
    RATIO_19_5_9("19.5:9", 19.5f / 9f),
    RATIO_20_9("20:9", 20f / 9f),
    CUSTOM("Personalizada", null),
}

/**
 * Real time image processing configuration. Every field is safe to change while mirroring;
 * the renderer picks the new values on the next rendered frame.
 *
 * [rotationDegrees] and the mirror flags are applied around the image geometry (aspect, zoom and
 * pan keep working on the rotated frame), so the default values (`0`, `false`, `false`) reproduce
 * the original behaviour bit for bit.
 */
data class ImageConfig(
    val mode: ScaleMode = ScaleMode.FIT,
    val zoom: Float = 1.0f,
    val aspectPreset: AspectPreset = AspectPreset.ORIGINAL,
    val customAspect: Float = 16f / 9f,
    val positionX: Float = 0f,
    val positionY: Float = 0f,
    val brightness: Float = 0f,
    val contrast: Float = 1f,
    val saturation: Float = 1f,
    val sharpness: Float = 0f,
    /** Extra clockwise rotation on top of the decoder orientation: 0, 90, 180 or 270 degrees. */
    val rotationDegrees: Int = 0,
    /** Mirror the displayed (already rotated) image horizontally (left ↔ right). */
    val flipHorizontal: Boolean = false,
    /** Mirror the displayed (already rotated) image vertically (top ↔ bottom). */
    val flipVertical: Boolean = false,
) {
    fun aspectRatio(): Float? = when (aspectPreset) {
        AspectPreset.ORIGINAL -> null
        AspectPreset.CUSTOM -> customAspect.coerceIn(0.5f, 4f)
        else -> aspectPreset.ratio
    }

    /** True when the image is shown without any extra rotation or mirroring. */
    fun isOrientationIdentity(): Boolean =
        normalizeRotation(rotationDegrees) == 0 && !flipHorizontal && !flipVertical

    /** True when the displayed (rotated) image has its width and height swapped. */
    fun swapsOrientationAxes(): Boolean {
        val rotation = normalizeRotation(rotationDegrees)
        return rotation == 90 || rotation == 270
    }

    fun clamped(): ImageConfig = copy(
        zoom = zoom.coerceIn(MIN_ZOOM, MAX_ZOOM),
        brightness = brightness.coerceIn(-1f, 1f),
        contrast = contrast.coerceIn(0f, 2f),
        saturation = saturation.coerceIn(0f, 2f),
        sharpness = sharpness.coerceIn(0f, 2f),
        positionX = positionX.coerceIn(-1f, 1f),
        positionY = positionY.coerceIn(-1f, 1f),
        rotationDegrees = normalizeRotation(rotationDegrees),
    )

    companion object {
        const val MIN_ZOOM = 1.0f
        const val MAX_ZOOM = 3.0f
        val ZOOM_STEPS = listOf(1.0f, 1.05f, 1.10f, 1.15f, 1.20f, 1.25f, 1.50f, 1.75f, 2.00f)

        /** Quarter turns accepted by [rotationDegrees], in clockwise degrees. */
        val ROTATION_STEPS = listOf(0, 90, 180, 270)

        /** Unsigned sharpness presets (0 disables the unsharp pass entirely). */
        val SHARPNESS_STEPS = listOf(0.0f, 0.25f, 0.5f, 0.75f, 1.0f, 1.5f, 2.0f)

        /**
         * Normalizes any angle to the closest quarter turn in `0..270`, measured clockwise.
         * Positive and negative values are accepted (`-90` becomes `270`, `450` becomes `90`), so
         * a stored/prefilled value can never leave the renderer with an unsupported angle.
         */
        fun normalizeRotation(degrees: Int): Int {
            val normalized = ((degrees % 360) + 360) % 360
            val snapped = ((normalized + 45) / 90) * 90
            return if (snapped == 360) 0 else snapped
        }

        val DEFAULT = ImageConfig()
    }
}
