// VseeCast — tiny HTTP control server the PC sender talks to.
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import kotlin.concurrent.thread

/**
 * Endpoints (GET or POST, parameters in the query string):
 *   /info  or /status      -> JSON status of the receiver
 *   /play?url=<stream url> -> start playing that stream
 *   /stop                  -> stop playback
 *   /library?url=<base>    -> open the PC media library at http://<pc>:<port>
 */
class ControlServer(
    private val port: Int,
    private val callbacks: Callbacks
) : Thread("VseeCast-Control") {

    interface Callbacks {
        /** Returns null on success, or an error message. */
        fun play(url: String): String?
        fun stop()
        /** Returns null on success, or an error message. */
        fun library(url: String): String?
        fun status(): String
    }

    @Volatile private var serverSocket: ServerSocket? = null

    init {
        isDaemon = true
    }

    override fun run() {
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port))
            serverSocket = ss
            while (!isInterrupted) {
                val client = ss.accept()
                thread(name = "VseeCast-Client", isDaemon = true) { handle(client) }
            }
        } catch (_: IOException) {
            // Socket closed on shutdown.
        }
    }

    fun close() {
        interrupt()
        try { serverSocket?.close() } catch (_: IOException) {}
    }

    private fun handle(socket: Socket) {
        try {
            socket.use { c ->
                c.soTimeout = 5000
                val reader = BufferedReader(InputStreamReader(c.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                // Skip the headers; everything we need is in the query string.
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val target = parts[1]
                val path = target.substringBefore('?')
                val query = parseQuery(target.substringAfter('?', ""))

                val (code, body) = when (path) {
                    "/", "/info", "/status" -> 200 to callbacks.status()
                    "/play" -> {
                        val url = query["url"]
                        if (url.isNullOrBlank()) {
                            400 to error("missing url")
                        } else {
                            val err = callbacks.play(url)
                            if (err == null) 200 to ok() else 409 to error(err)
                        }
                    }
                    "/library" -> {
                        val url = query["url"]
                        if (url.isNullOrBlank()) {
                            400 to error("missing url")
                        } else {
                            val err = callbacks.library(url)
                            if (err == null) 200 to ok() else 409 to error(err)
                        }
                    }
                    "/stop" -> {
                        callbacks.stop()
                        200 to ok()
                    }
                    else -> 404 to error("not found")
                }
                respond(c, code, body)
            }
        } catch (_: Exception) {
            // Bad client; ignore.
        }
    }

    private fun respond(c: Socket, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"; 400 -> "Bad Request"; 404 -> "Not Found"; 409 -> "Conflict"; else -> "Error"
        }
        val header = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        val out = c.getOutputStream()
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun ok() = JSONObject().put("ok", true).toString()
    private fun error(msg: String) = JSONObject().put("ok", false).put("error", msg).toString()

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        val map = HashMap<String, String>()
        for (pair in q.split('&')) {
            if (pair.isEmpty()) continue
            val k = pair.substringBefore('=')
            val v = pair.substringAfter('=', "")
            try {
                map[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
            } catch (_: Exception) {
            }
        }
        return map
    }
}
