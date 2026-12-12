package com.airplay.tv.app.settings

import android.app.Activity

/**
 * D-pad friendly dialogs for image presets, shared by the "Imagen" settings card
 * ([ImageSection]) and the quick settings overlay ([QuickSettingsController]) so both entry
 * points behave exactly the same.
 *
 * Everything goes through [SettingsUi]'s modal helpers (large Material dialogs with visible
 * focus) and through [ImageSettingsStore], so:
 *  - applying a preset changes the live renderer immediately (next frame) and can be undone by
 *    applying "Original";
 *  - saving/renaming/deleting updates the persisted list and notifies the UI;
 *  - BACK closes the dialog, OK selects, the D-pad moves the focus (no touch needed).
 */
internal object PresetDialogs {

    /**
     * Lists every preset (built-ins + user) with a summary of its configuration. Selecting one
     * applies it on the fly; the last row saves the current configuration as a new preset.
     *
     * @param onApplied invoked after a preset was applied (the caller can update its labels).
     * @param onSaved invoked after a new preset was saved from this dialog.
     */
    fun showApplyPresetDialog(
        activity: Activity,
        onApplied: ((ImagePreset) -> Unit)? = null,
        onSaved: ((ImagePreset) -> Unit)? = null,
    ) {
        val ui = SettingsUi(activity)
        val presets = ImageSettingsStore.presets()
        val choices = ArrayList<SettingsUi.Choice>(presets.size + 1)
        presets.forEach { preset ->
            val origin = if (preset.builtIn) " · integrado" else " · personalizado"
            choices += SettingsUi.Choice(preset.name, ImagePresets.summary(preset.config) + origin)
        }
        choices += SettingsUi.Choice(
            "Guardar configuración actual como preset…",
            "Crea un preset con el modo, zoom, posición, aspecto y color actuales",
        )

        val selectedIndex = presets.indexOfFirst { ImagePresets.isCurrent(it, ImageSettingsStore.current) }
            .takeIf { it >= 0 } ?: 0

        ui.showChoiceDialog("Presets de imagen", choices, selectedIndex) { index ->
            val preset = presets.getOrNull(index)
            if (preset != null) {
                val applied = ImageSettingsStore.applyPreset(preset.name)
                if (applied != null) {
                    ui.toast("Preset aplicado: ${applied.name}")
                    onApplied?.invoke(applied)
                } else {
                    ui.toast("No se pudo aplicar el preset")
                }
            } else {
                // showSavePresetDialog() already reports the result with a toast.
                showSavePresetDialog(activity, onSaved = { saved -> onSaved?.invoke(saved) })
            }
        }
    }

    /**
     * Asks for a name (D-pad text dialog, pre-filled with the suggested "Preset N") and saves the
     * current live configuration as a user preset.
     */
    fun showSavePresetDialog(
        activity: Activity,
        defaultName: String? = null,
        onSaved: ((ImagePreset) -> Unit)? = null,
    ) {
        val ui = SettingsUi(activity)
        val suggested = defaultName?.takeIf { it.isNotBlank() } ?: ImageSettingsStore.suggestedPresetName()
        ui.showInputDialog(
            title = "Guardar preset",
            subtitle = "Ponle un nombre al estado actual de la imagen (modo, zoom, posición, aspecto y color).",
            initialValue = suggested,
            hint = "Nombre del preset",
        ) { rawName ->
            val name = ImagePresets.normalizeName(rawName)
            if (name.isEmpty()) {
                ui.toast("El nombre no puede estar vacío")
                return@showInputDialog
            }
            val existed = ImageSettingsStore.userPresets().any { it.name.equals(name, ignoreCase = true) }
            val saved = ImageSettingsStore.savePreset(name)
            if (saved == null) {
                ui.toast("No se pudo guardar: límite de presets alcanzado")
            } else {
                ui.toast(if (existed) "Preset actualizado: ${saved.name}" else "Preset guardado: ${saved.name}")
                onSaved?.invoke(saved)
            }
        }
    }

    /** Lists the user presets and deletes the chosen one after a confirmation dialog. */
    fun showDeletePresetDialog(activity: Activity, onDeleted: ((String) -> Unit)? = null) {
        val ui = SettingsUi(activity)
        val userPresets = ImageSettingsStore.userPresets()
        if (userPresets.isEmpty()) {
            ui.toast("No hay presets personalizados que eliminar")
            return
        }
        val choices = userPresets.map { SettingsUi.Choice(it.name, ImagePresets.summary(it.config)) }
        ui.showChoiceDialog("Eliminar preset", choices) { index ->
            val target = userPresets.getOrNull(index) ?: return@showChoiceDialog
            ui.showChoiceDialog(
                "¿Eliminar «${target.name}»?",
                listOf(
                    SettingsUi.Choice("Eliminar preset", "El preset se borra del dispositivo"),
                    SettingsUi.Choice("Cancelar", "No borrar nada"),
                ),
            ) { confirmIndex ->
                if (confirmIndex != 0) return@showChoiceDialog
                if (ImageSettingsStore.deletePreset(target.name)) {
                    ui.toast("Preset eliminado: ${target.name}")
                    onDeleted?.invoke(target.name)
                } else {
                    ui.toast("No se pudo eliminar el preset")
                }
            }
        }
    }

    /** Lists the user presets, asks for a new name and renames the chosen one. */
    fun showRenamePresetDialog(activity: Activity, onRenamed: ((String, String) -> Unit)? = null) {
        val ui = SettingsUi(activity)
        val userPresets = ImageSettingsStore.userPresets()
        if (userPresets.isEmpty()) {
            ui.toast("No hay presets personalizados que renombrar")
            return
        }
        val choices = userPresets.map { SettingsUi.Choice(it.name, ImagePresets.summary(it.config)) }
        ui.showChoiceDialog("Renombrar preset", choices) { index ->
            val target = userPresets.getOrNull(index) ?: return@showChoiceDialog
            ui.showInputDialog(
                title = "Renombrar preset",
                subtitle = "Nuevo nombre para «${target.name}».",
                initialValue = target.name,
                hint = "Nombre del preset",
            ) { rawName ->
                val name = ImagePresets.normalizeName(rawName)
                when {
                    name.isEmpty() -> ui.toast("El nombre no puede estar vacío")
                    ImageSettingsStore.renamePreset(target.name, name) -> {
                        ui.toast("Preset renombrado: $name")
                        onRenamed?.invoke(target.name, name)
                    }
                    else -> ui.toast("Ese nombre no está disponible")
                }
            }
        }
    }
}
