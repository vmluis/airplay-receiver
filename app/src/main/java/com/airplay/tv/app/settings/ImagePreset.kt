package com.airplay.tv.app.settings

import com.airplay.tv.imageprocessing.AspectPreset
import com.airplay.tv.imageprocessing.ImageConfig
import com.airplay.tv.imageprocessing.ScaleMode

/**
 * A named image configuration the user can apply with a single OK press.
 *
 * The list shown by the UI is always [ImagePresets.BUILT_INS] (read only, shipped with the app)
 * followed by the user presets persisted by [ImageSettingsStore]. A preset stores the complete
 * [ImageConfig] (scaling mode, zoom, pan, aspect, orientation and colour processing behaviour).
 */
data class ImagePreset(
    val name: String,
    val config: ImageConfig,
    /** Built-in presets cannot be deleted or renamed; their configuration is defined in code. */
    val builtIn: Boolean = false,
)

/**
 * Built-in presets and the helpers shared by the settings card, the quick overlay, the store and
 * the JSON codec.
 *
 * Built-ins (always available, not persisted):
 *  - [ORIGINAL]: the configuration the app ships with (Ajustar/FIT, 100 %, centred).
 *  - [IPHONE_16_9]: PAN_SCAN at zoom [IPHONE_16_9_ZOOM]. A landscape iPhone mirror is 19.5:9; a
 *    TV is 16:9, so the top/bottom bars disappear at
 *    `(19.5 / 9) / (16 / 9) = 19.5 / 16 = 1.21875`. The mode keeps the sampled window full and
 *    grows the viewport, so at zoom 1 it is pixel-identical to FIT (contract of
 *    `ScaleMode.PAN_SCAN`) and at ~1.22 it fills the screen without bars.
 *  - [IPHONE_16_9_VERTICAL]: a 16:9 video playing inside a portrait iPhone (9:19.5) mirror. The
 *    centre 16:9 band is cropped by the aspect preset and PAN_SCAN fits it to the whole TV; the
 *    user can pan vertically to pick another band (e.g. a Discord screen-share region).
 *  - [FILL_SCREEN]: classic FILL (centre crop that occupies the whole screen).
 */
object ImagePresets {

    /** Built-in: everything as shipped (FIT letterbox, 100 % zoom, centred, no colour work). */
    const val ORIGINAL = "Original"

    /** Built-in: fills a 16:9 TV with an iPhone 19.5:9 mirror, removing the side bars. */
    const val IPHONE_16_9 = "iPhone 16:9"

    /** Built-in: portrait iPhone mirror with a 16:9 video in the centre band. */
    const val IPHONE_16_9_VERTICAL = "iPhone 16:9 (vertical)"

    /** Built-in: centre-crop the image to the whole screen keeping the source aspect ratio. */
    const val FILL_SCREEN = "Llenar pantalla"

    /**
     * Exact multiplicative zoom that turns a 19.5:9 (iPhone) frame into a full 16:9 frame:
     * `(19.5 / 9) / (16 / 9) = 19.5 / 16 = 1.21875`. Rounded to the D-pad zoom step it shows as
     * 122 % in the UI.
     */
    const val IPHONE_16_9_ZOOM = 1.21875f

    /** Suffix appended when the user tries to save a preset with the name of a built-in. */
    const val USER_SUFFIX = " (personalizado)"

    /** Defensive limit so a corrupt/hostile preferences file cannot grow without bound. */
    const val MAX_USER_PRESETS = 30

    /** Longest accepted preset name (in UTF-16 chars, never splitting a surrogate pair). */
    const val MAX_NAME_LENGTH = 48

    /** Position step applied to `positionX`/`positionY` on every arrow press (and key repeat). */
    const val MOVE_STEP = 0.04f

    /** Zoom step applied by the ZOOM interaction mode (UP = +, DOWN = -). */
    const val ZOOM_STEP = 0.05f

    val BUILT_INS: List<ImagePreset> = listOf(
        ImagePreset(name = ORIGINAL, config = ImageConfig.DEFAULT, builtIn = true),
        ImagePreset(
            name = IPHONE_16_9,
            config = ImageConfig.DEFAULT.copy(
                mode = ScaleMode.PAN_SCAN,
                zoom = IPHONE_16_9_ZOOM,
            ),
            builtIn = true,
        ),
        ImagePreset(
            name = IPHONE_16_9_VERTICAL,
            config = ImageConfig.DEFAULT.copy(
                mode = ScaleMode.PAN_SCAN,
                aspectPreset = AspectPreset.RATIO_16_9,
            ),
            builtIn = true,
        ),
        ImagePreset(
            name = FILL_SCREEN,
            config = ImageConfig.DEFAULT.copy(mode = ScaleMode.FILL),
            builtIn = true,
        ),
    )

    private val builtInNamesLowercase: Set<String> = BUILT_INS.map { it.name.lowercase() }.toSet()

    /** True when [name] (case-insensitive, trimmed) is one of the shipped preset names. */
    fun isBuiltInName(name: String): Boolean = name.trim().lowercase() in builtInNamesLowercase

    /**
     * Normalises a user supplied name: trims, collapses inner whitespace runs to one space and
     * caps the length without splitting a surrogate pair (emoji). Blank input returns "".
     */
    fun normalizeName(raw: String): String {
        val collapsed = raw.trim().replace(WHITESPACE, " ")
        if (collapsed.length <= MAX_NAME_LENGTH) return collapsed
        var end = MAX_NAME_LENGTH
        if (collapsed[end - 1].code in HIGH_SURROGATE_RANGE) end--
        return collapsed.substring(0, end).trim()
    }

    /** Two configurations are the same preset target when every field matches exactly. */
    fun isCurrent(preset: ImagePreset, current: ImageConfig): Boolean =
        preset.config.clamped() == current.clamped()

    /** One-line summary used by the settings card and the quick preset dialog. */
    fun summary(config: ImageConfig): String {
        val value = config.clamped()
        return buildString {
            append(SettingsLabels.scaleMode(value.mode))
            append(" · ").append(SettingsLabels.zoomPercent(value.zoom))
            append(" · X ").append(SettingsLabels.signedPercent(value.positionX))
            append(" Y ").append(SettingsLabels.signedPercent(value.positionY))
            if (value.aspectPreset != AspectPreset.ORIGINAL) {
                append(" · ").append(SettingsLabels.aspect(value))
            }
            if (value.rotationDegrees != 0) {
                append(" · ").append(SettingsLabels.cardinalRotation(value.rotationDegrees))
            }
            if (value.flipHorizontal || value.flipVertical) {
                append(" · ").append(SettingsLabels.mirror(value.flipHorizontal, value.flipVertical))
            }
        }
    }

    /** First free "Preset N" name, used as the suggested text of the save dialog. */
    fun suggestedName(existing: List<ImagePreset>): String {
        val taken = existing.map { it.name.lowercase() }.toSet()
        var index = 1
        while ("preset $index" in taken) index++
        return "Preset $index"
    }

    private val WHITESPACE = Regex("\\s+")
    private val HIGH_SURROGATE_RANGE = 0xD800..0xDBFF
}
