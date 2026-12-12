package com.airplay.tv.core

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

object NetworkUtils {

    /** Returns the first non-loopback IPv4 address of an up interface, preferring Wi-Fi. */
    fun localIpv4(): String? {
        val candidates = ArrayList<Pair<String, String>>()
        runCatching {
            for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp || nif.isLoopback) continue
                for (address in Collections.list(nif.inetAddresses)) {
                    if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                        candidates += nif.name to address.hostAddress.orEmpty()
                    }
                }
            }
        }
        if (candidates.isEmpty()) return null
        val preferred = candidates.firstOrNull { (nif, _) ->
            nif.startsWith("wlan") || nif.startsWith("en") || nif.startsWith("eth")
        }
        return (preferred ?: candidates.first()).second
    }

    fun interfaceNameFor(ip: String): String? = runCatching {
        for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
            for (address in Collections.list(nif.inetAddresses)) {
                if (address.hostAddress == ip) return nif.name
            }
        }
        null
    }.getOrNull()

    fun localAddress(): InetAddress? = localIpv4()?.let { runCatching { InetAddress.getByName(it) }.getOrNull() }

    /**
     * Every usable IPv4 address of an up, non-loopback interface, ordered by preference:
     * wired Ethernet first (most stable, enables a direct cable link), then Wi-Fi, then others.
     * Advertising on all of them lets a Mac reach the TV over a direct Ethernet cable, a phone
     * hotspot or the home LAN at the same time.
     */
    fun allLocalIpv4(): List<Pair<String, String>> {
        val result = ArrayList<Pair<String, String>>()
        runCatching {
            for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp || nif.isLoopback) continue
                for (address in Collections.list(nif.inetAddresses)) {
                    if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                        result += nif.name to address.hostAddress.orEmpty()
                    }
                }
            }
        }
        return result.sortedBy { (nif, _) ->
            when {
                nif.startsWith("eth") -> 0
                nif.startsWith("wlan") -> 1
                nif.startsWith("en") -> 2
                else -> 3
            }
        }
    }

    fun isPrivateIpv4(ip: String): Boolean {
        val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return false
        return when {
            parts[0] == 10 -> true
            parts[0] == 172 && parts[1] in 16..31 -> true
            parts[0] == 192 && parts[1] == 168 -> true
            else -> false
        }
    }
}
