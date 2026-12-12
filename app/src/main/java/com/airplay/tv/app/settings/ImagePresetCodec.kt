package com.airplay.tv.app.settings

import com.airplay.tv.imageprocessing.AspectPreset
import com.airplay.tv.imageprocessing.ImageConfig
import com.airplay.tv.imageprocessing.ScaleMode

/**
 * Pure (zero `android.*` dependencies) JSON codec for the user image presets.
 *
 * Why a hand-written codec instead of `org.json`? The store lives behind
 * `SharedPreferences` (Android only), but the persistence format is the part that must be
 * regression-tested on the JVM. Keeping encode/decode free of Android lets
 * `app/src/test` exercise the real serialisation with plain JUnit; `org.json` is a stub in local
 * unit tests and would test nothing.
 *
 * Persisted shape (versioned so a future migration is possible):
 * ```json
 * {"version":1,"presets":[
 *   {"name":"Discord pantalla compartida","builtIn":false,"mode":"PAN_SCAN","zoom":1.21875,
 *    "aspect":"ORIGINAL","customAspect":1.7777778,"positionX":0.0,"positionY":0.0,
 *    "brightness":0.0,"contrast":1.0,"saturation":1.0,"sharpness":0.0,
 *    "rotation":0,"flipHorizontal":false,"flipVertical":false}
 * ]}
 * ```
 * Only user presets are persisted (the built-ins are defined in [ImagePresets]); decoding is
 * defensive: unknown modes/aspects fall back to the [ImageConfig.DEFAULT] value, numbers are
 * clamped, non-finite values are ignored and a corrupt entry is skipped instead of discarding
 * the whole list. A corrupt document returns `null` from [decodeOrNull] so the caller can log it
 * once, while a valid document with no presets returns an empty list.
 */
object ImagePresetCodec {

    const val VERSION = 1

    /** Documents larger than this are treated as corrupt (the real one is < 8 KiB). */
    private const val MAX_DOCUMENT_LENGTH = 512 * 1024

    private const val KEY_VERSION = "version"
    private const val KEY_PRESETS = "presets"
    private const val KEY_NAME = "name"
    private const val KEY_BUILT_IN = "builtIn"
    private const val KEY_MODE = "mode"
    private const val KEY_ZOOM = "zoom"
    private const val KEY_ASPECT = "aspect"
    private const val KEY_CUSTOM_ASPECT = "customAspect"
    private const val KEY_POSITION_X = "positionX"
    private const val KEY_POSITION_Y = "positionY"
    private const val KEY_BRIGHTNESS = "brightness"
    private const val KEY_CONTRAST = "contrast"
    private const val KEY_SATURATION = "saturation"
    private const val KEY_SHARPNESS = "sharpness"
    private const val KEY_ROTATION = "rotation"
    private const val KEY_FLIP_HORIZONTAL = "flipHorizontal"
    private const val KEY_FLIP_VERTICAL = "flipVertical"

    // --------------------------------------------------------------------------- encode

    fun encode(presets: List<ImagePreset>): String = buildString {
        append('{')
        append('"').append(KEY_VERSION).append("\":").append(VERSION)
        append(",\"").append(KEY_PRESETS).append("\":[")
        presets.forEachIndexed { index, preset ->
            if (index > 0) append(',')
            appendPreset(preset)
        }
        append("]}")
    }

    private fun StringBuilder.appendPreset(preset: ImagePreset) {
        val config = safeConfig(preset.config)
        append('{')
        appendQuoted(KEY_NAME)
        append(':')
        // Canonical name: trimming/collapsing here keeps encode->decode idempotent even if a
        // caller hands over a raw name (the store only stores normalised names).
        appendJsonString(ImagePresets.normalizeName(preset.name))
        append(',')
        appendQuoted(KEY_BUILT_IN)
        append(':').append(preset.builtIn)
        append(',')
        appendQuoted(KEY_MODE)
        append(':')
        appendJsonString(config.mode.name)
        append(',')
        appendNumber(KEY_ZOOM, config.zoom.toDouble())
        append(',')
        appendQuoted(KEY_ASPECT)
        append(':')
        appendJsonString(config.aspectPreset.name)
        append(',')
        appendNumber(KEY_CUSTOM_ASPECT, config.customAspect.toDouble())
        append(',')
        appendNumber(KEY_POSITION_X, config.positionX.toDouble())
        append(',')
        appendNumber(KEY_POSITION_Y, config.positionY.toDouble())
        append(',')
        appendNumber(KEY_BRIGHTNESS, config.brightness.toDouble())
        append(',')
        appendNumber(KEY_CONTRAST, config.contrast.toDouble())
        append(',')
        appendNumber(KEY_SATURATION, config.saturation.toDouble())
        append(',')
        appendNumber(KEY_SHARPNESS, config.sharpness.toDouble())
        append(',')
        appendQuoted(KEY_ROTATION)
        append(':').append(config.rotationDegrees)
        append(',')
        appendQuoted(KEY_FLIP_HORIZONTAL)
        append(':').append(config.flipHorizontal)
        append(',')
        appendQuoted(KEY_FLIP_VERTICAL)
        append(':').append(config.flipVertical)
        append('}')
    }

    private fun StringBuilder.appendQuoted(key: String) {
        append('"').append(key).append('"')
    }

    private fun StringBuilder.appendNumber(key: String, value: Double) {
        appendQuoted(key)
        append(':')
        // Doubles coming from Float are always finite here (safeConfig() replaced NaN/Inf).
        append(value)
    }

    /**
     * Writes a JSON string literal: escapes quotes, backslashes, control characters and UTF-16
     * surrogates (a lone surrogate would make the document invalid UTF-8/JSON). Non-ASCII
     * printable characters (accents, CJK, emoji pairs) are kept as-is when valid.
     */
    private fun StringBuilder.appendJsonString(value: String) {
        append('"')
        var index = 0
        while (index < value.length) {
            val char = value[index]
            when {
                char == '"' -> append("\\\"")
                char == '\\' -> append("\\\\")
                char == '\n' -> append("\\n")
                char == '\r' -> append("\\r")
                char == '\t' -> append("\\t")
                char == '\b' -> append("\\b")
                char == '\u000C' -> append("\\f")
                char < ' ' -> appendUnicodeEscape(char)
                char.isHighSurrogate() -> {
                    val next = value.getOrNull(index + 1)
                    if (next != null && next.isLowSurrogate()) {
                        // Valid pair (emoji, rare CJK...): keep it as UTF-16.
                        append(char)
                        append(next)
                        index++
                    } else {
                        appendUnicodeEscape(char)
                    }
                }
                char.isLowSurrogate() -> appendUnicodeEscape(char)
                else -> append(char)
            }
            index++
        }
        append('"')
    }

    private fun StringBuilder.appendUnicodeEscape(char: Char) {
        append("\\u")
        val hex = char.code.toString(16)
        repeat(4 - hex.length) { append('0') }
        append(hex)
    }

    private fun Char.isHighSurrogate(): Boolean = code in 0xD800..0xDBFF
    private fun Char.isLowSurrogate(): Boolean = code in 0xDC00..0xDFFF

    /** Replaces NaN/Infinity (possible after a corrupted config) by the default value. */
    private fun safeConfig(config: ImageConfig): ImageConfig = config.copy(
        zoom = finiteOr(config.zoom, ImageConfig.DEFAULT.zoom),
        customAspect = finiteOr(config.customAspect, ImageConfig.DEFAULT.customAspect),
        positionX = finiteOr(config.positionX, ImageConfig.DEFAULT.positionX),
        positionY = finiteOr(config.positionY, ImageConfig.DEFAULT.positionY),
        brightness = finiteOr(config.brightness, ImageConfig.DEFAULT.brightness),
        contrast = finiteOr(config.contrast, ImageConfig.DEFAULT.contrast),
        saturation = finiteOr(config.saturation, ImageConfig.DEFAULT.saturation),
        sharpness = finiteOr(config.sharpness, ImageConfig.DEFAULT.sharpness),
    ).clamped()

    private fun finiteOr(value: Float, fallback: Float): Float = if (value.isFinite()) value else fallback

    // --------------------------------------------------------------------------- decode

    /** Decodes [raw]; returns an empty list for missing/corrupt documents. */
    fun decode(raw: String?): List<ImagePreset> = decodeOrNull(raw).orEmpty()

    /**
     * Decodes [raw].
     * @return the decoded list (possibly empty) or `null` when the document is missing, blank,
     *   too large or not valid JSON, so the store can log the corruption once.
     */
    fun decodeOrNull(raw: String?): List<ImagePreset>? {
        if (raw == null || raw.isBlank()) return null
        if (raw.length > MAX_DOCUMENT_LENGTH) return null
        val root = try {
            MiniJson.parse(raw)
        } catch (_: RuntimeException) {
            return null
        }
        val rootMap = root as? Map<*, *> ?: return emptyList()
        val entries = rootMap[KEY_PRESETS] as? List<*> ?: return emptyList()
        return entries.mapNotNull { presetFrom(it) }
    }

    private fun presetFrom(entry: Any?): ImagePreset? {
        val map = entry as? Map<*, *> ?: return null
        val name = (map[KEY_NAME] as? String)?.trim().orEmpty()
        if (name.isEmpty()) return null
        val default = ImageConfig.DEFAULT
        val config = default.copy(
            mode = scaleModeOr(map[KEY_MODE] as? String, default.mode),
            zoom = floatField(map, KEY_ZOOM, default.zoom),
            aspectPreset = aspectOr(map[KEY_ASPECT] as? String, default.aspectPreset),
            customAspect = floatField(map, KEY_CUSTOM_ASPECT, default.customAspect),
            positionX = floatField(map, KEY_POSITION_X, default.positionX),
            positionY = floatField(map, KEY_POSITION_Y, default.positionY),
            brightness = floatField(map, KEY_BRIGHTNESS, default.brightness),
            contrast = floatField(map, KEY_CONTRAST, default.contrast),
            saturation = floatField(map, KEY_SATURATION, default.saturation),
            sharpness = floatField(map, KEY_SHARPNESS, default.sharpness),
            rotationDegrees = floatField(map, KEY_ROTATION, default.rotationDegrees.toFloat()).toInt(),
            flipHorizontal = map[KEY_FLIP_HORIZONTAL] as? Boolean ?: default.flipHorizontal,
            flipVertical = map[KEY_FLIP_VERTICAL] as? Boolean ?: default.flipVertical,
        ).clamped()
        return ImagePreset(
            name = ImagePresets.normalizeName(name),
            config = config,
            builtIn = map[KEY_BUILT_IN] as? Boolean ?: false,
        )
    }

    private fun floatField(map: Map<*, *>, key: String, fallback: Float): Float {
        val raw = (map[key] as? Number)?.toDouble() ?: return fallback
        if (!raw.isFinite()) return fallback
        val value = raw.toFloat()
        return if (value.isFinite()) value else fallback
    }

    private fun scaleModeOr(name: String?, fallback: ScaleMode): ScaleMode =
        ScaleMode.entries.firstOrNull { it.name == name } ?: fallback

    private fun aspectOr(name: String?, fallback: AspectPreset): AspectPreset =
        AspectPreset.entries.firstOrNull { it.name == name } ?: fallback

    // ------------------------------------------------------------------------ mini JSON

    /**
     * Minimal but strict JSON reader for the fixed preset schema (objects, arrays, strings with
     * the standard escapes, numbers, booleans and null). It bounds the nesting depth so a
     * corrupted file cannot overflow the stack.
     */
    private object MiniJson {

        private const val MAX_DEPTH = 32

        fun parse(text: String): Any? {
            val parser = Parser(text)
            val value = parser.parseValue()
            parser.skipWhitespace()
            parser.requireEnd()
            return value
        }

        private class Parser(private val text: String) {
            private var index = 0
            private var depth = 0

            fun skipWhitespace() {
                while (index < text.length && text[index].isJsonWhitespace()) index++
            }

            fun requireEnd() {
                if (index < text.length) throw IllegalArgumentException("Trailing content at $index")
            }

            fun parseValue(): Any? {
                skipWhitespace()
                if (index >= text.length) throw IllegalArgumentException("Unexpected end of JSON")
                return when (val char = text[index]) {
                    '{' -> parseObject()
                    '[' -> parseArray()
                    '"' -> parseString()
                    't' -> parseKeyword("true", true)
                    'f' -> parseKeyword("false", false)
                    'n' -> parseKeyword("null", null)
                    else -> if (char == '-' || char in '0'..'9') parseNumber()
                    else throw IllegalArgumentException("Unexpected '$char' at $index")
                }
            }

            private fun parseObject(): Map<String, Any?> {
                enter()
                expect('{')
                val result = LinkedHashMap<String, Any?>()
                skipWhitespace()
                if (peek() == '}') {
                    index++
                    depth--
                    return result
                }
                while (true) {
                    skipWhitespace()
                    val key = parseString()
                    skipWhitespace()
                    expect(':')
                    result[key] = parseValue()
                    skipWhitespace()
                    when (peek()) {
                        ',' -> index++
                        '}' -> {
                            index++
                            depth--
                            return result
                        }
                        else -> throw IllegalArgumentException("Expected ',' or '}' at $index")
                    }
                }
            }

            private fun parseArray(): List<Any?> {
                enter()
                expect('[')
                val result = ArrayList<Any?>()
                skipWhitespace()
                if (peek() == ']') {
                    index++
                    depth--
                    return result
                }
                while (true) {
                    result.add(parseValue())
                    skipWhitespace()
                    when (peek()) {
                        ',' -> index++
                        ']' -> {
                            index++
                            depth--
                            return result
                        }
                        else -> throw IllegalArgumentException("Expected ',' or ']' at $index")
                    }
                }
            }

            private fun parseString(): String {
                expect('"')
                val builder = StringBuilder()
                while (true) {
                    if (index >= text.length) throw IllegalArgumentException("Unterminated string")
                    when (val char = text[index++]) {
                        '"' -> return builder.toString()
                        '\\' -> {
                            if (index >= text.length) throw IllegalArgumentException("Unterminated escape")
                            when (val escaped = text[index++]) {
                                '"' -> builder.append('"')
                                '\\' -> builder.append('\\')
                                '/' -> builder.append('/')
                                'b' -> builder.append('\b')
                                'f' -> builder.append('\u000C')
                                'n' -> builder.append('\n')
                                'r' -> builder.append('\r')
                                't' -> builder.append('\t')
                                'u' -> {
                                    if (index + 4 > text.length) {
                                        throw IllegalArgumentException("Invalid \\u escape at $index")
                                    }
                                    val hex = text.substring(index, index + 4)
                                    val code = hex.toIntOrNull(16)
                                        ?: throw IllegalArgumentException("Invalid \\u escape '$hex'")
                                    builder.append(code.toChar())
                                    index += 4
                                }
                                else -> throw IllegalArgumentException("Invalid escape '\\$escaped'")
                            }
                        }
                        else -> {
                            if (char < ' ') throw IllegalArgumentException("Control character in string")
                            builder.append(char)
                        }
                    }
                }
            }

            private fun parseNumber(): Double {
                val start = index
                if (peek() == '-') index++
                while (index < text.length && text[index] in '0'..'9') index++
                if (index < text.length && text[index] == '.') {
                    index++
                    while (index < text.length && text[index] in '0'..'9') index++
                }
                if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
                    index++
                    if (index < text.length && (text[index] == '+' || text[index] == '-')) index++
                    while (index < text.length && text[index] in '0'..'9') index++
                }
                val token = text.substring(start, index)
                return token.toDoubleOrNull() ?: throw IllegalArgumentException("Invalid number '$token'")
            }

            private fun parseKeyword(keyword: String, value: Any?): Any? {
                if (!text.startsWith(keyword, index)) {
                    throw IllegalArgumentException("Expected '$keyword' at $index")
                }
                index += keyword.length
                return value
            }

            private fun enter() {
                depth++
                if (depth > MAX_DEPTH) throw IllegalArgumentException("JSON too deeply nested")
            }

            /** Returns '\u0000' at the end of the document; callers already checked bounds. */
            private fun peek(): Char = if (index < text.length) text[index] else '\u0000'

            private fun expect(char: Char) {
                if (peek() != char) throw IllegalArgumentException("Expected '$char' at $index")
                index++
            }

            private fun Char.isJsonWhitespace(): Boolean =
                this == ' ' || this == '\n' || this == '\r' || this == '\t'
        }
    }
}
