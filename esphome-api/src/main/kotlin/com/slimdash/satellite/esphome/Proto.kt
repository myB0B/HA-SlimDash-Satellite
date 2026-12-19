package com.slimdash.satellite.esphome

import java.io.ByteArrayOutputStream

/**
 * Minimal protobuf encoder / decoder, enough for the ESPHome native API.
 * Hand written so that it has no dependency and runs on Android 4.4.
 */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun tag(field: Int, wireType: Int) = varint(((field shl 3) or wireType).toLong())

    fun varint(value: Long) {
        var v = value
        while (v and 0x7FL.inv() != 0L) {
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    /** uint32 / enum / int32 (non negative). Zero values are skipped, as protobuf does. */
    fun uint32(field: Int, value: Int) {
        if (value == 0) return
        tag(field, 0); varint(value.toLong() and 0xFFFFFFFFL)
    }

    /** int32: negative numbers take 10 bytes, as in the protobuf specification. */
    fun int32(field: Int, value: Int) {
        if (value == 0) return
        tag(field, 0); varint(value.toLong())
    }

    /** sint32 (zigzag), written even when it is 0. */
    fun sint32(field: Int, value: Int) {
        tag(field, 0); varint(((value shl 1) xor (value shr 31)).toLong() and 0xFFFFFFFFL)
    }

    fun uint64(field: Int, value: Long) {
        tag(field, 0); varint(value)
    }

    fun bool(field: Int, value: Boolean) {
        if (!value) return
        tag(field, 0); varint(1)
    }

    fun fixed32(field: Int, value: Int, force: Boolean = false) {
        if (value == 0 && !force) return
        tag(field, 5); writeFixed32(value)
    }

    fun float(field: Int, value: Float) {
        if (value == 0f && 1f / value > 0) return // skip +0.0 only
        tag(field, 5); writeFixed32(java.lang.Float.floatToIntBits(value))
    }

    fun string(field: Int, value: String?, force: Boolean = false) {
        if (value == null || (value.isEmpty() && !force)) return
        bytes(field, value.toByteArray(Charsets.UTF_8), force)
    }

    fun bytes(field: Int, value: ByteArray, force: Boolean = false) {
        if (value.isEmpty() && !force) return
        tag(field, 2); varint(value.size.toLong()); out.write(value)
    }

    private fun writeFixed32(v: Int) {
        out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF); out.write((v ushr 24) and 0xFF)
    }
}

/** Reads the fields of one message into a map: field number -> last value. */
class ProtoMessage(data: ByteArray) {
    private val varints = HashMap<Int, Long>()
    private val fixed32s = HashMap<Int, Int>()
    private val lengths = HashMap<Int, ByteArray>()
    private val repeatedLengths = HashMap<Int, MutableList<ByteArray>>()

    init {
        var pos = 0
        fun readVarint(): Long {
            var shift = 0
            var result = 0L
            while (true) {
                if (pos >= data.size) throw ProtocolException("Truncated varint")
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
                if (shift > 63) throw ProtocolException("Varint too long")
            }
        }
        while (pos < data.size) {
            val key = readVarint()
            val field = (key ushr 3).toInt()
            when ((key and 7).toInt()) {
                0 -> varints[field] = readVarint()
                1 -> { if (pos + 8 > data.size) throw ProtocolException("Truncated fixed64"); pos += 8 }
                2 -> {
                    val len = readVarint().toInt()
                    if (len < 0 || pos + len > data.size) throw ProtocolException("Truncated field")
                    val bytes = data.copyOfRange(pos, pos + len); pos += len
                    lengths[field] = bytes
                    repeatedLengths.getOrPut(field) { ArrayList() }.add(bytes)
                }
                5 -> {
                    if (pos + 4 > data.size) throw ProtocolException("Truncated fixed32")
                    fixed32s[field] = (data[pos].toInt() and 0xFF) or
                        ((data[pos + 1].toInt() and 0xFF) shl 8) or
                        ((data[pos + 2].toInt() and 0xFF) shl 16) or
                        ((data[pos + 3].toInt() and 0xFF) shl 24)
                    pos += 4
                }
                else -> throw ProtocolException("Unsupported wire type")
            }
        }
    }

    fun uint32(field: Int): Int = (varints[field] ?: 0L).toInt()
    fun bool(field: Int): Boolean = (varints[field] ?: 0L) != 0L
    fun fixed32(field: Int): Int = fixed32s[field] ?: 0
    fun float(field: Int): Float = java.lang.Float.intBitsToFloat(fixed32s[field] ?: 0)
    fun string(field: Int): String = lengths[field]?.toString(Charsets.UTF_8) ?: ""
    /** Every value of a repeated length-delimited field (strings, sub-messages), in order. */
    fun repeated(field: Int): List<ByteArray> = repeatedLengths[field] ?: emptyList()
    /** A sint32 (zigzag) field. */
    fun sint32(field: Int): Int { val v = (varints[field] ?: 0L).toInt(); return (v ushr 1) xor -(v and 1) }
    fun has(field: Int): Boolean = varints.containsKey(field) || fixed32s.containsKey(field) || lengths.containsKey(field)
}

class ProtocolException(message: String) : Exception(message)

inline fun proto(block: ProtoWriter.() -> Unit): ByteArray = ProtoWriter().apply(block).toByteArray()
