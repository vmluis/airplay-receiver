package com.airplay.tv.app.settings

import com.airplay.tv.imageprocessing.ImageConfig

/**
 * Pure (zero `android.*` dependencies) logic of the image preset list: built-ins plus the user
 * presets, name normalisation, uniqueness rules and the save/update/delete/rename operations.
 *
 * [ImageSettingsStore] keeps one instance and adds persistence + listeners on top, so this class
 * can be unit-tested on the JVM and reused verbatim after a restart (the store rehydrates it from
 * the JSON saved by [ImagePresetCodec]).
 *
 * Rules (documented because they are user visible):
 *  - Built-ins are always present, cannot be deleted nor renamed and their names are reserved.
 *  - Saving with a built-in name does not overwrite the built-in: it creates/updates the user
 *    preset `"<name> (personalizado)"`, which makes the request succeed without ambiguity.
 *  - Saving with the name of an existing user preset updates it in place (same position in the
 *    list), which is the natural "save current image as this preset" behaviour.
 *  - Renaming follows the same restrictions: a built-in name (or another user preset name) is
 *    rejected, the caller shows the reason.
 */
class PresetRegistry(initialUserPresets: List<ImagePreset> = emptyList()) {

    private var userPresets: List<ImagePreset> = sanitize(initialUserPresets)

    /** Built-ins followed by user presets, in the order the UI shows them. */
    fun all(): List<ImagePreset> = ImagePresets.BUILT_INS + userPresets

    /** Only the user presets (the ones that can be deleted/renamed). */
    fun user(): List<ImagePreset> = userPresets

    /** True when another user preset cannot be added. */
    fun isFull(): Boolean = userPresets.size >= ImagePresets.MAX_USER_PRESETS

    /** Case-insensitive lookup over built-ins + user presets. */
    fun find(name: String): ImagePreset? {
        val normalized = ImagePresets.normalizeName(name)
        if (normalized.isEmpty()) return null
        return all().firstOrNull { it.name.equals(normalized, ignoreCase = true) }
    }

    /**
     * Saves [config] under [name] (creating or updating a user preset).
     * @return the stored preset, or `null` when the name is empty or the user list is full.
     */
    fun save(name: String, config: ImageConfig): ImagePreset? {
        val targetName = userFacingName(name)
        if (targetName.isEmpty()) return null
        val existingIndex = indexOfUser(targetName)
        val preset = ImagePreset(name = targetName, config = config.clamped(), builtIn = false)
        return if (existingIndex >= 0) {
            userPresets = userPresets.toMutableList().also { it[existingIndex] = preset }
            preset
        } else {
            if (isFull()) return null
            userPresets = userPresets + preset
            preset
        }
    }

    /** Deletes a user preset; built-ins and unknown names return `false`. */
    fun delete(name: String): Boolean {
        val normalized = ImagePresets.normalizeName(name)
        if (normalized.isEmpty() || ImagePresets.isBuiltInName(normalized)) return false
        val index = indexOfUser(normalized)
        if (index < 0) return false
        userPresets = userPresets.toMutableList().also { it.removeAt(index) }
        return true
    }

    /**
     * Renames a user preset.
     * @return `false` when the old preset does not exist / is built-in, the new name is blank,
     *   reserved by a built-in or already used by another user preset.
     */
    fun rename(oldName: String, newName: String): Boolean {
        val oldNormalized = ImagePresets.normalizeName(oldName)
        if (oldNormalized.isEmpty() || ImagePresets.isBuiltInName(oldNormalized)) return false
        val index = indexOfUser(oldNormalized)
        if (index < 0) return false
        val newNormalized = ImagePresets.normalizeName(newName)
        if (newNormalized.isEmpty()) return false
        if (newNormalized.equals(oldNormalized, ignoreCase = true)) return true
        // Built-in names are reserved: unlike "save", renaming does not auto-suffix, because the
        // user explicitly typed the new name and can be told to choose another one.
        if (ImagePresets.isBuiltInName(newNormalized)) return false
        if (indexOfUser(newNormalized) >= 0) return false
        userPresets = userPresets.toMutableList().also {
            it[index] = it[index].copy(name = newNormalized)
        }
        return true
    }

    /** First free "Preset N" name. */
    fun suggestedName(): String = ImagePresets.suggestedName(all())

    /** True when [name] can be used for a user preset (used by the rename dialog hints). */
    fun isNameAvailable(name: String): Boolean {
        val normalized = ImagePresets.normalizeName(name)
        if (normalized.isEmpty() || ImagePresets.isBuiltInName(normalized)) return false
        return indexOfUser(normalized) < 0
    }

    // --------------------------------------------------------------------------- internals

    private fun indexOfUser(name: String): Int =
        userPresets.indexOfFirst { it.name.equals(name, ignoreCase = true) }

    /**
     * Maps a raw name to the stored user name: built-in names get the [(personalizado)] suffix so
     * they never shadow a built-in, and names that already carry that suffix are kept verbatim
     * (saving twice with the same built-in name updates the same user preset instead of stacking
     * suffixes).
     */
    private fun userFacingName(raw: String): String {
        val normalized = ImagePresets.normalizeName(raw)
        if (normalized.isEmpty()) return normalized
        val base = normalized.removeSuffix(ImagePresets.USER_SUFFIX)
        if (base != normalized && ImagePresets.isBuiltInName(base)) return normalized
        if (ImagePresets.isBuiltInName(normalized)) {
            return ImagePresets.normalizeName(normalized + ImagePresets.USER_SUFFIX)
        }
        return normalized
    }

    /** Defensive rehydration: trims names, clamps configs, drops built-in/duplicate entries. */
    private fun sanitize(initial: List<ImagePreset>): List<ImagePreset> {
        val seen = LinkedHashMap<String, ImagePreset>()
        for (preset in initial) {
            if (preset.builtIn) continue
            var name = ImagePresets.normalizeName(preset.name)
            if (name.isEmpty()) continue
            if (ImagePresets.isBuiltInName(name)) {
                name = ImagePresets.normalizeName(name + ImagePresets.USER_SUFFIX)
            }
            val key = name.lowercase()
            if (!seen.containsKey(key)) {
                seen[key] = preset.copy(name = name, config = preset.config.clamped(), builtIn = false)
            }
            if (seen.size >= ImagePresets.MAX_USER_PRESETS) break
        }
        return seen.values.toList()
    }
}
