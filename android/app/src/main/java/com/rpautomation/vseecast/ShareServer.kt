// VseeCast — serves this device's screen and remote control to viewers on the home network.
// Everything except the page itself and /api/info needs the PIN in the X-VseeCast-Pin header.
// Copyright (c) 2026 RPautomation
package com.rpautomation.vseecast

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

/**
 *   GET  /              -> viewer page for PC browsers
 *   GET  /api/info      -> JSON (name only, no PIN needed)
 *   GET  /api/check     -> 200 if the PIN is right
 *   GET  /live.mp4      -> live fragmented MP4 (H.264 + AAC)
 *   POST /api/key?k=up  -> press a remote button
 *   POST /api/tap?x=&y= -> tap, as a fraction of the screen (0..1)
 *   POST /api/text      -> body typed into the selected text box
 *   *    /api/plan...   -> channels, timers and recording (see ShareService.planApi)
 */
class ShareServer(
    private val port: Int,
    private val pin: () -> String,
    private val hub: StreamHub,
    private val callbacks: Callbacks
) : Thread("VseeCast-Share") {

    interface Callbacks {
        fun page(): ByteArray
        fun info(): String
        /** Each returns null on success, or a message for the viewer. */
        fun key(k: String): String?
        fun tap(x: Float, y: Float): String?
        fun text(s: String): String?
        /** Channels, timers and recording: HTTP status and JSON, or null if the path is unknown. */
        fun plan(post: Boolean, path: String, body: String): Pair<Int, String>?
    }

    companion object {
        private const val MAX_WRONG = 8
        private const val LOCK_MS = 60_000L
        private const val MAX_CONNECTIONS = 24
        private const val MAX_LINE = 4096
        private const val MAX_BODY = 65_536
    }

    private class Tries(var wrong: Int, var last: Long)

    @Volatile private var serverSocket: ServerSocket? = null
    private val tries = HashMap<String, Tries>()
    private val slots = Semaphore(MAX_CONNECTIONS)
    private val open = java.util.Collections.synchronizedSet(HashSet<Socket>())

    init { isDaemon = true }

    /** Throws if the port is taken. */
    fun bind() {
        serverSocket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(this@ShareServer.port))
        }
    }

    override fun run() {
        val ss = serverSocket ?: return
        while (!ss.isClosed) {
            val c = try { ss.accept() } catch (_: IOException) { if (ss.isClosed) break else continue }
            if (!slots.tryAcquire()) { quietClose(c); continue }
            open += c
            thread(name = "VseeCast-Viewer", isDaemon = true) {
                try { handle(c) } catch (_: Exception) {} finally {
                    quietClose(c)
                    open -= c
                    slots.release()
                }
            }
        }
    }

    fun close() {
        try { serverSocket?.close() } catch (_: IOException) {}
        synchronized(open) { open.toList() }.forEach { quietClose(it) }
    }

    private fun quietClose(s: Socket) { try { s.close() } catch (_: IOException) {} }

    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = i.read()
            if (b < 0) return null
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length >= MAX_LINE) throw IOException("line too long")
            sb.append(b.toChar())
        }
    }

    private fun handle(c: Socket) {
        c.soTimeout = 8000
        c.tcpNoDelay = true
        val input = BufferedInputStream(c.getInputStream())
        val out = c.getOutputStream()
        val request = (readLine(input) ?: return).split(" ")
        if (request.size < 2) return
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) break
            if (headers.size > 60) return
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':', "").trim()
        }
        val post = request[0] == "POST"
        val path = request[1].substringBefore('?')
        val query = request[1].substringAfter('?', "").split('&').associate {
            it.substringBefore('=') to try {
                URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
            } catch (_: IllegalArgumentException) { "" }
        }

        when (path) {
            "/", "/index.html" -> return respond(out, 200, "text/html; charset=utf-8", callbacks.page())
            "/api/info" -> return json(out, 200, callbacks.info())
        }

        when (checkPin(c.inetAddress.hostAddress ?: "?", headers["x-vseecast-pin"])) {
            401 -> return message(out, 401, "Wrong PIN")
            429 -> return message(out, 429, "Too many wrong PINs. Wait a minute and try again.")
        }

        when (path) {
            "/api/check" -> message(out, 200, null)
            "/live.mp4" -> stream(c, out)
            "/api/key", "/api/tap", "/api/text" -> {
                if (!post) return message(out, 405, "Use POST")
                val err = when (path) {
                    "/api/key" -> callbacks.key(query["k"] ?: "")
                    "/api/tap" -> {
                        val x = query["x"]?.toFloatOrNull()
                        val y = query["y"]?.toFloatOrNull()
                        if (x == null || y == null || x !in 0f..1f || y !in 0f..1f) "Bad position"
                        else callbacks.tap(x, y)
                    }
                    else -> callbacks.text(readBody(input, headers) ?: return message(out, 413, "Text is too long"))
                }
                message(out, if (err == null) 200 else 409, err)
            }
            else -> {
                val body = if (post) readBody(input, headers) ?: return message(out, 413, "Too long") else ""
                val (code, reply) = callbacks.plan(post, path, body) ?: return message(out, 404, "Not found")
                json(out, code, reply)
            }
        }
    }

    private fun readBody(input: InputStream, headers: Map<String, String>): String? {
        val n = headers["content-length"]?.toIntOrNull() ?: 0
        if (n !in 0..MAX_BODY) return null
        val body = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = input.read(body, got, n - got)
            if (r < 0) throw IOException("body cut short")
            got += r
        }
        return String(body, Charsets.UTF_8)
    }

    private fun checkPin(from: String, given: String?): Int = synchronized(tries) {
        val now = System.currentTimeMillis()
        val t = tries[from]
        if (t != null && now - t.last > LOCK_MS) tries.remove(from)
        else if (t != null && t.wrong >= MAX_WRONG) return 429
        if (given == pin()) { tries.remove(from); return 200 }
        if (!given.isNullOrEmpty()) tries.getOrPut(from) { Tries(0, now) }.let { it.wrong++; it.last = now }
        return 401
    }

    private fun stream(c: Socket, out: OutputStream) {
        val viewer = hub.open()
        viewer.onDead = { quietClose(c) }
        try {
            val (codecs, header) = viewer.header()
                ?: return message(out, 503, "The screen isn't ready yet. Try again.")
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nX-Codecs: $codecs\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
            out.write(header)
            out.flush()
            while (!hub.closed && !viewer.dead) {
                viewer.take()?.let { out.write(it) }
            }
        } finally {
            viewer.close()
        }
    }

    private fun message(out: OutputStream, code: Int, error: String?) =
        json(out, code, if (error == null) "{\"ok\":true}" else "{\"ok\":false,\"error\":\"${error.replace("\"", "'")}\"}")

    private fun json(out: OutputStream, code: Int, body: String) =
        respond(out, code, "application/json; charset=utf-8", body.toByteArray(Charsets.UTF_8))

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        out.write(("HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\nContent-Type: $type\r\n" +
            "Content-Length: ${body.size}\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n" +
            "X-Frame-Options: DENY\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }
}
