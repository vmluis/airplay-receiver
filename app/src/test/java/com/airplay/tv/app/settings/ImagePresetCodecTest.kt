package com.airplay.tv.app.settings

import com.airplay.tv.imageprocessing.AspectPreset
import com.airplay.tv.imageprocessing.ImageConfig
import com.airplay.tv.imageprocessing.ScaleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM regression tests for the preset persistence format.
 *
 * The codec is deliberately free of `android.*` imports, so these tests exercise the real JSON
 * that [ImageSettingsStore] writes to `SharedPreferences` instead of an `org.json` stub.
 */
class ImagePresetCodecTest {

    private fun richPreset(name: String = "Discord pantalla compartida"): ImagePreset = ImagePreset(
        name = name,
        config = ImageConfig.DEFAULT.copy(
            mode = ScaleMode.PAN_SCAN,
            zoom = 1.21875f,
            aspectPreset = AspectPreset.RATIO_16_9,
            positionX = -0.32f,
            positionY = 0.08f,
            brightness = 0.1f,
            contrast = 1.1f,
            saturation = 0.9f,
            sharpness = 0.5f,
            rotationDegrees = 90,
            flipHorizontal = true,
            flipVertical = false,
        ),
    )

    @Test
    fun emptyDocumentRoundTrips() {
        val encoded = ImagePresetCodec.encode(emptyList())

        assertEquals("""{"version":1,"presets":[]}""", encoded)
        assertEquals(emptyList<ImagePreset>(), ImagePresetCodec.decode(encoded))
        assertEquals(emptyList<ImagePreset>(), ImagePresetCodec.decodeOrNull(encoded))
    }

    @Test
    fun presetsRoundTripExactly() {
        val presets = listOf(
            richPreset(),
            ImagePreset("Llenar pantalla", ImageConfig.DEFAULT.copy(mode = ScaleMode.FILL)),
            ImagePreset(
                "Cine 21:9",
                ImageConfig.DEFAULT.copy(
                    aspectPreset = AspectPreset.CUSTOM,
                    customAspect = 2.35f,
                    zoom = 1.5f,
                ),
            ),
        )

        val decoded = ImagePresetCodec.decode(ImagePresetCodec.encode(presets))

        assertEquals(presets, decoded)
    }

    @Test
    fun builtInFlagRoundTrips() {
        val presets = listOf(
            ImagePreset("Original", ImageConfig.DEFAULT, builtIn = true),
            ImagePreset("Mío", ImageConfig.DEFAULT, builtIn = false),
        )

        val decoded = ImagePresetCodec.decode(ImagePresetCodec.encode(presets))

        assertEquals(listOf(true, false), decoded.map { it.builtIn })
    }

    @Test
    fun namesWithQuotesBackslashesAndControlCharactersRoundTrip() {
        val names = listOf(
            "iPhone 16:9",
            "Discord \"pantalla\" compartida",
            "barra\\invertida",
            "línea\nnueva y\ttabulador",
            "emoji 🎬📺",
            "日本語",
        )
        val presets = names.mapIndexed { index, name ->
            richPreset(name).copy(config = ImageConfig.DEFAULT.copy(zoom = 1f + index * 0.1f))
        }

        val decoded = ImagePresetCodec.decode(ImagePresetCodec.encode(presets))

        // The codec canonicalises names (trim + collapse whitespace) on both ends, so control
        // characters inside a name are stored as a single space.
        assertEquals(presets.map { it.copy(name = ImagePresets.normalizeName(it.name)) }, decoded)
    }

    @Test
    fun decodeNormalisesStoredNames() {
        val json = """{"version":1,"presets":[{"name":"   Mi    preset   ","zoom":1.2}]}"""

        val decoded = ImagePresetCodec.decode(json)

        assertEquals(listOf("Mi preset"), decoded.map { it.name })
    }

    @Test
    fun corruptDocumentsAreRejectedByDecodeOrNull() {
        assertNull(ImagePresetCodec.decodeOrNull("{"))
        assertNull(ImagePresetCodec.decodeOrNull("no es json"))
        assertNull(ImagePresetCodec.decodeOrNull("""{"version":1,"presets":[]"""))
        assertNull(ImagePresetCodec.decodeOrNull("""{"version":1,"presets":[]} trailing"""))
        // A corrupt document never crashes the caller: decode() degrades to an empty list.
        assertTrue(ImagePresetCodec.decode("no es json").isEmpty())
        assertTrue(ImagePresetCodec.decode("{\"presets\":42}").isEmpty())
    }

    @Test
    fun missingDocumentReturnsEmptyList() {
        assertTrue(ImagePresetCodec.decode(null).isEmpty())
        assertTrue(ImagePresetCodec.decode("   ").isEmpty())
        assertNull(ImagePresetCodec.decodeOrNull(null))
    }

    @Test
    fun unknownModeAndAspectFallBackToDefaults() {
        val json = """{"version":1,"presets":[{"name":"x","mode":"MODO_INVENTADO","aspect":"NO_EXISTE","zoom":1.5}]}"""

        val preset = ImagePresetCodec.decode(json).single()

        assertEquals(ScaleMode.FIT, preset.config.mode)
        assertEquals(AspectPreset.ORIGINAL, preset.config.aspectPreset)
        assertEquals(1.5f, preset.config.zoom, 0f)
    }

    @Test
    fun outOfRangeNumbersAreClamped() {
        val json = """{"version":1,"presets":[{"name":"x","zoom":9.0,"positionX":-5,"positionY":5,"contrast":-2,"brightness":2}]}"""

        val config = ImagePresetCodec.decode(json).single().config

        assertEquals(ImageConfig.MAX_ZOOM, config.zoom, 0f)
        assertEquals(-1f, config.positionX, 0f)
        assertEquals(1f, config.positionY, 0f)
        assertEquals(0f, config.contrast, 0f)
        assertEquals(1f, config.brightness, 0f)
    }

    @Test
    fun nonFiniteNumbersFallBackToDefaults() {
        val json = """{"version":1,"presets":[{"name":"x","zoom":1e999,"positionX":-1e999}]}"""

        val config = ImagePresetCodec.decode(json).single().config

        assertEquals(ImageConfig.DEFAULT.zoom, config.zoom, 0f)
        assertEquals(ImageConfig.DEFAULT.positionX, config.positionX, 0f)
    }

    @Test
    fun invalidEntriesAreSkippedButValidOnesKept() {
        val json = """{"version":1,"presets":[
            {"name":"","zoom":1.2},
            {"zoom":1.2},
            "ruido",
            {"name":"Bueno","mode":"PAN_SCAN","zoom":1.21875}
        ]}"""

        val decoded = ImagePresetCodec.decode(json)

        assertEquals(1, decoded.size)
        assertEquals("Bueno", decoded.single().name)
        assertEquals(ScaleMode.PAN_SCAN, decoded.single().config.mode)
    }

    @Test
    fun rotationIsSnappedToQuarterTurns() {
        val json = """{"version":1,"presets":[
            {"name":"-90","rotation":-90},
            {"name":"450","rotation":450},
            {"name":"45","rotation":45}
        ]}"""

        val decoded = ImagePresetCodec.decode(json)

        assertEquals(listOf(270, 90, 90), decoded.map { it.config.rotationDegrees })
    }

    @Test
    fun deeplyNestedDocumentIsRejectedInsteadOfOverflowingTheStack() {
        val deeplyNested = buildString {
            append("""{"version":1,"presets":""")
            repeat(200) { append('[') }
            repeat(200) { append(']') }
            append('}')
        }

        assertNull(ImagePresetCodec.decodeOrNull(deeplyNested))
    }

    @Test
    fun encodedDocumentIsPlainJsonWithVersion() {
        val encoded = ImagePresetCodec.encode(listOf(richPreset()))

        assertTrue(encoded.startsWith("{\"version\":1,\"presets\":["))
        assertTrue(encoded.contains("\"mode\":\"PAN_SCAN\""))
        assertTrue(encoded.contains("\"zoom\":1.21875"))
        assertFalse(encoded.contains("NaN"))
        assertFalse(encoded.contains("Infinity"))
    }
}
