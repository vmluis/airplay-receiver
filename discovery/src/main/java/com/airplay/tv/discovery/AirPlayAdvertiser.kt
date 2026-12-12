package com.airplay.tv.discovery

import android.content.Context
import android.net.wifi.WifiManager
import com.airplay.tv.core.AirPlayConstants
import com.airplay.tv.core.Logs
import com.airplay.tv.core.NetworkUtils
import com.airplay.tv.core.ReceiverIdentity
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

/**
 * Publishes the receiver on every usable local network as an AirPlay display using Bonjour
 * (mDNS). JmDNS is used directly (instead of Android's NsdManager) because AirPlay needs exact
 * TXT record bytes to be echoed in GET /info?txtAirPlay and precise control of the feature
 * bitmask.
 *
 * One JmDNS instance is created per network interface. This is what makes a "direct"
 * connection possible: the receiver is visible on Wi-Fi and on a wired Ethernet link at the
 * same time, so a Mac/iPad connected through a USB-Ethernet cable (link-local or manual IPs,
 * no router involved) discovers it exactly like on the home network.
 */
class AirPlayAdvertiser(
    context: Context,
    private val identity: ReceiverIdentity,
    private val port: Int = AirPlayConstants.AIRPLAY_PORT,
) {

    sealed class State {
        data object Stopped : State()
        data object Starting : State()
        data class Advertising(
            val serviceName: String,
            val ipAddress: String?,
            val hostName: String?,
            val addresses: List<String> = listOfNotNull(ipAddress),
        ) : State()
        data class Error(val message: String) : State()
    }

    private class Instance(
        val interfaceName: String,
        val address: String,
        val jmdns: JmDNS,
        val serviceInfo: ServiceInfo,
    )

    private val appContext = context.applicationContext
    private val stateListeners = CopyOnWriteArrayList<(State) -> Unit>()

    @Volatile private var state: State = State.Stopped
    private val instances = ArrayList<Instance>()
    private var multicastLock: WifiManager.MulticastLock? = null

    val currentState: State get() = state

    /** TXT record data exactly as announced, needed by the /info?txtAirPlay response. */
    fun airplayTxtRecordBytes(): ByteArray = buildTxtRdata(airplayTxtProperties())

    fun airplayTxtProperties(): Map<String, String> = txtProperties(identity)

    @Synchronized
    fun start() {
        if (instances.isNotEmpty()) return
        publish(State.Starting)
        try {
            acquireMulticastLock()
            val interfaces = NetworkUtils.allLocalIpv4()
            if (interfaces.isEmpty()) {
                publish(State.Error("No hay ninguna interfaz de red con IPv4"))
                return
            }
            val hostName = buildHostName(identity.name)
            for ((interfaceName, address) in interfaces) {
                try {
                    val inet = InetAddress.getByName(address)
                    val jm = JmDNS.create(inet, hostName)
                    val info = ServiceInfo.create(
                        AirPlayConstants.AIRPLAY_SERVICE_TYPE,
                        identity.normalizedName(),
                        port,
                        0,
                        0,
                        airplayTxtProperties(),
                    )
                    jm.registerService(info)
                    instances += Instance(interfaceName, address, jm, info)
                    Logs.i("Discovery", "Advertising on $interfaceName ($address:$port) host=$hostName")
                } catch (t: Throwable) {
                    Logs.w("Discovery", "Cannot advertise on $interfaceName ($address): ${t.message}")
                }
            }
            if (instances.isEmpty()) {
                publish(State.Error("No se pudo anunciar en ninguna interfaz"))
                stopInternal()
                return
            }
            val addresses = instances.map { it.address }
            publish(
                State.Advertising(
                    serviceName = identity.normalizedName(),
                    ipAddress = addresses.firstOrNull(),
                    hostName = instances.first().jmdns.hostName,
                    addresses = addresses,
                ),
            )
            Logs.i(
                "Discovery",
                "Advertising '${identity.normalizedName()}' on ${addresses.joinToString()}:$port " +
                    "with features ${AirPlayConstants.featuresTxt()}",
            )
        } catch (t: Throwable) {
            Logs.e("Discovery", "Failed to advertise AirPlay service", t)
            stopInternal()
            publish(State.Error(t.message ?: t.javaClass.simpleName))
        }
    }

    @Synchronized
    fun stop() {
        stopInternal()
        publish(State.Stopped)
    }

    private fun stopInternal() {
        for (instance in instances) {
            runCatching { instance.jmdns.unregisterService(instance.serviceInfo) }
            runCatching { instance.jmdns.close() }
        }
        instances.clear()
        releaseMulticastLock()
    }

    fun addListener(listener: (State) -> Unit) {
        stateListeners.addIfAbsent(listener)
        listener(state)
    }

    fun removeListener(listener: (State) -> Unit) {
        stateListeners.remove(listener)
    }

    private fun publish(newState: State) {
        state = newState
        for (listener in stateListeners) {
            runCatching { listener(newState) }
        }
    }

    private fun acquireMulticastLock() {
        runCatching {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lock = wifi.createMulticastLock("airplay-mdns").apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }.onFailure { Logs.w("Discovery", "MulticastLock unavailable: ${it.message}") }
    }

    private fun releaseMulticastLock() {
        runCatching { multicastLock?.release() }
        multicastLock = null
    }

    private fun buildHostName(name: String): String {
        val sanitized = name.replace(Regex("[^A-Za-z0-9-]"), "-").trim('-').ifEmpty { "AirPlayReceiver" }
        return "$sanitized.local"
    }

    companion object {
        /** TXT properties announced for the _airplay._tcp service, in stable order. */
        fun txtProperties(identity: ReceiverIdentity): Map<String, String> = linkedMapOf(
            "deviceid" to identity.deviceId,
            "features" to AirPlayConstants.featuresTxt(),
            "pw" to "false",
            "flags" to AirPlayConstants.STATUS_FLAGS,
            "model" to AirPlayConstants.DEVICE_MODEL,
            "pk" to identity.pkHex,
            "pi" to AirPlayConstants.PAIRING_IDENTITY,
            "srcvers" to AirPlayConstants.SOURCE_VERSION,
            "vv" to AirPlayConstants.AIRPLAY_VV,
        )

        /** Serializes the TXT properties into DNS TXT RDATA (length prefixed key=value entries). */
        fun buildTxtRdata(properties: Map<String, String>): ByteArray {
            val out = ByteArrayOutputStream()
            for ((key, value) in properties) {
                val entry = "$key=$value".toByteArray(Charsets.UTF_8)
                require(entry.size <= 255) { "TXT entry too long: $key" }
                out.write(entry.size)
                out.write(entry)
            }
            return out.toByteArray()
        }
    }
}
