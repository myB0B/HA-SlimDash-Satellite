package com.slimdash.satellite

import java.io.Closeable
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

/**
 * Gives Android's media player the HTTPS media it cannot fetch itself: on Android 4.4 it knows nothing newer than
 * TLS 1.1, and it never knows the certificates accepted in the app. The app makes the HTTPS connection, with the
 * same checks as for SlimDash ([Certs]; [ModernTls] on Android 4.4), and passes the media on over the loopback interface, as it arrives.
 */
class HttpsRelay(private val warn: (String) -> Unit) : Closeable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val media = ConcurrentHashMap<String, String>()

    init {
        thread(name = "https-relay", isDaemon = true) {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (_: IOException) { break }
                thread(name = "https-relay-media", isDaemon = true) { serve(s) }
            }
        }
    }

    /** The local address of [url]; only who knows it can read the media. */
    fun address(url: String): String {
        val path = "/" + UUID.randomUUID()
        media[path] = url
        return "http://127.0.0.1:${server.localPort}$path"
    }

    fun forget(address: String) { media.remove(address.substring(address.lastIndexOf('/'))) }

    override fun close() { try { server.close() } catch (_: IOException) {} }

    private fun serve(socket: Socket) {
        var c: HttpURLConnection? = null
        try {
            socket.soTimeout = TIMEOUT_MS
            val lines = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val path = lines.readLine()?.split(' ')?.getOrNull(1) ?: return
            var range: String? = null
            while (true) {
                val l = lines.readLine() ?: return
                if (l.isEmpty()) break
                if (l.startsWith("range:", ignoreCase = true)) range = l.substringAfter(':').trim()
            }
            val out = socket.getOutputStream()
            val url = media[path]
            if (url == null) {
                out.write("HTTP/1.0 404 Not Found\r\n\r\n".toByteArray())
                return
            }
            c = URL(url).openConnection() as HttpURLConnection
            if (c is HttpsURLConnection) Certs.prepare(c)
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.setRequestProperty("Accept-Encoding", "identity")
            range?.let { c.setRequestProperty("Range", it) }
            val code = try { c.responseCode } catch (e: IOException) {
                warn("Speaker: ${url.substringBefore('?')}: $e")
                out.write("HTTP/1.0 502 Bad Gateway\r\n\r\n".toByteArray())
                return
            }
            val head = StringBuilder("HTTP/1.0 $code Media\r\nConnection: close\r\n")
            for (h in listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges"))
                c.getHeaderField(h)?.let { head.append("$h: $it\r\n") }
            out.write(head.append("\r\n").toString().toByteArray(Charsets.ISO_8859_1))
            if (code < 400) c.inputStream.use { it.copyTo(out) }
            out.flush()
        } catch (_: IOException) { // the player closed the connection, or the server did
        } finally {
            c?.disconnect()
            try { socket.close() } catch (_: IOException) {}
        }
    }

    private companion object { const val TIMEOUT_MS = 30_000 }
}
