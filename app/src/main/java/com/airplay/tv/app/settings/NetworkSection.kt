package com.airplay.tv.app.settings

import android.widget.LinearLayout
import com.airplay.tv.core.ReceiverStatus

/** "Red" section: live receiver/network status plus the editable AirPlay display name. */
internal object NetworkSection {

    fun build(activity: SettingsActivity, ui: SettingsUi, root: LinearLayout): () -> Unit {
        ui.sectionHeader(
            root,
            "Red",
            "Dirección del receptor, estado de Bonjour y conexión de la sesión AirPlay.",
        )

        val prefs = activity.prefs
        val refreshers = ArrayList<() -> Unit>()

        val connection = ui.card(root, "CONEXIÓN")
        val ipValue = ui.infoRow(connection, "Dirección IP")
        val portValue = ui.infoRow(connection, "Puerto de control")
        val serverValue = ui.infoRow(connection, "Servidor AirPlay")
        val bonjourValue = ui.infoRow(connection, "Anuncio Bonjour (mDNS)")
        val sessionValue = ui.infoRow(connection, "Sesión")
        val clientValue = ui.infoRow(connection, "Cliente")
        val clientAddressValue = ui.infoRow(connection, "Dirección del cliente")
        val phaseValue = ui.infoRow(connection, "Fase del protocolo")

        refreshers += {
            val receiver = ReceiverStatus.current
            ipValue.text = receiver.localIp
            portValue.text = receiver.port.toString()
            serverValue.text = when {
                receiver.serverRunning -> "Escuchando"
                receiver.lastError != null -> "Error"
                else -> "Detenido"
            }
            bonjourValue.text = when {
                receiver.advertising -> "Anunciado"
                receiver.advertisementDetail.isNotEmpty() -> receiver.advertisementDetail
                else -> "No anunciado"
            }
            sessionValue.text = when {
                receiver.session.mirroring -> "Espejando pantalla"
                receiver.session.connected -> "Conectada"
                else -> "Inactiva"
            }
            clientValue.text = receiver.session.clientName ?: receiver.session.clientAddress ?: "—"
            clientAddressValue.text = receiver.session.clientAddress ?: "—"
            phaseValue.text = receiver.session.phase
        }

        val identity = ui.card(root, "IDENTIDAD DEL RECEPTOR")
        lateinit var nameRow: SettingsUi.ChoiceRow
        nameRow = ui.choiceRow(
            identity,
            "Nombre del receptor",
            "Es el nombre que aparece en el menú AirPlay/Duplicar pantalla de macOS.",
            prefs.receiverName,
        ) {
            ui.showInputDialog(
                title = "Nombre del receptor",
                subtitle = "Este nombre se anuncia por Bonjour como destino AirPlay.",
                initialValue = prefs.receiverName,
                hint = "Nombre visible en AirPlay",
            ) { newName ->
                if (newName.isEmpty()) {
                    ui.toast("El nombre no puede estar vacío")
                } else {
                    prefs.receiverName = newName
                    nameRow.setValue(prefs.receiverName)
                    ui.toast("Nombre aplicado: re-anunciado en Bonjour al instante")
                }
            }
        }
        refreshers += { nameRow.setValue(prefs.receiverName) }

        ui.actionRow(
            identity,
            "Reiniciar receptor",
            "Cierra y vuelve a abrir el servidor y el anuncio Bonjour.",
        ) {
            activity.restartReceiver()
        }

        ui.note(
            root,
            "El nombre se aplica al instante: Bonjour se re-anuncia solo, sin reiniciar. " +
                "El puerto de control es 7000 (u otro libre automáticamente si está ocupado).",
        )

        return { refreshers.forEach { it() } }
    }
}
