package fr.kakito.hacamerasatellite.system

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Finds the phone's LAN IPv4 address so the HTTP servers can bind to the
 * LAN interface specifically (never a wildcard, never a public address).
 */
object NetworkInfo {

    data class LanAddress(val ip: String, val interfaceName: String)

    fun findLanIpv4(): LanAddress? {
        // Prefer wlan*, then eth*, then anything else private/non-loopback.
        val candidates = mutableListOf<LanAddress>()
        val ifaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        for (iface in ifaces) {
            if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
            for (addr in iface.inetAddresses?.toList() ?: emptyList()) {
                if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                candidates += LanAddress(addr.hostAddress ?: continue, iface.name)
            }
        }
        return candidates.firstOrNull { it.interfaceName.startsWith("wlan") }
            ?: candidates.firstOrNull { it.interfaceName.startsWith("eth") }
            ?: candidates.firstOrNull()
    }

    fun toInetAddress(ip: String): InetAddress = InetAddress.getByName(ip).also {
        require(it is Inet4Address || ip == "127.0.0.1") { "not an IPv4 LAN address: $ip" }
    }
}
