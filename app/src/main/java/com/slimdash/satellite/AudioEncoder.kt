package com.slimdash.satellite

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import kotlin.math.abs

/** Microphone samples (16 bits, mono) to AAC-LC. Everything on the thread that calls [encode]. */
@Suppress("DEPRECATION")
class AudioEncoder(private val rate: Int, private val onFrame: (aac: ByteArray, ptsUs: Long) -> Unit) {
    private val codec = MediaCodec.createEncoderByType(MIME)
    private val block = ByteArray(SAMPLES * 2)
    private var filled = 0
    private var blockAt = 0L
    private var sentAt = 0L
    private val info = MediaCodec.BufferInfo()

    init {
        val format = MediaFormat.createAudioFormat(MIME, rate, 1)
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        format.setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, SAMPLES * 2)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    /** [ptsUs]: when the first of the samples was heard. */
    fun encode(pcm: ShortArray, count: Int, ptsUs: Long) {
        for (i in 0 until count) {
            if (filled == 0) {
                // Samples follow each other: the clock is read again only after a hole (late thread, busy device).
                val next = blockAt + SAMPLES * 1_000_000L / rate
                val heard = ptsUs + i * 1_000_000L / rate
                blockAt = if (abs(heard - next) > MAX_DRIFT_US) heard else next
            }
            val v = pcm[i].toInt()
            block[filled++] = v.toByte()
            block[filled++] = (v shr 8).toByte()
            if (filled == block.size) { filled = 0; queue(); drain() }
        }
    }

    private fun queue() {
        val i = codec.dequeueInputBuffer(20_000)
        if (i < 0) return
        val buf = if (Build.VERSION.SDK_INT >= 21) codec.getInputBuffer(i)!! else codec.inputBuffers[i]
        buf.clear()
        buf.put(block)
        codec.queueInputBuffer(i, 0, block.size, blockAt, 0)
    }

    private fun drain() {
        while (true) {
            val i = codec.dequeueOutputBuffer(info, 0)
            if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (i < 0) continue
            val buf = (if (Build.VERSION.SDK_INT >= 21) codec.getOutputBuffer(i)!! else codec.outputBuffers[i]).duplicate()
            buf.limit(info.offset + info.size)
            buf.position(info.offset)
            val data = ByteArray(info.size)
            buf.get(data)
            val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            val pts = info.presentationTimeUs
            codec.releaseOutputBuffer(i, false)
            if (!config && data.isNotEmpty() && pts > sentAt) { sentAt = pts; onFrame(data, pts) }
        }
    }

    fun stop() {
        try { codec.stop() } catch (_: Exception) {}
        codec.release()
    }

    companion object {
        private const val MIME = "audio/mp4a-latm"
        private const val SAMPLES = 1024
        private const val MAX_DRIFT_US = 200_000L
        private val RATES = listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000)

        /** AudioSpecificConfig (hexadecimal) for AAC-LC in mono, as the RTSP description wants it. */
        fun config(rate: Int): String =
            ((2 shl 11) or (RATES.indexOf(rate) shl 7) or (1 shl 3)).toString(16).padStart(4, '0')
    }
}
