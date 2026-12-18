// VseeCast — talks to the media library shared by VseeCast Sender on the PC.
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import android.net.Uri
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder

object LibraryClient {

    const val DISCOVERY_PORT = 7880

    data class Entry(val name: String, val path: String, val isFolder: Boolean, val size: Long)
    data class Server(val url: String, val name: String)

    private fun get(url: String, timeoutMs: Int = 6000): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs
        c.readTimeout = timeoutMs
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    /** True if a VseeCast library answers at this base URL (http://ip:port). */
    fun ping(base: String): Boolean = try {
        JSONObject(get("$base/api/info", 2500)).optString("app") == "VseeCastLibrary"
    } catch (_: Exception) {
        false
    }

    fun serverName(base: String): String = try {
        val info = JSONObject(get("$base/api/info", 2500))
        "${info.optString("name")} • ${info.optString("folder")}"
    } catch (_: Exception) {
        base
    }

    /** Folders first, then media files, as the PC sorted them. */
    fun list(base: String, path: String): List<Entry> {
        val json = JSONObject(get("$base/api/list?path=" + URLEncoder.encode(path, "UTF-8")))
        val out = ArrayList<Entry>()
        json.optJSONArray("folders")?.let { a ->
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out += Entry(o.getString("name"), o.getString("path"), true, 0)
            }
        }
        json.optJSONArray("files")?.let { a ->
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out += Entry(o.getString("name"), o.getString("path"), false, o.optLong("size"))
            }
        }
        return out
    }

    fun mediaUrl(base: String, path: String): String =
        base + "/media/" + path.split('/').joinToString("/") { Uri.encode(it) }

    /** Broadcast on the LAN and collect every PC that is sharing a library. */
    fun discover(timeoutMs: Int = 1500): List<Server> {
        val found = LinkedHashMap<String, Server>()
        try {
            DatagramSocket().use { s ->
                s.broadcast = true
                s.soTimeout = 300
                val msg = "VSEECAST_LIBRARY_DISCOVER".toByteArray(Charsets.UTF_8)
                val targets = LinkedHashSet<String>()
                targets += "255.255.255.255"
                NetUtil.localIpv4()?.let { targets += it.substringBeforeLast('.') + ".255" }
                for (t in targets) {
                    try {
                        s.send(DatagramPacket(msg, msg.size, InetAddress.getByName(t), DISCOVERY_PORT))
                    } catch (_: IOException) {
                    }
                }
                val buf = ByteArray(1024)
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        s.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    try {
                        val o = JSONObject(String(packet.data, 0, packet.length, Charsets.UTF_8))
                        if (o.optString("app") == "VseeCastLibrary") {
                            val url = "http://${packet.address.hostAddress}:${o.optInt("port", 8100)}"
                            found[url] = Server(url, o.optString("name", url))
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: IOException) {
        }
        return found.values.toList()
    }

    fun humanSize(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format("%.1f GB", bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> String.format("%.0f MB", bytes / (1L shl 20).toDouble())
        else -> String.format("%.0f KB", bytes / 1024.0)
    }
}
