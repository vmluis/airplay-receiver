package com.airplay.tv.app.settings

import com.airplay.tv.imageprocessing.AspectPreset
import com.airplay.tv.imageprocessing.ImageConfig
import com.airplay.tv.imageprocessing.ScaleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the pure preset list logic used by [ImageSettingsStore]: built-ins, save/update,
 * delete, rename and the apply (resolve configuration) semantics, including a JSON round trip so
 * "applyPreset applies the expected config" is covered without Android.
 */
class PresetRegistryTest {

    private val panScanConfig = ImageConfig.DEFAULT.copy(
        mode = ScaleMode.PAN_SCAN,
        zoom = 1.3f,
        positionX = 0.2f,
        positionY = -0.12f,
    )

    @Test
    fun builtInsAreAlwaysPresentInDisplayOrder() {
        val registry = PresetRegistry()

        assertEquals(
            ImagePresets.BUILT_INS.map { it.name },
            registry.all().map { it.name },
        )
        assertTrue(registry.all().all { it.builtIn })
        assertTrue(registry.user().isEmpty())
    }

    @Test
    fun iphonePresetIsPanScanWithTheExactZoomThatRemovesTheBars() {
        val preset = PresetRegistry().find(ImagePresets.IPHONE_16_9)

        assertNotNull(preset)
        requireNotNull(preset)
        assertEquals(ScaleMode.PAN_SCAN, preset.config.mode)
        assertEquals(ImagePresets.IPHONE_16_9_ZOOM, preset.config.zoom, 0.00001f)
        assertEquals(AspectPreset.ORIGINAL, preset.config.aspectPreset)
        assertEquals(0f, preset.config.positionX, 0f)
        assertEquals(0f, preset.config.positionY, 0f)
        // The preset zoom must equal the fill ratio of a 19.5:9 source on a 16:9 screen:
        // (2340/1080) / (1920/1080) = 1.21875.
        assertEquals(1.21875f, (2340f / 1080f) / (1920f / 1080f), 0.00001f)
        assertEquals(1.21875f, preset.config.zoom, 0.00001f)
    }

    @Test
    fun otherBuiltInsKeepTheShippedConfiguration() {
        val registry = PresetRegistry()

        assertEquals(ImageConfig.DEFAULT, registry.find(ImagePresets.ORIGINAL)?.config)
        assertEquals(ScaleMode.FILL, registry.find(ImagePresets.FILL_SCREEN)?.config?.mode)
    }

    @Test
    fun saveCreatesAUserPresetThatResolvesToTheStoredConfig() {
        val registry = PresetRegistry()

        val saved = registry.save("Discord pantalla compartida", panScanConfig)

        assertNotNull(saved)
        requireNotNull(saved)
        assertFalse(saved.builtIn)
        assertEquals(ImagePresets.BUILT_INS.size + 1, registry.all().size)
        val resolved = registry.find("Discord pantalla compartida")
        assertNotNull(resolved)
        assertEquals(panScanConfig.clamped(), resolved?.config)
    }

    @Test
    fun applySemanticsSurviveAFullJsonRoundTrip() {
        val registry = PresetRegistry()
        registry.save("Discord pantalla compartida", panScanConfig)
        registry.save("iPhone 16:9", ImageConfig.DEFAULT)

        // Exactly what ImageSettingsStore persists and reloads after a reboot.
        val restored = PresetRegistry(
            ImagePresetCodec.decode(ImagePresetCodec.encode(registry.user())),
        )

        val discord = restored.find("Discord pantalla compartida")
        assertNotNull(discord)
        assertEquals(panScanConfig.clamped(), discord?.config)
        // Saving with a built-in name created a suffixed user preset, not a shadow copy.
        assertEquals("iPhone 16:9 (personalizado)", restored.user().last().name)
        assertEquals(ScaleMode.PAN_SCAN, restored.find(ImagePresets.IPHONE_16_9)?.config?.mode)
    }

    @Test
    fun savingAnExistingUserNameUpdatesItInPlace() {
        val registry = PresetRegistry()
        registry.save("Mi preset", ImageConfig.DEFAULT.copy(zoom = 1.1f))

        val updated = registry.save("mi PRESET", ImageConfig.DEFAULT.copy(zoom = 2.0f))

        assertNotNull(updated)
        assertEquals(1, registry.user().size)
        assertEquals("mi PRESET", updated?.name)
        assertEquals(2.0f, registry.find("Mi preset")?.config?.zoom ?: 0f, 0f)
    }

    @Test
    fun savingABuiltInNameCreatesASuffixedUserPresetAndCanBeUpdatedAgain() {
        val registry = PresetRegistry()

        val first = registry.save(ImagePresets.IPHONE_16_9, ImageConfig.DEFAULT.copy(zoom = 1.1f))
        val second = registry.save(ImagePresets.IPHONE_16_9, ImageConfig.DEFAULT.copy(zoom = 1.4f))

        assertEquals("iPhone 16:9 (personalizado)", first?.name)
        assertEquals(first?.name, second?.name)
        assertEquals(1, registry.user().size)
        assertEquals(1.4f, registry.find(first!!.name)?.config?.zoom ?: 0f, 0f)
        // The built-in is untouched.
        assertEquals(ScaleMode.PAN_SCAN, registry.find(ImagePresets.IPHONE_16_9)?.config?.mode)
        assertEquals(ImagePresets.IPHONE_16_9_ZOOM, registry.find(ImagePresets.IPHONE_16_9)?.config?.zoom ?: 0f, 0f)
    }

    @Test
    fun onlyUserPresetsCanBeDeleted() {
        val registry = PresetRegistry()
        registry.save("Temporal", ImageConfig.DEFAULT)

        assertFalse(registry.delete(ImagePresets.ORIGINAL))
        assertFalse(registry.delete(ImagePresets.IPHONE_16_9))
        assertFalse(registry.delete("no existe"))
        assertTrue(registry.delete("Temporal"))
        assertFalse(registry.delete("Temporal"))
        assertEquals(ImagePresets.BUILT_INS.size, registry.all().size)
    }

    @Test
    fun renameFollowsTheDocumentedRules() {
        val registry = PresetRegistry()
        registry.save("Viejo", ImageConfig.DEFAULT)
        registry.save("Otro", ImageConfig.DEFAULT)

        assertFalse("built-ins are reserved", registry.rename("Viejo", ImagePresets.ORIGINAL))
        assertFalse("blank names are rejected", registry.rename("Viejo", "   "))
        assertFalse("built-in sources cannot be renamed", registry.rename(ImagePresets.IPHONE_16_9, "Nuevo"))
        assertFalse("collisions with other user presets are rejected", registry.rename("Viejo", "otro"))
        assertFalse("unknown preset", registry.rename("Fantasma", "Nuevo"))

        assertTrue(registry.rename("Viejo", "  Nuevo   nombre  "))
        assertNull(registry.find("Viejo"))
        assertNotNull(registry.find("Nuevo nombre"))
        assertEquals(ImageConfig.DEFAULT.clamped(), registry.find("Nuevo nombre")?.config)
    }

    @Test
    fun renameIsCaseInsensitiveAndNoOpIsAccepted() {
        val registry = PresetRegistry()
        registry.save("Mío", ImageConfig.DEFAULT)

        assertTrue(registry.rename("mío", "Mío"))
        assertEquals(1, registry.user().size)
    }

    @Test
    fun suggestedNameSkipsNamesAlreadyTaken() {
        val registry = PresetRegistry()
        assertEquals("Preset 1", registry.suggestedName())

        registry.save("Preset 1", ImageConfig.DEFAULT)
        registry.save("preset 2", ImageConfig.DEFAULT)

        assertEquals("Preset 3", registry.suggestedName())
    }

    @Test
    fun userPresetLimitIsEnforced() {
        val registry = PresetRegistry()
        repeat(ImagePresets.MAX_USER_PRESETS) { index ->
            assertNotNull("preset ${index + 1}", registry.save("Extra ${index + 1}", ImageConfig.DEFAULT))
        }

        assertTrue(registry.isFull())
        assertNull(registry.save("Uno más", ImageConfig.DEFAULT))
        assertEquals(ImagePresets.MAX_USER_PRESETS, registry.user().size)
        // Updating an existing preset is still possible when full.
        assertNotNull(registry.save("Extra 1", ImageConfig.DEFAULT.copy(zoom = 1.2f)))
    }

    @Test
    fun rehydrationSanitisesAForeignList() {
        val registry = PresetRegistry(
            listOf(
                ImagePreset("  Repetido  ", ImageConfig.DEFAULT, builtIn = false),
                ImagePreset("repetido", ImageConfig.DEFAULT.copy(zoom = 2f), builtIn = false),
                ImagePreset(ImagePresets.ORIGINAL, ImageConfig.DEFAULT, builtIn = false),
                ImagePreset("  ", ImageConfig.DEFAULT, builtIn = false),
                ImagePreset("Válido", ImageConfig.DEFAULT.copy(zoom = 1.5f), builtIn = false),
                // A built-in flag cannot be smuggled in through the persisted user list.
                ImagePreset("Integrado colado", ImageConfig.DEFAULT, builtIn = true),
            ),
        )

        assertEquals(listOf("Repetido", "Original (personalizado)", "Válido"), registry.user().map { it.name })
        assertTrue(registry.user().all { !it.builtIn })
        assertEquals(1.5f, registry.find("Válido")?.config?.zoom ?: 0f, 0f)
    }

    @Test
    fun summaryMentionsModeZoomAndPosition() {
        val summary = ImagePresets.summary(panScanConfig)

        assertTrue(summary, summary.contains("Zoom/Pan"))
        assertTrue(summary, summary.contains("130 %"))
        assertTrue(summary, summary.contains("X +20 %"))
        assertTrue(summary, summary.contains("Y -12 %"))
    }

    @Test
    fun nameAvailabilityMatchesTheSaveRules() {
        val registry = PresetRegistry()
        registry.save("Ocupado", ImageConfig.DEFAULT)

        assertFalse(registry.isNameAvailable("Ocupado"))
        assertFalse(registry.isNameAvailable(ImagePresets.ORIGINAL))
        assertFalse(registry.isNameAvailable("   "))
        assertTrue(registry.isNameAvailable("Libre"))
    }

    @Test
    fun panScanModeHasTheRequiredSpanishLabels() {
        assertEquals("Zoom/Pan (sin bandas)", SettingsLabels.scaleMode(ScaleMode.PAN_SCAN))
        assertEquals(
            "Zoom tipo visor: elimina bandas y permite desplazar la imagen",
            SettingsLabels.scaleModeSummary(ScaleMode.PAN_SCAN),
        )
    }

    @Test
    fun normalizeNameCollapsesWhitespaceAndCapsLength() {
        assertEquals("", ImagePresets.normalizeName("   "))
        assertEquals("a b c", ImagePresets.normalizeName("  a \n\t b   c  "))

        val longName = "x".repeat(ImagePresets.MAX_NAME_LENGTH + 20)
        assertEquals(ImagePresets.MAX_NAME_LENGTH, ImagePresets.normalizeName(longName).length)
    }
}
