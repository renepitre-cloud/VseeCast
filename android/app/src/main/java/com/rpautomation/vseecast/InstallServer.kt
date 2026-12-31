// VseeCast — lets your PC add apps to the box and see a debug panel.
// Runs its own HTTP server. The page and /api/info are open; everything that
// changes the box (install, open, uninstall) needs the PIN in the
// X-VseeCast-Pin header, the same PIN the box shows for sharing.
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
 *   GET  /                       -> manage/debug page for PC browsers
 *   GET  /api/info               -> JSON device info (no PIN)
 *   GET  /api/apps               -> JSON list of apps on the box (PIN)
 *   GET  /api/log                -> VseeCast's own recent log (PIN)
 *   POST /api/install?name=x.apk -> body is the APK; box shows Install prompt (PIN)
 *   POST /api/open?pkg=...       -> launch that app on the box (PIN)
 *   POST /api/uninstall?pkg=...  -> box shows the Uninstall prompt (PIN)
 */
class InstallServer(
    private val port: Int,
    private val pin: () -> String,
    private val callbacks: Callbacks
) : Thread("VseeCast-Install") {

    interface Callbacks {
        fun page(): ByteArray
        fun info(): String
        fun apps(): String
        fun log(): String
        /** Reads exactly [size] bytes of an APK from [input]. null on success, else an error. */
        fun install(name: String, size: Long, input: InputStream): String?
        fun open(pkg: String): String?
        fun uninstall(pkg: String): String?
    }

    companion object {
        private const val MAX_WRONG = 8
        private const val LOCK_MS = 60_000L
        private const val MAX_CONNECTIONS = 8
        private const val MAX_LINE = 4096
        // Big enough for a large APK upload.
        private const val MAX_APK = 600L * 1024 * 1024
    }

    private class Tries(var wrong: Int, var last: Long)

    @Volatile private var serverSocket: ServerSocket? = null
    private val tries = HashMap<String, Tries>()
    private val slots = Semaphore(MAX_CONNECTIONS)
    private val open = java.util.Collections.synchronizedSet(HashSet<Socket>())

    init { isDaemon = true }

    override fun run() {
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port))
            serverSocket = ss
            while (!ss.isClosed) {
                val c = try { ss.accept() } catch (_: IOException) { if (ss.isClosed) break else continue }
                if (!slots.tryAcquire()) { quietClose(c); continue }
                open += c
                thread(name = "VseeCast-Install-Conn", isDaemon = true) {
                    try { handle(c) } catch (_: Exception) {} finally {
                        quietClose(c); open -= c; slots.release()
                    }
                }
            }
        } catch (_: IOException) {
            // Closed on shutdown.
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
            if (b < 0) return if (sb.isEmpty()) null else sb.toString().trimEnd('\r')
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length >= MAX_LINE) throw IOException("line too long")
            sb.append(b.toChar())
        }
    }

    private fun handle(c: Socket) {
        // Installs can take a while over Wi-Fi, so be generous.
        c.soTimeout = 120_000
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
            401 -> { drain(input, headers); return message(out, 401, "Wrong PIN") }
            429 -> { drain(input, headers); return message(out, 429, "Too many wrong PINs. Wait a minute and try again.") }
        }

        when (path) {
            "/api/apps" -> json(out, 200, callbacks.apps())
            "/api/log" -> respond(out, 200, "text/plain; charset=utf-8", callbacks.log().toByteArray(Charsets.UTF_8))
            "/api/install" -> {
                if (!post) return message(out, 405, "Use POST")
                val size = headers["content-length"]?.toLongOrNull() ?: return message(out, 411, "Length needed")
                if (size <= 0 || size > MAX_APK) return message(out, 413, "APK too large")
                val name = (query["name"] ?: "app.apk").take(80)
                val err = try { callbacks.install(name, size, input) }
                    catch (e: Exception) { e.message ?: "install failed" }
                message(out, if (err == null) 200 else 409, err)
            }
            "/api/open", "/api/uninstall" -> {
                if (!post) return message(out, 405, "Use POST")
                val pkg = query["pkg"] ?: return message(out, 400, "No app given")
                val err = if (path == "/api/open") callbacks.open(pkg) else callbacks.uninstall(pkg)
                message(out, if (err == null) 200 else 409, err)
            }
            else -> message(out, 404, "Not found")
        }
    }

    /** Throw away an unread body so the socket closes cleanly after a rejected request. */
    private fun drain(input: InputStream, headers: Map<String, String>) {
        val n = headers["content-length"]?.toLongOrNull() ?: return
        var left = n.coerceAtMost(MAX_APK)
        val buf = ByteArray(65536)
        while (left > 0) {
            val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) break
            left -= r
        }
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

    private fun message(out: OutputStream, code: Int, error: String?) =
        json(out, code, if (error == null) "{\"ok\":true}" else "{\"ok\":false,\"error\":\"${error.replace("\"", "'")}\"}")

    private fun json(out: OutputStream, code: Int, body: String) =
        respond(out, code, "application/json; charset=utf-8", body.toByteArray(Charsets.UTF_8))

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        out.write(("HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\nContent-Type: $type\r\n" +
            "Content-Length: ${body.size}\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n" +
            "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }
}
