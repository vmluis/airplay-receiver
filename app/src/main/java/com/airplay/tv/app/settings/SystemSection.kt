package com.airplay.tv.app.settings

import android.widget.LinearLayout
import com.airplay.tv.app.AirPlayService
import com.airplay.tv.core.ReceiverStatus

/** "Sistema" section: identity, app version and receiver lifecycle actions. */
internal object SystemSection {

    fun build(activity: SettingsActivity, ui: SettingsUi, root: LinearLayout): () -> Unit {
        ui.sectionHeader(
            root,
            "Sistema",
            "Versión de la aplicación, estado del servicio y acciones del receptor.",
        )

        val prefs = activity.prefs
        val refreshers = ArrayList<() -> Unit>()

        val info = ui.card(root, "APLICACIÓN")
        ui.infoRow(info, "Versión", activity.appVersionName())
        ui.infoRow(info, "Paquete", activity.packageName)
        val serviceValue = ui.infoRow(info, "Servicio del receptor")
        val statusValue = ui.infoRow(info, "Estado")
        val addressValue = ui.infoRow(info, "Dirección")

        refreshers += {
            val receiver = ReceiverStatus.current
            serviceValue.text = when {
                receiver.serviceRunning -> "En ejecución (foreground)"
                else -> "Detenido"
            }
            statusValue.text = when {
                receiver.session.mirroring -> "Recibiendo mirroring"
                receiver.session.connected -> "Sesión conectada"
                receiver.advertising -> "Anunciado como destino AirPlay"
                receiver.lastError != null -> "Error: ${receiver.lastError}"
                else -> "Iniciando…"
            }
            addressValue.text = "${receiver.localIp}:${receiver.port}"
        }

        val identity = ui.card(root, "RECEPTOR")
        lateinit var nameRow: SettingsUi.ChoiceRow
        nameRow = ui.choiceRow(
            identity,
            "Nombre del receptor",
            "Nombre visible en el menú AirPlay del emisor.",
            prefs.receiverName,
        ) {
            ui.showInputDialog(
                title = "Nombre del receptor",
                subtitle = "Se anuncia por Bonjour al instante, sin reiniciar el receptor.",
                initialValue = prefs.receiverName,
                hint = "Nombre visible en AirPlay",
            ) { newName ->
                if (newName.isNotEmpty()) {
                    prefs.receiverName = newName
                    nameRow.setValue(prefs.receiverName)
                    ui.toast("Nombre aplicado: re-anunciado en Bonjour al instante")
                } else {
                    ui.toast("El nombre no puede estar vacío")
                }
            }
        }
        refreshers += { nameRow.setValue(prefs.receiverName) }

        ui.actionRow(identity, "Reiniciar receptor AirPlay", "Reinicia el servidor y el anuncio Bonjour.") {
            activity.restartReceiver()
        }

        lateinit var bootRow: SettingsUi.ToggleRow
        bootRow = ui.toggleRow(
            card = identity,
            title = "Iniciar con el TV",
            summary = "Arranca el receptor automáticamente al encender el televisor.",
            initial = prefs.autoStartOnBoot,
        ) { enabled ->
            prefs.autoStartOnBoot = enabled
            ui.toast(if (enabled) "El receptor se iniciará al encender el TV" else "Arranque automático desactivado")
        }
        refreshers += { bootRow.setChecked(prefs.autoStartOnBoot) }

        ui.actionRow(
            identity,
            "Detener receptor AirPlay",
            "Cierra el servidor y el anuncio Bonjour; el servicio en primer plano se detiene.",
        ) {
            AirPlayService.stop(activity)
            ui.toast("Deteniendo el receptor…")
        }

        val actions = ui.card(root, "ACCIONES")
        ui.actionRow(actions, "Volver a la pantalla principal", "Sale de los ajustes sin detener el receptor.") {
            activity.finish()
        }
        ui.actionRow(actions, "Salir de los ajustes", "Cierra esta pantalla; el receptor sigue en segundo plano.") {
            activity.finish()
        }

        ui.note(
            root,
            "El receptor se ejecuta como servicio en primer plano: salir de los ajustes no " +
                "interrumpe la recepción AirPlay. Para detenerlo, usa \"Detener receptor\" aquí o el " +
                "botón de la pantalla principal (también está en la notificación).",
        )

        return { refreshers.forEach { it() } }
    }
}
