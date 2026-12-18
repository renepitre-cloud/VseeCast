// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import java.net.Inet4Address
import java.net.NetworkInterface

object NetUtil {
    /** The box's LAN IPv4 address, preferring Ethernet, then Wi-Fi. */
    fun localIpv4(): String? {
        return try {
            val candidates = NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .flatMap { nif ->
                    nif.inetAddresses.toList()
                        .filterIsInstance<Inet4Address>()
                        .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                        .map { nif.name to it.hostAddress }
                }
            val preferred = candidates.firstOrNull { it.first.startsWith("eth") }
                ?: candidates.firstOrNull { it.first.startsWith("wlan") }
                ?: candidates.firstOrNull()
            preferred?.second
        } catch (_: Exception) {
            null
        }
    }
}
