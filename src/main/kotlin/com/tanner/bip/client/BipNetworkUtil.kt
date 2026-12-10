package com.tanner.bip.client

import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket

object BipNetworkUtil {

    @JvmStatic
    fun resolveLocalBindIpv4(explicitIp: String? = null, matchPattern: String? = null): String {
        val trimmedExplicit = explicitIp?.trim().orEmpty()
        if (trimmedExplicit.isNotEmpty()) {
            return trimmedExplicit
        }
        val regex = matchPattern?.trim()?.takeIf { it.isNotEmpty() }?.let {
            runCatching { Regex(it) }.getOrNull()
        }
        val candidates = listSiteLocalIpv4Addresses()
        if (regex != null) {
            candidates.firstOrNull { regex.containsMatchIn(it) }?.let { return it }
        }
        return candidates.firstOrNull()
            ?: runCatching { InetAddress.getLocalHost().hostAddress }.getOrNull()
            ?: "127.0.0.1"
    }

    @JvmStatic
    fun listSiteLocalIpv4Addresses(): List<String> {
        val list = mutableListOf<String>()
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                val name = nif.name.lowercase()
                if (name.startsWith("docker") || name.startsWith("veth") || name.startsWith("br-")) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress
                        if (addr.isSiteLocalAddress) {
                            list.add(0, ip)
                        } else {
                            list.add(ip)
                        }
                    }
                }
            }
            list.distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    @JvmStatic
    fun isLocalPortAvailable(port: Int): Boolean {
        if (port !in 1..65535) return false
        return try {
            ServerSocket().use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress("127.0.0.1", port))
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    @JvmStatic
    fun findAvailablePortFrom(startPort: Int, maxAttempts: Int = 100): Int {
        var port = startPort.coerceIn(1024, 65500)
        repeat(maxAttempts) {
            if (isLocalPortAvailable(port)) {
                return port
            }
            port++
        }
        return ServerSocket(0).use { it.localPort }
    }
}
