package com.airplay.tv.app.settings

import android.content.Context
import android.content.SharedPreferences
import com.airplay.tv.core.Logs
import com.airplay.tv.imageprocessing.AspectPreset
import com.airplay.tv.imageprocessing.ImageConfig
import com.airplay.tv.imageprocessing.ScaleMode
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Observable persistent store for the real time image configuration.
 *
 * Same observer pattern as `PlaybackState`: any component can call [update]/[set] and every
 * listener is notified immediately, so the settings UI, the quick overlay and the
 * [com.airplay.tv.renderer.AirPlayVideoView] stay in sync without extra wiring.
 *
 * The configuration is stored as JSON in `SharedPreferences` so it survives reboots and is
 * shared between the activity and the receiver process (the app uses a single process today,
 * but the store never assumes it).
 *
 * The store also owns the **image presets** (named configurations the user can apply with one
 * press). Built-ins live in [ImagePresets] and are never persisted; user presets are stored as
 * JSON under [KEY_PRESETS] through the pure [ImagePresetCodec] + [PresetRegistry] pair, in the
 * same preferences file but under a different key, so the existing `image_config` JSON and the
 * settings written by previous versions are untouched and always readable.
 */
object ImageSettingsStore {

    private const val PREFS_NAME = "airplay_image_settings"
    private const val KEY_CONFIG = "image_config"
    private const val KEY_PRESETS = "image_presets"
    private const val TAG = "ImageSettings"

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    var current: ImageConfig = ImageConfig.DEFAULT
        private set

    private val listeners = CopyOnWriteArrayList<(ImageConfig) -> Unit>()

    /** Preset list logic (pure); guarded by the object monitor together with the persistence. */
    private var registry = PresetRegistry()

    private val presetListeners = CopyOnWriteArrayList<(List<ImagePreset>) -> Unit>()

    /** Idempotent; safe to call from every activity before reading [current]. */
    @Synchronized
    fun initialize(context: Context) {
        if (prefs != null) return
        val preferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = preferences
        current = decode(preferences.getString(KEY_CONFIG, null)) ?: ImageConfig.DEFAULT
        registry = loadPresets(preferences)
        Logs.d(TAG, "Loaded image config: $current · ${registry.user().size} user preset(s)")
    }

    fun update(transform: (ImageConfig) -> ImageConfig) {
        set(transform(current))
    }

    @Synchronized
    fun set(config: ImageConfig) {
        val clamped = config.clamped()
        current = clamped
        prefs?.edit()?.putString(KEY_CONFIG, encode(clamped))?.apply()
        for (listener in listeners) runCatching { listener(clamped) }
    }

    fun reset() {
        set(ImageConfig.DEFAULT)
    }

    fun addListener(listener: (ImageConfig) -> Unit) {
        listeners.addIfAbsent(listener)
        listener(current)
    }

    fun removeListener(listener: (ImageConfig) -> Unit) {
        listeners.remove(listener)
    }

    // ----------------------------------------------------------------------- presets API

    /** Built-ins followed by the user presets, in display order (never null, never empty). */
    @Synchronized
    fun presets(): List<ImagePreset> = registry.all()

    /** Only the user presets (the ones that can be deleted or renamed). */
    @Synchronized
    fun userPresets(): List<ImagePreset> = registry.user()

    /** Suggested name for the "save as preset" dialog ("Preset N", first free number). */
    @Synchronized
    fun suggestedPresetName(): String = registry.suggestedName()

    /** True when [name] is free for a new user preset (built-in names are reserved). */
    @Synchronized
    fun isPresetNameAvailable(name: String): Boolean = registry.isNameAvailable(name)

    /**
     * Saves [config] (defaults to the current image configuration) as a user preset called
     * [name]. Saving with the name of a built-in stores it as `"<name> (personalizado)"`; saving
     * with an existing user name updates that preset in place.
     * @return the stored preset, or `null` when the name is blank or the limit was reached.
     */
    @Synchronized
    fun savePreset(name: String, config: ImageConfig = current): ImagePreset? {
        val preset = registry.save(name, config) ?: return null
        persistPresets()
        notifyPresetListeners()
        Logs.d(TAG, "Preset saved: ${preset.name}")
        return preset
    }

    /**
     * Applies a preset by name: the whole [ImageConfig] of the preset becomes the live
     * configuration, so the renderer shows the change immediately (and the icon/overlay labels
     * refresh through the existing config listeners).
     * @return the applied preset, or `null` when no preset has that name.
     */
    fun applyPreset(name: String): ImagePreset? {
        val preset = synchronized(this) { registry.find(name) } ?: return null
        set(preset.config)
        Logs.d(TAG, "Preset applied: ${preset.name}")
        return preset
    }

    /** Deletes a user preset; built-in and unknown names are rejected. */
    @Synchronized
    fun deletePreset(name: String): Boolean {
        if (!registry.delete(name)) return false
        persistPresets()
        notifyPresetListeners()
        Logs.d(TAG, "Preset deleted: $name")
        return true
    }

    /** Renames a user preset; see [PresetRegistry.rename] for the rejected cases. */
    @Synchronized
    fun renamePreset(oldName: String, newName: String): Boolean {
        if (!registry.rename(oldName, newName)) return false
        persistPresets()
        notifyPresetListeners()
        Logs.d(TAG, "Preset renamed: $oldName -> $newName")
        return true
    }

    /** Observes preset list changes (save/update/delete/rename); invoked once immediately. */
    fun addPresetListener(listener: (List<ImagePreset>) -> Unit) {
        presetListeners.addIfAbsent(listener)
        runCatching { listener(presets()) }
    }

    fun removePresetListener(listener: (List<ImagePreset>) -> Unit) {
        presetListeners.remove(listener)
    }

    @Synchronized
    private fun persistPresets() {
        prefs?.edit()?.putString(KEY_PRESETS, ImagePresetCodec.encode(registry.user()))?.apply()
    }

    private fun notifyPresetListeners() {
        val snapshot = presets()
        for (listener in presetListeners) runCatching { listener(snapshot) }
    }

    private fun loadPresets(preferences: SharedPreferences): PresetRegistry {
        val raw = preferences.getString(KEY_PRESETS, null)
        if (raw.isNullOrBlank()) return PresetRegistry()
        val decoded = ImagePresetCodec.decodeOrNull(raw)
        if (decoded == null) {
            // Corrupt document: keep running with the built-ins instead of crashing the UI.
            Logs.w(TAG, "Ignoring invalid stored image presets (${raw.length} chars)")
            return PresetRegistry()
        }
        return PresetRegistry(decoded)
    }

    // ------------------------------------------------------------------------ serialization

    private fun encode(config: ImageConfig): String = JSONObject().apply {
        put("mode", config.mode.name)
        put("zoom", config.zoom.toDouble())
        put("aspect", config.aspectPreset.name)
        put("customAspect", config.customAspect.toDouble())
        put("positionX", config.positionX.toDouble())
        put("positionY", config.positionY.toDouble())
        put("brightness", config.brightness.toDouble())
        put("contrast", config.contrast.toDouble())
        put("saturation", config.saturation.toDouble())
        put("sharpness", config.sharpness.toDouble())
        put("rotation", config.rotationDegrees)
        put("flipHorizontal", config.flipHorizontal)
        put("flipVertical", config.flipVertical)
    }.toString()

    private fun decode(raw: String?): ImageConfig? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val json = JSONObject(raw)
            ImageConfig.DEFAULT.copy(
                mode = enumOr(json.optString("mode"), ScaleMode.FIT),
                zoom = json.optDouble("zoom", 1.0).toFloat(),
                aspectPreset = enumOr(json.optString("aspect"), AspectPreset.ORIGINAL),
                customAspect = json.optDouble("customAspect", 16.0 / 9.0).toFloat(),
                positionX = json.optDouble("positionX", 0.0).toFloat(),
                positionY = json.optDouble("positionY", 0.0).toFloat(),
                brightness = json.optDouble("brightness", 0.0).toFloat(),
                contrast = json.optDouble("contrast", 1.0).toFloat(),
                saturation = json.optDouble("saturation", 1.0).toFloat(),
                sharpness = json.optDouble("sharpness", 0.0).toFloat(),
                rotationDegrees = json.optInt("rotation", 0),
                flipHorizontal = json.optBoolean("flipHorizontal", false),
                flipVertical = json.optBoolean("flipVertical", false),
            ).clamped()
        }.onFailure { Logs.w(TAG, "Ignoring invalid stored image config: ${it.message}") }.getOrNull()
    }

    private inline fun <reified T : Enum<T>> enumOr(name: String?, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == name } ?: fallback
}
