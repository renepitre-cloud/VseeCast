// VseeCast — answers "VSEECAST_DISCOVER" broadcasts so the PC sender can find the box.
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

class DiscoveryResponder(
    private val port: Int,
    private val name: String,
    private val controlPort: Int,
    private val version: String,
    private val word: String = "VSEECAST_DISCOVER",
    private val app: String = "VseeCast"
) : Thread("VseeCast-Discovery") {

    @Volatile private var socket: DatagramSocket? = null

    init {
        isDaemon = true
    }

    override fun run() {
        try {
            val s = DatagramSocket(null)
            s.reuseAddress = true
            s.broadcast = true
            s.bind(InetSocketAddress(port))
            socket = s
            val buf = ByteArray(512)
            while (!isInterrupted) {
                val packet = DatagramPacket(buf, buf.size)
                s.receive(packet)
                val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                if (msg.startsWith(word)) {
                    val reply = JSONObject()
                        .put("app", app)
                        .put("name", name)
                        .put("port", controlPort)
                        .put("version", version)
                        .toString()
                        .toByteArray(Charsets.UTF_8)
                    s.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                }
            }
        } catch (_: IOException) {
            // Closed on shutdown.
        }
    }

    fun close() {
        interrupt()
        socket?.close()
    }
}
