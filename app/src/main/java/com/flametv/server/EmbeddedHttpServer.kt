package com.flametv.server

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.concurrent.thread

/**
 * Minimal HTTP file server built into FlameTV: directory listings in the same
 * relative-href format as `python3 -m http.server` (which VirtualFolderCrawler
 * already understands) plus single-Range file serving so Media3 can stream and
 * seek. Thread-per-connection; only ever serves files under [root].
 */
class EmbeddedHttpServer(
    private val root: File,
    private val port: Int,
    private val bindAddress: java.net.InetAddress? = null
) {

    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null

    fun start() {
        if (running) return
        running = true
        thread(name = "flametv-http") {
            try {
                // Bind to the LAN/Wi-Fi address only (never 0.0.0.0): the
                // library must not be reachable from outside the home network.
                val ss = if (bindAddress != null) ServerSocket(port, 50, bindAddress) else ServerSocket(port)
                serverSocket = ss
                while (running) {
                    try {
                        val client = ss.accept()
                        thread { handle(client) }
                    } catch (e: Exception) {
                        if (running) throw e
                    }
                }
            } catch (e: Exception) {
                running = false
            }
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            // already closed
        }
        serverSocket = null
    }

    private fun handle(client: Socket) {
        try {
            client.use { c ->
                c.soTimeout = 20_000
                serve(c)
            }
        } catch (e: Exception) {
            // client went away mid-stream; not fatal
        }
    }

    private fun serve(client: Socket) {
        val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
        val requestLine = reader.readLine() ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) return
        val method = parts[0].uppercase()
        val rawPath = parts[1].substringBefore('?')
        var range: String? = null
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Range:", ignoreCase = true)) {
                range = line.substringAfter(':').trim()
            }
        }

        val decoded = try {
            URLDecoder.decode(rawPath, "UTF-8")
        } catch (e: Exception) {
            rawPath
        }
        val rel = decoded.trimStart('/')
        val rootCanon = root.canonicalFile
        val target = File(rootCanon, rel).canonicalFile
        val out = BufferedOutputStream(client.getOutputStream())

        fun sendHead(code: Int, reason: String, contentType: String, length: Long, extra: Map<String, String> = emptyMap()) {
            val sb = StringBuilder()
            sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            sb.append("Content-Type: ").append(contentType).append("\r\n")
            sb.append("Content-Length: ").append(length).append("\r\n")
            sb.append("Accept-Ranges: bytes\r\n")
            sb.append("Connection: close\r\n")
            for ((k, v) in extra) {
                sb.append(k).append(": ").append(v).append("\r\n")
            }
            sb.append("\r\n")
            out.write(sb.toString().toByteArray(Charsets.UTF_8))
        }

        fun sendText(code: Int, reason: String, body: String) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            sendHead(code, reason, "text/plain; charset=utf-8", bytes.size.toLong())
            if (method != "HEAD") out.write(bytes)
            out.flush()
        }

        if (!target.path.startsWith(rootCanon.path)) {
            sendText(403, "Forbidden", "Forbidden")
            return
        }
        if (!target.exists()) {
            sendText(404, "Not Found", "Not Found")
            return
        }
        if (target.isDirectory) {
            sendListing(out, target, method)
            return
        }

        val len = target.length()
        var start = 0L
        var end = len - 1
        var partial = false
        val r = range
        if (r != null && r.startsWith("bytes=")) {
            val spec = r.removePrefix("bytes=").substringBefore(',')
            val a = spec.substringBefore('-')
            val b = spec.substringAfter('-', "")
            if (a.isEmpty()) {
                val n = b.toLongOrNull() ?: 0L
                if (n in 1..len) {
                    start = len - n
                    partial = true
                }
            } else {
                val s = a.toLongOrNull()
                if (s != null) {
                    start = s
                    if (b.isNotEmpty()) end = b.toLongOrNull() ?: end
                    partial = true
                }
            }
        }
        if (partial && (start < 0 || start >= len || end < start)) {
            val extra = mapOf("Content-Range" to "bytes */$len")
            sendHead(416, "Range Not Satisfiable", "text/plain; charset=utf-8", 0, extra)
            out.flush()
            return
        }
        if (partial) end = minOf(end, len - 1)

        val mime = when (target.extension.lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "ts", "m2ts" -> "video/mp2t"
            "srt", "vtt", "ass", "ssa", "sub" -> "text/plain; charset=utf-8"
            else -> "application/octet-stream"
        }
        val extra = if (partial) mapOf("Content-Range" to "bytes $start-$end/$len") else emptyMap()
        if (partial) {
            sendHead(206, "Partial Content", mime, end - start + 1, extra)
        } else {
            sendHead(200, "OK", mime, len)
        }
        if (method == "HEAD") {
            out.flush()
            return
        }
        RandomAccessFile(target, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(64 * 1024)
            var remaining = end - start + 1
            while (remaining > 0) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val read = raf.read(buf, 0, toRead)
                if (read < 0) break
                out.write(buf, 0, read)
                remaining -= read
            }
        }
        out.flush()
    }

    private fun sendListing(out: BufferedOutputStream, dir: File, method: String) {
        val entries = dir.listFiles()?.sortedWith(
            compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() }
        ) ?: emptyList()
        val sb = StringBuilder()
        sb.append("<!DOCTYPE html><html><head><title>Index</title><meta charset=\"utf-8\"></head><body><h1>Index</h1><ul>\n")
        for (entry in entries) {
            val href = URLEncoder.encode(entry.name, "UTF-8").replace("+", "%20") +
                if (entry.isDirectory) "/" else ""
            val label = entry.name
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            sb.append("<li><a href=\"").append(href).append("\">").append(label).append("</a></li>\n")
        }
        sb.append("</ul></body></html>\n")
        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
        val head = StringBuilder()
        head.append("HTTP/1.1 200 OK\r\n")
        head.append("Content-Type: text/html; charset=utf-8\r\n")
        head.append("Content-Length: ").append(bytes.size).append("\r\n")
        head.append("Accept-Ranges: bytes\r\n")
        head.append("Connection: close\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.UTF_8))
        if (method != "HEAD") out.write(bytes)
        out.flush()
    }
}
