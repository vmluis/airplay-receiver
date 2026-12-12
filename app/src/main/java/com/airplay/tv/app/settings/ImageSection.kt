package com.airplay.tv.app.settings

import android.widget.LinearLayout
import com.airplay.tv.app.playback.PlaybackState
import com.airplay.tv.core.ReceiverStatus
import com.airplay.tv.imageprocessing.AspectPreset
import com.airplay.tv.imageprocessing.ImageConfig
import com.airplay.tv.imageprocessing.ScaleMode

/**
 * "Imagen" section: scaling mode, zoom, aspect ratio, position and colour processing.
 * Every edit goes through [ImageSettingsStore] and is applied to the OpenGL renderer in real
 * time by the home screen (no need to restart playback).
 */
internal object ImageSection {

    fun build(activity: SettingsActivity, ui: SettingsUi, root: LinearLayout): () -> Unit {
        ui.sectionHeader(
            root,
            "Imagen",
            "Escalado, zoom, orientación, relación de aspecto, posición y procesamiento de color en tiempo real.",
        )
        ui.note(
            root,
            "Los cambios se aplican al instante al renderer OpenGL. En los deslizadores usa " +
                "IZQUIERDA/DERECHA para ajustar y OK para volver al valor por defecto.",
        )

        val refreshers = ArrayList<() -> Unit>()

        // ---------------------------------------------------------------- estado actual
        val live = ui.card(root, "SESIÓN ACTUAL")
        val sessionValue = ui.infoRow(live, "Resolución de origen")
        val renderFpsValue = ui.infoRow(live, "FPS de render")

        // ------------------------------------------------------------------- presets
        ui.note(
            root,
            "Presets: guarda y reutiliza el modo, zoom, posición y aspecto. Se aplican al " +
                "instante sobre la reproducción; los integrados no se pueden borrar. Con el " +
                "panel cerrado, las flechas del mando mueven la imagen en directo.",
        )
        val presetCard = ui.card(root, "PRESETS")

        val presetRows = ArrayList<Pair<ImagePreset, SettingsUi.ChoiceRow>>()
        val presetRowValues = ArrayList<String>()
        var renderedPresets: List<ImagePreset>? = null
        lateinit var savePresetRow: SettingsUi.ChoiceRow

        fun updatePresetMarkers() {
            val current = ImageSettingsStore.current
            // Only touch the TextView when the marker really changes: this runs once per second
            // while the section is visible and a setText() would trigger a layout pass on TV.
            presetRows.forEachIndexed { index, (preset, row) ->
                val value = if (ImagePresets.isCurrent(preset, current)) "En uso" else ""
                if (presetRowValues.getOrNull(index) != value) {
                    row.setValue(value)
                    if (index < presetRowValues.size) presetRowValues[index] = value
                }
            }
        }

        fun rebuildPresetRows(focusSaveRow: Boolean = false) {
            while (presetCard.childCount > 1) presetCard.removeViewAt(1)
            presetRows.clear()
            presetRowValues.clear()
            val presets = ImageSettingsStore.presets()
            presets.forEach { preset ->
                val origin = if (preset.builtIn) "integrado" else "personalizado"
                val row = ui.actionRow(
                    presetCard,
                    preset.name,
                    ImagePresets.summary(preset.config) + " · " + origin,
                ) {
                    val applied = ImageSettingsStore.applyPreset(preset.name)
                    if (applied != null) {
                        ui.toast("Preset aplicado: ${applied.name}")
                    } else {
                        ui.toast("No se pudo aplicar el preset")
                    }
                    updatePresetMarkers()
                }
                presetRows += preset to row
                presetRowValues += ""
            }
            ui.divider(presetCard)
            savePresetRow = ui.actionRow(
                presetCard,
                "Guardar configuración actual como preset…",
                "Guarda modo, zoom, posición, aspecto y color con un nombre.",
            ) {
                PresetDialogs.showSavePresetDialog(activity) { rebuildPresetRows(focusSaveRow = true) }
            }
            ui.actionRow(
                presetCard,
                "Renombrar preset…",
                "Cambia el nombre de un preset personalizado.",
            ) {
                PresetDialogs.showRenamePresetDialog(activity) { _, _ -> rebuildPresetRows(focusSaveRow = true) }
            }
            ui.actionRow(
                presetCard,
                "Eliminar preset…",
                "Borra un preset personalizado; los integrados no se pueden borrar.",
            ) {
                PresetDialogs.showDeletePresetDialog(activity) { rebuildPresetRows(focusSaveRow = true) }
            }
            renderedPresets = presets
            updatePresetMarkers()
            if (focusSaveRow) {
                savePresetRow.row.post { savePresetRow.row.requestFocus() }
            }
        }

        rebuildPresetRows()

        refreshers += {
            if (ImageSettingsStore.presets() != renderedPresets) rebuildPresetRows()
            updatePresetMarkers()
        }

        // -------------------------------------------------------------- orientación
        val orientation = ui.card(root, "ORIENTACIÓN")
        val rotationValues = ImageConfig.ROTATION_STEPS
        lateinit var rotationRow: SettingsUi.ChoiceRow
        rotationRow = ui.choiceRow(
            orientation,
            "Rotación",
            "Gira la imagen en pasos de 90° sin salir de la pantalla.",
            SettingsLabels.rotation(ImageSettingsStore.current.rotationDegrees),
        ) {
            val choices = rotationValues.map { degrees ->
                SettingsUi.Choice(SettingsLabels.rotation(degrees), rotationCaption(degrees))
            }
            val index = rotationValues.indexOf(ImageSettingsStore.current.rotationDegrees).coerceAtLeast(0)
            ui.showChoiceDialog("Rotación", choices, index) { selected ->
                val degrees = rotationValues[selected]
                ImageSettingsStore.update { it.copy(rotationDegrees = degrees) }
                rotationRow.setValue(SettingsLabels.rotation(degrees))
                ui.toast("Rotación: ${SettingsLabels.rotation(degrees)}")
            }
        }

        val flipHorizontalRow = ui.toggleRow(
            card = orientation,
            title = "Espejo horizontal",
            summary = "Invierte la imagen de izquierda a derecha (útil con algunas cámaras).",
            initial = ImageSettingsStore.current.flipHorizontal,
        ) { enabled ->
            ImageSettingsStore.update { it.copy(flipHorizontal = enabled) }
            ui.toast(if (enabled) "Espejo horizontal activado" else "Espejo horizontal desactivado")
        }

        val flipVerticalRow = ui.toggleRow(
            card = orientation,
            title = "Espejo vertical",
            summary = "Invierte la imagen de arriba abajo.",
            initial = ImageSettingsStore.current.flipVertical,
        ) { enabled ->
            ImageSettingsStore.update { it.copy(flipVertical = enabled) }
            ui.toast(if (enabled) "Espejo vertical activado" else "Espejo vertical desactivado")
        }

        ui.actionRow(orientation, "Restablecer orientación", "Vuelve a 0° sin espejo horizontal ni vertical.") {
            ImageSettingsStore.update { it.copy(rotationDegrees = 0, flipHorizontal = false, flipVertical = false) }
            rotationRow.setValue(SettingsLabels.rotation(0))
            flipHorizontalRow.setChecked(false)
            flipVerticalRow.setChecked(false)
            ui.toast("Orientación restablecida")
        }

        refreshers += {
            val config = ImageSettingsStore.current
            rotationRow.setValue(SettingsLabels.rotation(config.rotationDegrees))
            flipHorizontalRow.setChecked(config.flipHorizontal)
            flipVerticalRow.setChecked(config.flipVertical)
        }

        // ------------------------------------------------------------------- escalado
        val scaling = ui.card(root, "ESCALADO")
        lateinit var modeRow: SettingsUi.ChoiceRow
        modeRow = ui.choiceRow(
            scaling,
            "Modo de escalado",
            SettingsLabels.scaleModeSummary(ImageSettingsStore.current.mode),
            SettingsLabels.scaleMode(ImageSettingsStore.current.mode),
        ) {
            val modes = ScaleMode.entries
            val choices = modes.map { SettingsUi.Choice(SettingsLabels.scaleMode(it), SettingsLabels.scaleModeSummary(it)) }
            ui.showChoiceDialog(
                "Modo de escalado",
                choices,
                modes.indexOf(ImageSettingsStore.current.mode),
            ) { index ->
                ImageSettingsStore.update { it.copy(mode = modes[index]) }
                ui.toast("Modo: ${SettingsLabels.scaleMode(modes[index])}")
                modeRow.setValue(SettingsLabels.scaleMode(modes[index]))
            }
        }
        refreshers += {
            val config = ImageSettingsStore.current
            modeRow.setValue(SettingsLabels.scaleMode(config.mode))
            modeRow.setSummary(SettingsLabels.scaleModeSummary(config.mode))
        }

        lateinit var aspectRow: SettingsUi.ChoiceRow
        aspectRow = ui.choiceRow(
            scaling,
            "Relación de aspecto",
            "Fuerza una proporción distinta a la del vídeo original.",
            SettingsLabels.aspect(ImageSettingsStore.current),
        ) {
            showAspectDialog(activity, ui) {
                val config = ImageSettingsStore.current
                aspectRow.setValue(SettingsLabels.aspect(config))
            }
        }
        refreshers += {
            val config = ImageSettingsStore.current
            aspectRow.setValue(SettingsLabels.aspect(config))
        }

        lateinit var zoomRow: SettingsUi.ChoiceRow
        zoomRow = ui.choiceRow(
            scaling,
            "Zoom",
            "Amplía la imagen; elige un paso o un valor personalizado.",
            SettingsLabels.zoom(ImageSettingsStore.current),
        ) {
            showZoomDialog(activity, ui) {
                zoomRow.setValue(SettingsLabels.zoom(ImageSettingsStore.current))
            }
        }
        refreshers += {
            zoomRow.setValue(SettingsLabels.zoom(ImageSettingsStore.current))
        }

        // -------------------------------------------------------------------- posición
        val position = ui.card(root, "POSICIÓN")
        val horizontal = ui.sliderRow(
            card = position,
            title = "Posición horizontal",
            summary = "Desplaza la imagen dentro del encuadre.",
            min = -1f,
            max = 1f,
            step = 0.05f,
            initial = ImageSettingsStore.current.positionX,
            defaultValue = 0f,
            formatter = { SettingsLabels.signedPercent(it) },
        ) { value -> ImageSettingsStore.update { it.copy(positionX = value) } }

        val vertical = ui.sliderRow(
            card = position,
            title = "Posición vertical",
            summary = "Desplaza la imagen dentro del encuadre.",
            min = -1f,
            max = 1f,
            step = 0.05f,
            initial = ImageSettingsStore.current.positionY,
            defaultValue = 0f,
            formatter = { SettingsLabels.signedPercent(it) },
        ) { value -> ImageSettingsStore.update { it.copy(positionY = value) } }

        refreshers += {
            val config = ImageSettingsStore.current
            horizontal.setValue(config.positionX)
            vertical.setValue(config.positionY)
        }

        ui.actionRow(position, "Centrar imagen", "Restaura la posición horizontal y vertical a 0 %.") {
            ImageSettingsStore.update { it.copy(positionX = 0f, positionY = 0f) }
            ui.toast("Imagen centrada")
        }

        // --------------------------------------------------------------- procesamiento
        val color = ui.card(root, "PROCESAMIENTO")
        val brightness = ui.sliderRow(
            card = color,
            title = "Brillo",
            summary = "Rango de -100 % a +100 %.",
            min = -1f,
            max = 1f,
            step = 0.02f,
            initial = ImageSettingsStore.current.brightness,
            defaultValue = 0f,
            formatter = { SettingsLabels.signedPercent(it) },
        ) { value -> ImageSettingsStore.update { it.copy(brightness = value) } }

        val contrast = ui.sliderRow(
            card = color,
            title = "Contraste",
            summary = "1.00x es el valor neutro.",
            min = 0f,
            max = 2f,
            step = 0.02f,
            initial = ImageSettingsStore.current.contrast,
            defaultValue = 1f,
            formatter = { "%.2fx".format(it) },
        ) { value -> ImageSettingsStore.update { it.copy(contrast = value) } }

        val saturation = ui.sliderRow(
            card = color,
            title = "Saturación",
            summary = "1.00x es el color original.",
            min = 0f,
            max = 2f,
            step = 0.02f,
            initial = ImageSettingsStore.current.saturation,
            defaultValue = 1f,
            formatter = { "%.2fx".format(it) },
        ) { value -> ImageSettingsStore.update { it.copy(saturation = value) } }

        val sharpness = ui.sliderRow(
            card = color,
            title = "Nitidez",
            summary = "0.00 es el valor neutro (sin máscara de enfoque).",
            min = 0f,
            max = 2f,
            step = 0.05f,
            initial = ImageSettingsStore.current.sharpness,
            defaultValue = 0f,
            formatter = { "%.2f".format(it) },
        ) { value -> ImageSettingsStore.update { it.copy(sharpness = value) } }

        refreshers += {
            val config = ImageSettingsStore.current
            brightness.setValue(config.brightness)
            contrast.setValue(config.contrast)
            saturation.setValue(config.saturation)
            sharpness.setValue(config.sharpness)
        }

        ui.note(root, "Nota: si el emisor envía barras negras dentro del fotograma, el modo " +
            "\"Recorte centrado\" o \"Rellenar\" las elimina.")

        // ------------------------------------------------------------------- acciones
        ui.buttonBar(
            root,
            listOf(
                "Aplicar a la reproducción actual" to { activity.applyImageToPlayback() },
                "Restaurar valores" to {
                    ImageSettingsStore.reset()
                    ui.toast("Valores de imagen restaurados")
                },
            ),
        )

        return {
            refreshers.forEach { it() }
            val playback = PlaybackState.current
            val status = ReceiverStatus.current
            val width = if (playback.width > 0) playback.width else status.session.sourceWidth
            val height = if (playback.height > 0) playback.height else status.session.sourceHeight
            sessionValue.text = SettingsLabels.resolution(width, height)
            renderFpsValue.text = SettingsLabels.fps(StreamStatsStore.current.renderFps)
        }
    }
}

/** Rotation preset captions. */
private fun rotationCaption(degrees: Int): String = when (degrees) {
    90 -> "Gira 90° a la derecha (paisaje → retrato)"
    180 -> "Gira 180° (boca abajo)"
    270 -> "Gira 90° a la izquierda (paisaje → retrato)"
    else -> "Sin girar (orientación original)"
}

/** Zoom preset / custom dialog. */
private fun showZoomDialog(activity: SettingsActivity, ui: SettingsUi, onChanged: () -> Unit) {
    val config = ImageSettingsStore.current
    val steps = ImageConfig.ZOOM_STEPS
    val choices = steps.map { SettingsUi.Choice(SettingsLabels.zoomPercent(it), "Paso predefinido") } +
        SettingsUi.Choice("Personalizado…", "Deslizador de 100 % a 300 %")
    val selectedIndex = steps.indexOfFirst { kotlin.math.abs(it - config.zoom) < 0.004f }
        .takeIf { it >= 0 } ?: steps.size
    ui.showChoiceDialog("Zoom", choices, selectedIndex) { index ->
        if (index < steps.size) {
            ImageSettingsStore.update { it.copy(zoom = steps[index]) }
            onChanged()
        } else {
            ui.showSliderDialog(
                title = "Zoom personalizado",
                subtitle = "Ajusta el zoom con el D-pad (100 % = tamaño original, 300 % = máximo).",
                min = ImageConfig.MIN_ZOOM,
                max = ImageConfig.MAX_ZOOM,
                step = 0.05f,
                initial = ImageSettingsStore.current.zoom,
                formatter = { SettingsLabels.zoomPercent(it) },
            ) { value ->
                ImageSettingsStore.update { it.copy(zoom = value) }
                onChanged()
            }
        }
    }
}

/** Aspect preset / custom dialog. */
private fun showAspectDialog(activity: SettingsActivity, ui: SettingsUi, onChanged: () -> Unit) {
    val presets = AspectPreset.entries
    val current = ImageSettingsStore.current.aspectPreset
    val choices = presets.map { preset ->
        SettingsUi.Choice(SettingsLabels.aspect(preset), aspectCaption(preset))
    }
    ui.showChoiceDialog("Relación de aspecto", choices, presets.indexOf(current)) { index ->
        val preset = presets[index]
        if (preset == AspectPreset.CUSTOM) {
            ui.showSliderDialog(
                title = "Relación personalizada",
                subtitle = "El valor se expresa como ancho:alto (por ejemplo 2.35:1).",
                min = 0.5f,
                max = 4.0f,
                step = 0.05f,
                initial = ImageSettingsStore.current.customAspect,
                formatter = { "%.2f:1".format(it) },
            ) { value ->
                ImageSettingsStore.update { it.copy(aspectPreset = AspectPreset.CUSTOM, customAspect = value) }
                onChanged()
            }
        } else {
            ImageSettingsStore.update { it.copy(aspectPreset = preset) }
            onChanged()
        }
    }
}

private fun aspectCaption(preset: AspectPreset): String = when (preset) {
    AspectPreset.ORIGINAL -> "Usa la proporción real del vídeo recibido"
    AspectPreset.CUSTOM -> "Define una proporción manual (deslizador)"
    else -> "Proporción fija ${SettingsLabels.aspect(preset)}"
}
