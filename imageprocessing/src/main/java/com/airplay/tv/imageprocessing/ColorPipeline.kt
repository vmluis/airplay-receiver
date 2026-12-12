package com.airplay.tv.imageprocessing

/**
 * Colour adjustments baked into the renderer fragment shader as uniforms.
 * brightness: -1..1 additive, contrast: 0..2 multiplicative around 0.5,
 * saturation: 0..2 luma based saturation. Sharpness is applied as a light
 * unsharp mask via neighbour sampling (0 disables it).
 */
data class ColorPipeline(
    val brightness: Float,
    val contrast: Float,
    val saturation: Float,
    val sharpness: Float,
) {
    fun isIdentity(): Boolean =
        brightness == 0f && contrast == 1f && saturation == 1f && sharpness == 0f

    companion object {
        fun from(config: ImageConfig) = ColorPipeline(
            brightness = config.brightness,
            contrast = config.contrast,
            saturation = config.saturation,
            sharpness = config.sharpness,
        )
        val IDENTITY = ColorPipeline(0f, 1f, 1f, 0f)
    }
}
