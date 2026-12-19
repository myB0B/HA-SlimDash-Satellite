package com.slimdash.satellite

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle

/**
 * Camera pictures (NV21) to H.264, with the encoder of the device. [onUnit] gets each coded picture as its NAL units
 * (no start codes), on a thread of the encoder. The constructor throws when the device cannot encode that size.
 */
@Suppress("DEPRECATION")
class VideoEncoder(
    val width: Int,
    val height: Int,
    fps: Int,
    private val onUnit: (nals: List<ByteArray>, key: Boolean, ptsUs: Long) -> Unit,
    private val onError: (Exception) -> Unit,
) {
    private val codec: MediaCodec
    private val colorFormat: Int
    private var planar = ByteArray(0)
    @Volatile private var running = true
    private val output: Thread

    /** For the log: the encoder and its colour format. */
    val name: String

    init {
        val info = encoderFor(MIME) ?: throw IllegalStateException("no H.264 encoder")
        val known = info.getCapabilitiesForType(MIME).colorFormats
        val choices = if (Build.VERSION.SDK_INT >= 21) listOf(FLEXIBLE, SEMI_PLANAR, PLANAR) else listOf(SEMI_PLANAR, PLANAR)
        colorFormat = choices.firstOrNull { it in known }
            ?: throw IllegalStateException("${info.name}: no known colour format in ${known.joinToString()}")
        name = "${info.name}, colour format $colorFormat"
        val format = MediaFormat.createVideoFormat(MIME, width, height)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
        format.setInteger(MediaFormat.KEY_BIT_RATE, (width * height * fps * BITS_PER_PIXEL).toInt().coerceIn(300_000, 6_000_000))
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_EVERY_S)
        codec = MediaCodec.createByCodecName(info.name)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
        output = Thread({ drain() }, "video-encoder").apply { isDaemon = true; start() }
    }

    /** One picture; [nv21] may be modified. Skipped when the encoder is late. One thread at a time, like [stop]. */
    fun encode(nv21: ByteArray, ptsUs: Long) {
        val i = codec.dequeueInputBuffer(0)
        if (i < 0) return
        val size = width * height * 3 / 2
        if (Build.VERSION.SDK_INT >= 21) {
            val image = if (colorFormat == FLEXIBLE) codec.getInputImage(i) else null
            if (image != null) fill(image, nv21) else codec.getInputBuffer(i)!!.apply { clear(); put(arranged(nv21), 0, size) }
        } else codec.inputBuffers[i].apply { clear(); put(arranged(nv21), 0, size) }
        codec.queueInputBuffer(i, 0, size, ptsUs, 0)
    }

    /** The next picture is a complete one: a new viewer starts with it. */
    fun askKeyFrame() {
        try { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Exception) {}
    }

    fun stop() {
        running = false
        try { output.join(1000) } catch (_: InterruptedException) {}
        try { codec.stop() } catch (_: Exception) {}
        codec.release()
    }

    private fun arranged(nv21: ByteArray): ByteArray {
        val luma = width * height
        if (colorFormat != PLANAR) { // NV21 to NV12: the two colours change places
            var i = luma
            while (i < luma * 3 / 2) { val v = nv21[i]; nv21[i] = nv21[i + 1]; nv21[i + 1] = v; i += 2 }
            return nv21
        }
        if (planar.size != luma * 3 / 2) planar = ByteArray(luma * 3 / 2)
        System.arraycopy(nv21, 0, planar, 0, luma)
        val quarter = luma / 4
        for (i in 0 until quarter) {
            planar[luma + i] = nv21[luma + 2 * i + 1]
            planar[luma + quarter + i] = nv21[luma + 2 * i]
        }
        return planar
    }

    /** The encoder tells where each plane goes, with its own line lengths. */
    @android.annotation.TargetApi(21)
    private fun fill(image: Image, nv21: ByteArray) {
        val y = image.planes[0]
        val yBuffer = y.buffer
        for (row in 0 until height) {
            yBuffer.position(row * y.rowStride)
            yBuffer.put(nv21, row * width, width)
        }
        for (plane in 1..2) {
            val p = image.planes[plane]
            val buf = p.buffer
            val pixel = p.pixelStride
            val from = width * height + if (plane == 1) 1 else 0 // NV21: V first
            for (row in 0 until height / 2) {
                var s = from + row * width
                var d = row * p.rowStride
                for (x in 0 until width / 2) { buf.put(d, nv21[s]); s += 2; d += pixel }
            }
        }
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val i = codec.dequeueOutputBuffer(info, 100_000)
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val format = codec.outputFormat
                    val heads = listOf("csd-0", "csd-1").filter { format.containsKey(it) }.flatMap { k ->
                        val b = format.getByteBuffer(k)!!.duplicate()
                        val a = ByteArray(b.remaining())
                        b.get(a)
                        split(a)
                    }
                    if (heads.isNotEmpty()) onUnit(heads, false, 0)
                }
                if (i < 0) continue
                val buf = (if (Build.VERSION.SDK_INT >= 21) codec.getOutputBuffer(i)!! else codec.outputBuffers[i]).duplicate()
                buf.limit(info.offset + info.size)
                buf.position(info.offset)
                val data = ByteArray(info.size)
                buf.get(data)
                codec.releaseOutputBuffer(i, false)
                val nals = split(data)
                if (nals.isNotEmpty()) onUnit(nals, nals.any { it[0].toInt() and 0x1F == 5 }, info.presentationTimeUs)
            }
        } catch (e: Exception) {
            if (running) onError(e)
        }
    }

    companion object {
        private const val MIME = "video/avc"
        /** COLOR_FormatYUV420Flexible, from Android 5. */
        private const val FLEXIBLE = 0x7F420888
        private const val SEMI_PLANAR = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        private const val PLANAR = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
        private const val BITS_PER_PIXEL = 0.2
        private const val KEY_EVERY_S = 2

        /** The encoder Android lists first: the hardware one when there is one. */
        private fun encoderFor(mime: String): MediaCodecInfo? = (0 until MediaCodecList.getCodecCount())
            .map { MediaCodecList.getCodecInfoAt(it) }
            .firstOrNull { c -> c.isEncoder && c.supportedTypes.any { it.equals(mime, true) } }

        /** Cuts at the start codes (00 00 01, with or without one more zero before). */
        private fun split(d: ByteArray): List<ByteArray> {
            val zero = 0.toByte()
            val one = 1.toByte()
            val nals = ArrayList<ByteArray>()
            fun add(from: Int, until: Int) {
                var end = until
                while (end > from && d[end - 1] == zero) end-- // a NAL unit never ends with a zero
                if (end > from) nals.add(d.copyOfRange(from, end))
            }
            var start = -1
            var i = 0
            while (i + 2 < d.size) {
                if (d[i] == zero && d[i + 1] == zero && d[i + 2] == one) {
                    if (start >= 0) add(start, i)
                    start = i + 3
                    i += 3
                } else i++
            }
            if (start >= 0) add(start, d.size)
            return nals
        }
    }
}
