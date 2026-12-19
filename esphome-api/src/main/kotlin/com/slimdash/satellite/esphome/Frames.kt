package com.slimdash.satellite.esphome

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/** One API message: its type number and its protobuf payload. */
class Packet(val type: Int, val data: ByteArray)

/** Reads and writes framed messages on a connection, in plaintext or Noise encryption. */
interface FrameCodec {
    /** Runs the handshake if any. Returns false when the connection must be closed. */
    fun handshake(): Boolean
    fun read(): Packet
    fun write(packet: Packet)
}

private fun InputStream.readFully(n: Int): ByteArray {
    val buf = ByteArray(n)
    var off = 0
    while (off < n) {
        val r = read(buf, off, n - off)
        if (r < 0) throw EOFException()
        off += r
    }
    return buf
}

private fun InputStream.readByteOrEof(): Int {
    val b = read()
    if (b < 0) throw EOFException()
    return b
}

private fun InputStream.readVarint(): Int {
    var shift = 0
    var result = 0L
    while (true) {
        val b = readByteOrEof()
        result = result or ((b and 0x7F).toLong() shl shift)
        if (b and 0x80 == 0) return result.toInt()
        shift += 7
        if (shift > 35) throw ProtocolException("Varint too long")
    }
}

private fun varintBytes(value: Int): ByteArray {
    val w = ProtoWriter(); w.varint(value.toLong() and 0xFFFFFFFFL); return w.toByteArray()
}

/** Plaintext protocol: 0x00, varint length, varint type, payload. */
class PlainCodec(private val input: InputStream, private val output: OutputStream) : FrameCodec {
    override fun handshake() = true

    override fun read(): Packet {
        val preamble = input.readByteOrEof()
        if (preamble != 0x00) throw ProtocolException("Encrypted connection on a plaintext device")
        val len = input.readVarint()
        val type = input.readVarint()
        if (len < 0 || len > MAX_MESSAGE) throw ProtocolException("Message too large")
        return Packet(type, input.readFully(len))
    }

    override fun write(packet: Packet) {
        output.write(byteArrayOf(0) + varintBytes(packet.data.size) + varintBytes(packet.type) + packet.data)
        output.flush()
    }
}

/** Noise protocol: 0x01, 16-bit big endian length, frame. */
class NoiseCodec(
    private val input: InputStream,
    private val output: OutputStream,
    private val psk: ByteArray,
    private val deviceName: String,
    private val macAddress: String,
) : FrameCodec {
    private var ciphers: TransportCiphers? = null

    private fun readFrame(): ByteArray {
        val preamble = input.readByteOrEof()
        if (preamble != 0x01) throw ProtocolException("Plaintext connection on an encrypted device")
        val len = (input.readByteOrEof() shl 8) or input.readByteOrEof()
        return input.readFully(len)
    }

    private fun writeFrame(frame: ByteArray) {
        output.write(byteArrayOf(0x01, (frame.size ushr 8).toByte(), (frame.size and 0xFF).toByte()) + frame)
        output.flush()
    }

    override fun handshake(): Boolean {
        try {
            readFrame() // client hello (empty)
        } catch (e: ProtocolException) {
            // A plaintext client: this explicit reject makes Home Assistant ask for the encryption key.
            writeFrame(byteArrayOf(0x01) + "Bad indicator byte".toByteArray())
            return false
        }
        // Server hello: chosen protocol 0x01, name, 0, MAC address, 0
        writeFrame(
            byteArrayOf(0x01) + deviceName.toByteArray(Charsets.UTF_8) + byteArrayOf(0) +
                macAddress.toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
        )
        val msg = readFrame()
        if (msg.isEmpty() || msg[0].toInt() != 0) {
            writeFrame(byteArrayOf(0x01) + "Bad handshake packet".toByteArray())
            return false
        }
        val noise = NoiseResponder(psk)
        try {
            noise.readMessage1(msg.copyOfRange(1, msg.size))
        } catch (e: HandshakeException) {
            writeFrame(byteArrayOf(0x01) + "Handshake MAC failure".toByteArray())
            return false
        }
        val (reply, transport) = noise.writeMessage2()
        writeFrame(byteArrayOf(0x00) + reply)
        ciphers = transport
        return true
    }

    override fun read(): Packet {
        val plain = ciphers!!.decrypt.decrypt(readFrame())
        if (plain.size < 4) throw ProtocolException("Bad encrypted message")
        val type = ((plain[0].toInt() and 0xFF) shl 8) or (plain[1].toInt() and 0xFF)
        val len = ((plain[2].toInt() and 0xFF) shl 8) or (plain[3].toInt() and 0xFF)
        if (4 + len > plain.size) throw ProtocolException("Bad encrypted message length")
        return Packet(type, plain.copyOfRange(4, 4 + len))
    }

    override fun write(packet: Packet) {
        val d = packet.data
        val header = byteArrayOf(
            (packet.type ushr 8).toByte(), packet.type.toByte(), (d.size ushr 8).toByte(), d.size.toByte()
        )
        writeFrame(ciphers!!.encrypt.encrypt(header + d))
    }
}

const val MAX_MESSAGE = 65535
