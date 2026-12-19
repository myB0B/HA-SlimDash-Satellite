package com.slimdash.satellite

import android.util.Base64
import com.slimdash.satellite.esphome.LogLevel
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.Collections
import java.util.Random

/**
 * The camera as a live video on rtsp://<device>:8554/video: H.264, and AAC sound when it is allowed. Read by VLC,
 * Frigate, go2rtc and Home Assistant, over TCP or UDP. No password, not encrypted: anyone on the local network can
 * watch. Nothing is encoded while nobody watches.
 */
class RtspServer(
    private val log: (LogLevel, String) -> Unit,
    /** Sample rate of the sound, or null for a video without sound. */
    private val soundRate: () -> Int?,
    private val askKeyFrame: () -> Unit,
    private val onViewers: (Int) -> Unit,
) {
    private var server: ServerSocket? = null
    private val clients = Collections.synchronizedSet(HashSet<Client>())

    /** Parameter sets of the running encoder: a viewer needs them before the first picture. */
    private val headLock = Object()
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    /** Wall clock of the timestamps, the same for picture and sound. */
    private val epochUs = System.currentTimeMillis() * 1000 - System.nanoTime() / 1000

    val watched: Boolean get() = count() > 0
    private fun count() = synchronized(clients) { clients.count { it.watching } }

    /** Throws when the port is taken. Not on the main thread, like [stop]. */
    fun start() {
        if (server != null) return
        val s = ServerSocket()
        try {
            s.reuseAddress = true
            s.bind(InetSocketAddress(PORT))
        } catch (e: IOException) {
            s.close()
            throw e
        }
        server = s
        Thread({ accept(s) }, "rtsp-accept").start()
        log(LogLevel.INFO, "Video on (RTSP, port $PORT)")
    }

    fun stop() {
        val s = server ?: return
        server = null
        try { s.close() } catch (_: IOException) {}
        disconnectAll()
        log(LogLevel.INFO, "Video off")
    }

    /** The video changes (size, sound): viewers come back and read its new description. */
    fun disconnectAll() = synchronized(clients) { clients.toList() }.forEach { it.close() }

    /** The encoder stopped: its parameter sets are no longer true. */
    fun forget() = synchronized(headLock) { sps = null; pps = null }

    // ---- Pictures and sound (threads of the encoders) ----

    /** A coded picture (track 0, in NAL units) or sound frame (track 1). */
    private class Piece(val track: Int, val parts: List<ByteArray>, val key: Boolean, val ptsUs: Long)

    fun video(nals: List<ByteArray>, key: Boolean, ptsUs: Long) {
        val head = ArrayList<ByteArray>()
        synchronized(headLock) {
            for (n in nals) when (n[0].toInt() and 0x1F) { 7 -> sps = n; 8 -> pps = n }
            if (sps != null && pps != null) headLock.notifyAll()
            if (key) { sps?.let { head.add(it) }; pps?.let { head.add(it) } }
        }
        val picture = nals.filter { n -> (n[0].toInt() and 0x1F).let { it != 7 && it != 8 } }
        if (picture.isNotEmpty()) send(Piece(0, head + picture, key, ptsUs))
    }

    fun sound(aac: ByteArray, ptsUs: Long) = send(Piece(1, listOf(aac), false, ptsUs))

    private fun send(piece: Piece) = synchronized(clients) { clients.toList() }.forEach { it.offer(piece) }

    // ---- Connections ----

    private fun accept(s: ServerSocket) {
        while (server === s) {
            val socket = try { s.accept() } catch (_: IOException) { break }
            if (clients.size >= MAX_CONNECTIONS) { try { socket.close() } catch (_: IOException) {}; continue }
            val client = Client(socket)
            clients.add(client)
            Thread({ client.run() }, "rtsp-client").start()
            if (server !== s) client.close() // stopped meanwhile
        }
    }

    /** One track for one viewer. */
    private class Track(val rate: Int, val payload: Int) {
        var channel = 0
        var rtp: DatagramSocket? = null
        var rtcp: DatagramSocket? = null
        var rtpTo: InetSocketAddress? = null
        var rtcpTo: InetSocketAddress? = null
        val ssrc = Random().nextInt()
        var sequence = Random().nextInt(0x8000)
        var packets = 0
        var bytes = 0
        var reportAt = 0L
    }

    private inner class Client(private val socket: Socket) {
        private val from = socket.inetAddress.hostAddress
        private val session = "%08x".format(Random().nextInt())
        private val tracks = arrayOfNulls<Track>(2)
        private val outLock = Any()
        @Volatile var watching = false
            private set
        @Volatile private var playing = false
        @Volatile private var closed = false
        private var udp = false

        private val queueLock = Object()
        private val queue = ArrayDeque<Piece>()
        private var waitKey = true
        @Volatile private var busySince = 0L

        fun run() {
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = SILENCE_MS
                val input = socket.getInputStream().buffered()
                while (true) {
                    val request = read(input) ?: break
                    if (!handle(request)) break
                }
            } catch (_: IOException) { /* the viewer left */ } catch (e: Exception) {
                log(LogLevel.WARN, "Video: $from: $e")
            } finally {
                close()
                clients.remove(this)
                tracks.forEach { it?.rtp?.close(); it?.rtcp?.close() }
                if (watching) {
                    log(LogLevel.INFO, "Video: $from stopped watching (${count()})")
                    onViewers(count())
                }
            }
        }

        fun close() {
            closed = true
            try { socket.close() } catch (_: IOException) {}
            synchronized(queueLock) { queueLock.notifyAll() }
        }

        /** Lines of the next request; the reports a viewer sends on the same connection are skipped. */
        private fun read(input: InputStream): List<String>? {
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                val b = try { input.read() } catch (e: SocketTimeoutException) {
                    // Over TCP a viewer gone is seen when writing to it; over UDP only its silence tells.
                    if (playing && !udp) continue else return null
                }
                if (b < 0 || head.length > 8192) return null
                if (head.isEmpty()) {
                    if (b == '$'.code) {
                        input.read()
                        repeat((input.read() shl 8) or input.read()) { input.read() }
                        continue
                    }
                    if (b == '\r'.code || b == '\n'.code) continue
                }
                head.append(b.toChar())
            }
            val lines = head.trim().split("\r\n")
            val body = header(lines, "Content-Length")?.toIntOrNull() ?: 0
            if (body !in 0..8192) return null
            repeat(body) { input.read() }
            return lines
        }

        private fun header(lines: List<String>, name: String) =
            lines.drop(1).firstOrNull { it.startsWith("$name:", true) }?.substringAfter(':')?.trim()

        /** False to end the connection. */
        private fun handle(lines: List<String>): Boolean {
            val request = lines.first().split(' ')
            if (request.size < 3) return false
            val cseq = header(lines, "CSeq") ?: "0"
            fun reply(status: String, vararg headers: String, body: String = "") {
                val text = StringBuilder("RTSP/1.0 $status\r\nCSeq: $cseq\r\n")
                headers.forEach { text.append(it).append("\r\n") }
                if (body.isNotEmpty()) text.append("Content-Length: ${body.length}\r\n")
                write(text.append("\r\n").append(body).toString().toByteArray())
            }
            if (request[0] == "OPTIONS") {
                reply("200 OK", "Public: OPTIONS, DESCRIBE, SETUP, PLAY, GET_PARAMETER, TEARDOWN")
                return true
            }
            val url = request[1].substringBefore('?').trimEnd('/')
            val path = "/" + url.substringAfter("://").substringAfter('/', "")
            if (path != PATH && !path.startsWith("$PATH/")) { reply("404 Not Found"); return true }
            when (request[0]) {
                "DESCRIBE" -> {
                    if (!watch()) { reply("453 Not Enough Bandwidth"); return false }
                    val sdp = describe()
                    if (sdp == null) { reply("503 Service Unavailable"); return false }
                    reply("200 OK", "Content-Base: $url/", "Content-Type: application/sdp", body = sdp)
                }
                "SETUP" -> {
                    if (!watch()) { reply("453 Not Enough Bandwidth"); return false }
                    val transport = setup(if (url.endsWith("trackID=1")) 1 else 0, header(lines, "Transport") ?: "")
                    if (transport == null) reply("461 Unsupported Transport")
                    else reply("200 OK", "Transport: $transport", "Session: $session;timeout=60")
                }
                "PLAY" -> {
                    if (tracks.all { it == null }) { reply("455 Method Not Valid in This State"); return true }
                    reply("200 OK", "Session: $session", "Range: npt=0.000-")
                    if (!playing) {
                        playing = true
                        Thread({ play() }, "rtsp-play").start()
                        askKeyFrame()
                    }
                }
                "GET_PARAMETER", "SET_PARAMETER" -> reply("200 OK", "Session: $session")
                "TEARDOWN" -> { reply("200 OK", "Session: $session"); return false }
                else -> reply("501 Not Implemented")
            }
            return true
        }

        /** The camera and the encoder start for the first viewer. */
        private fun watch(): Boolean {
            if (watching) return true
            synchronized(clients) {
                if (clients.count { it.watching } >= MAX_VIEWERS) return false
                watching = true
            }
            log(LogLevel.INFO, "Video: $from is watching (${count()})")
            onViewers(count())
            return true
        }

        private fun describe(): String? {
            val s: ByteArray
            val p: ByteArray
            synchronized(headLock) {
                val until = System.nanoTime() / 1_000_000 + START_MS
                while (sps == null || pps == null) {
                    val left = until - System.nanoTime() / 1_000_000
                    if (left <= 0 || closed) return null
                    headLock.wait(left)
                }
                s = sps!!
                p = pps!!
            }
            fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
            val profile = (1..3).joinToString("") { (s[it].toInt() and 0xFF).toString(16).padStart(2, '0') }
            val lines = arrayListOf("v=0", "o=- 1 1 IN IP4 ${socket.localAddress.hostAddress}", "s=SlimDash Satellite",
                "c=IN IP4 0.0.0.0", "t=0 0", "a=control:*",
                "m=video 0 RTP/AVP $VIDEO_PAYLOAD", "a=rtpmap:$VIDEO_PAYLOAD H264/90000",
                "a=fmtp:$VIDEO_PAYLOAD packetization-mode=1;profile-level-id=$profile;sprop-parameter-sets=${b64(s)},${b64(p)}",
                "a=control:trackID=0")
            soundRate()?.let { rate ->
                lines += listOf("m=audio 0 RTP/AVP $SOUND_PAYLOAD", "a=rtpmap:$SOUND_PAYLOAD mpeg4-generic/$rate/1",
                    "a=fmtp:$SOUND_PAYLOAD streamtype=5;profile-level-id=15;mode=AAC-hbr;sizelength=13;indexlength=3;" +
                        "indexdeltalength=3;config=${AudioEncoder.config(rate)}",
                    "a=control:trackID=1")
            }
            return lines.joinToString("") { "$it\r\n" }
        }

        /** The transport of a track, as answered to the viewer; null when none suits. */
        private fun setup(number: Int, asked: String): String? {
            val rate = if (number == 0) 90_000 else soundRate() ?: return null
            if (playing || tracks[number] != null) return null
            val track = Track(rate, if (number == 0) VIDEO_PAYLOAD else SOUND_PAYLOAD)
            for (choice in asked.split(',')) {
                if (choice.contains("multicast", true)) continue
                if (choice.contains("RTP/AVP/TCP", true)) {
                    track.channel = choice.substringAfter("interleaved=", "").takeWhile { it.isDigit() }.toIntOrNull() ?: (number * 2)
                    if (track.channel !in 0..254) return null
                    tracks[number] = track
                    return "RTP/AVP/TCP;unicast;interleaved=${track.channel}-${track.channel + 1}"
                }
                val ports = choice.substringAfter("client_port=", "").substringBefore(';').split('-').mapNotNull { it.trim().toIntOrNull() }
                val first = ports.firstOrNull()?.takeIf { it in 1024..65534 } ?: continue
                val second = ports.getOrNull(1)?.takeIf { it in 1024..65535 } ?: (first + 1)
                val rtp = DatagramSocket().also { track.rtp = it }
                val rtcp = DatagramSocket().also { track.rtcp = it }
                // Always to the one who asks, whatever other address the request may name.
                track.rtpTo = InetSocketAddress(socket.inetAddress, first)
                track.rtcpTo = InetSocketAddress(socket.inetAddress, second)
                udp = true
                tracks[number] = track
                return "RTP/AVP;unicast;client_port=$first-$second;server_port=${rtp.localPort}-${rtcp.localPort}"
            }
            return null
        }

        private fun write(data: ByteArray) = synchronized(outLock) { socket.getOutputStream().write(data) }

        /** A viewer too slow loses pictures up to the next complete one, instead of falling behind. */
        fun offer(piece: Piece) {
            if (!playing || closed || tracks[piece.track] == null) return
            val since = busySince
            if (since != 0L && System.nanoTime() - since > STUCK_NS) return close() // gone without a word
            synchronized(queueLock) {
                if (queue.size >= MAX_WAITING) { queue.clear(); waitKey = true }
                if (tracks[0] != null && waitKey) { if (!piece.key) return; waitKey = false }
                queue.add(piece)
                queueLock.notifyAll()
            }
        }

        private fun play() {
            try {
                while (true) {
                    val piece = synchronized(queueLock) {
                        while (queue.isEmpty() && !closed) queueLock.wait()
                        if (closed) null else queue.poll()
                    } ?: break
                    busySince = System.nanoTime()
                    transmit(piece)
                    busySince = 0
                }
            } catch (_: IOException) { close() }
        }

        private fun transmit(piece: Piece) {
            val track = tracks[piece.track] ?: return
            val time = (piece.ptsUs * track.rate / 1_000_000).toInt()
            if (track.reportAt == 0L || System.nanoTime() - track.reportAt > REPORT_NS) report(track, piece.ptsUs, time)
            if (piece.track == 1) {
                val aac = piece.parts[0]
                // One frame per packet: size of the headers in bits, then the size of the frame.
                val size = aac.size shl 3
                return packet(track, time, true, byteArrayOf(0, 16, (size shr 8).toByte(), size.toByte()), aac, 0, aac.size)
            }
            piece.parts.forEachIndexed { n, nal ->
                val last = n == piece.parts.size - 1
                if (nal.size <= MAX_PAYLOAD) packet(track, time, last, NOTHING, nal, 0, nal.size) else {
                    val kind = nal[0].toInt()
                    var at = 1
                    while (at < nal.size) {
                        val size = minOf(MAX_PAYLOAD - 2, nal.size - at)
                        val end = at + size == nal.size
                        val mark = (if (at == 1) 0x80 else 0) or (if (end) 0x40 else 0)
                        val head = byteArrayOf(((kind and 0xE0) or 28).toByte(), (mark or (kind and 0x1F)).toByte())
                        packet(track, time, last && end, head, nal, at, size)
                        at += size
                    }
                }
            }
        }

        private fun packet(track: Track, time: Int, marker: Boolean, head: ByteArray, data: ByteArray, from: Int, size: Int) {
            val b = ByteBuffer.allocate(4 + 12 + head.size + size)
            b.position(4)
            b.put(0x80.toByte()).put(((if (marker) 0x80 else 0) or track.payload).toByte()).putShort(track.sequence.toShort())
            b.putInt(time).putInt(track.ssrc).put(head).put(data, from, size)
            track.sequence++
            track.packets++
            track.bytes += head.size + size
            ship(b.array(), track.channel, track.rtp, track.rtpTo)
        }

        /** Sender report: puts picture and sound on the same clock. */
        private fun report(track: Track, ptsUs: Long, time: Int) {
            track.reportAt = System.nanoTime()
            val us = epochUs + ptsUs
            val b = ByteBuffer.allocate(4 + 28)
            b.position(4)
            b.put(0x80.toByte()).put(200.toByte()).putShort(6).putInt(track.ssrc)
            b.putInt((us / 1_000_000 + 2_208_988_800L).toInt()).putInt((((us % 1_000_000) shl 32) / 1_000_000).toInt())
            b.putInt(time).putInt(track.packets).putInt(track.bytes)
            ship(b.array(), track.channel + 1, track.rtcp, track.rtcpTo)
        }

        /** The first 4 bytes are kept for the TCP framing. */
        private fun ship(data: ByteArray, channel: Int, by: DatagramSocket?, to: InetSocketAddress?) {
            val size = data.size - 4
            if (by != null && to != null) return by.send(DatagramPacket(data, 4, size, to))
            data[0] = '$'.code.toByte()
            data[1] = channel.toByte()
            data[2] = (size shr 8).toByte()
            data[3] = size.toByte()
            write(data)
        }
    }

    companion object {
        const val PORT = 8554
        const val PATH = "/video"
        private const val VIDEO_PAYLOAD = 96
        private const val SOUND_PAYLOAD = 97
        private const val MAX_PAYLOAD = 1400
        private const val MAX_VIEWERS = 3
        private const val MAX_CONNECTIONS = 8
        private const val MAX_WAITING = 60
        private const val SILENCE_MS = 90_000
        private const val START_MS = 10_000L
        private const val STUCK_NS = 10_000_000_000L
        private const val REPORT_NS = 5_000_000_000L
        private val NOTHING = ByteArray(0)
    }
}
