// VseeCast — finds and controls a device that is sharing its screen.
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL

object ShareClient {

    const val PIN_HEADER = "X-VseeCast-Pin"

    data class Box(val host: String, val name: String)
    class Reply(val code: Int, val error: String?)

    fun base(host: String) = "http://$host:${ShareService.PORT}"

    fun request(host: String, path: String, pin: String, method: String = "GET", body: String? = null): Reply {
        val c = URL(base(host) + path).openConnection() as HttpURLConnection
        c.connectTimeout = 3000
        c.readTimeout = 4000
        c.requestMethod = method
        c.setRequestProperty(PIN_HEADER, pin)
        try {
            if (method == "POST") {
                val b = (body ?: "").toByteArray(Charsets.UTF_8)
                c.doOutput = true
                c.setFixedLengthStreamingMode(b.size)
                c.outputStream.use { it.write(b) }
            }
            val code = c.responseCode
            val text = (if (code == 200) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            val error = if (code == 200) null else try { JSONObject(text).optString("error", "HTTP $code") }
                catch (_: Exception) { "HTTP $code" }
            return Reply(code, error)
        } finally {
            c.disconnect()
        }
    }

    fun discover(timeoutMs: Int = 2000): List<Box> {
        val found = LinkedHashMap<String, Box>()
        val own = NetUtil.localIpv4()
        try {
            DatagramSocket().use { s ->
                s.broadcast = true
                s.soTimeout = 300
                val msg = ShareService.DISCOVERY_WORD.toByteArray(Charsets.UTF_8)
                val targets = linkedSetOf("255.255.255.255")
                own?.let { targets += it.substringBeforeLast('.') + ".255" }
                val buf = ByteArray(1024)
                val end = System.currentTimeMillis() + timeoutMs
                var nextSend = 0L
                while (System.currentTimeMillis() < end) {
                    if (System.currentTimeMillis() >= nextSend) {
                        nextSend = System.currentTimeMillis() + 700
                        for (t in targets) try {
                            s.send(DatagramPacket(msg, msg.size, InetAddress.getByName(t), ShareService.DISCOVERY_PORT))
                        } catch (_: IOException) {
                        }
                    }
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (_: SocketTimeoutException) { continue }
                    val host = p.address.hostAddress ?: continue
                    try {
                        val o = JSONObject(String(p.data, 0, p.length, Charsets.UTF_8))
                        if (o.optString("app") == ShareService.APP_ID && host != own)
                            found[host] = Box(host, o.optString("name", host))
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: IOException) {
        }
        return found.values.toList()
    }
}
