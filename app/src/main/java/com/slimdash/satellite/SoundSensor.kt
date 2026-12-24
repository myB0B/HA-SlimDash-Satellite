package com.slimdash.satellite

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.slimdash.satellite.esphome.EntityCategory
import com.slimdash.satellite.esphome.EspHomeServer
import com.slimdash.satellite.esphome.LogLevel
import com.slimdash.satellite.esphome.NumberEntity
import com.slimdash.satellite.esphome.NumberMode
import com.slimdash.satellite.esphome.SensorEntity
import com.slimdash.satellite.esphome.SwitchEntity
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Sound level from the microphone, off by default (it needs the microphone permission).
 * The sensor sends only a level, in uncalibrated dB (0 = silence of the converter, 90 = its maximum).
 * The level can also wake the screen when it rises above a threshold.
 * Old Android versions give the microphone to one reader only: the sound of the live video comes from here too, see [tap].
 */
class SoundSensor(private val context: Context, private val settings: Settings, private val log: (LogLevel, String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var worker: Thread? = null
    private var lastWorker: Thread? = null

    /** Gets the samples, how many, and when the first one was heard (µs); on the thread of the microphone. */
    @Volatile private var tap: ((ShortArray, Int, Long) -> Unit)? = null

    /** Someone listens to the live video (or null, nobody any more): the microphone runs for them too. */
    fun listen(to: ((ShortArray, Int, Long) -> Unit)?) {
        tap = to
        changed()
    }

    private val level = SensorEntity(
        entityMeta("sound_level", R.string.ha_sound_level, icon = "mdi:microphone", deviceClass = "sound_pressure"), "dB")

    private val enabled = SwitchEntity(
        entityMeta("sound_sensor", R.string.ha_sound_sensor, icon = "mdi:microphone-settings", category = EntityCategory.CONFIG)
    ) { on -> settings.soundEnabled = on; changed() }

    private val wake = SwitchEntity(
        entityMeta("wake_on_sound", R.string.ha_wake_on_sound, icon = "mdi:account-voice", category = EntityCategory.CONFIG)
    ) { on -> settings.wakeOnSound = on; changed() }

    private val threshold = NumberEntity(
        entityMeta("wake_sound_threshold", R.string.ha_wake_sound_threshold, icon = "mdi:volume-high", category = EntityCategory.CONFIG),
        min = 20f, max = 90f, step = 1f, unit = "dB", mode = NumberMode.BOX,
    ) { v -> settings.wakeSoundDb = v.toInt(); changed() }

    val hasMicrophone: Boolean get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)

    fun addTo(server: EspHomeServer) {
        if (!hasMicrophone) return
        listOf(enabled, wake, threshold).forEach { server.addEntity(it) }
        server.addOnceKnown(settings, level)
    }

    fun start() {
        // Called on the main thread (menu, permission): sending to Home Assistant must not happen there.
        SatelliteBus.soundChangedLocally = { Thread({ changed() }, "sound-settings").start() }
        changed()
    }

    fun stop() {
        SatelliteBus.soundChangedLocally = null
        stopWorker()
    }

    /** Settings changed (Home Assistant, menu, permission granted): start or stop the measure. */
    @Synchronized
    fun changed() {
        enabled.publish(settings.soundEnabled)
        wake.publish(settings.wakeOnSound)
        threshold.publish(settings.wakeSoundDb.toFloat())
        val run = (settings.soundEnabled || tap != null) && hasMicrophone
        if (run && !permitted()) {
            log(LogLevel.WARN, "Sound sensor: the microphone permission is missing; it is asked on the tablet")
            SatelliteBus.onMain { SatelliteBus.display?.askPermissions() }
        }
        if (run && permitted()) startWorker() else {
            stopWorker()
        }
        if (!settings.soundEnabled || !permitted()) level.publish(null)
    }

    fun permitted() = Build.VERSION.SDK_INT < 23 ||
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startWorker() {
        if (worker != null) return
        val before = lastWorker
        worker = Thread({
            // The one just stopped may still hold the microphone.
            try { before?.join(2000); measure() } catch (_: InterruptedException) {}
        }, "sound").also { lastWorker = it; it.isDaemon = true; it.start() }
    }

    private fun stopWorker() {
        val w = worker ?: return
        worker = null
        w.interrupt()
    }

    /** Reads the microphone; a busy microphone (another app) is retried every minute. */
    private fun measure() {
        val me = Thread.currentThread()
        while (worker === me) {
            val rec = open()
            if (rec == null) {
                try { Thread.sleep(RETRY_MS) } catch (e: InterruptedException) { break }
                continue
            }
            try {
                rec.startRecording()
                read(rec, me)
            } catch (e: Exception) {
                log(LogLevel.WARN, "Sound sensor stopped: $e")
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release()
            }
            if (worker === me) try { Thread.sleep(RETRY_MS) } catch (e: InterruptedException) { break }
        }
    }

    @Suppress("MissingPermission") // checked by permitted() before the thread starts
    private fun open(): AudioRecord? {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return null
        return try {
            val r = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE / 5 * 2))
            if (r.state == AudioRecord.STATE_INITIALIZED) r else { r.release(); null }
        } catch (e: Exception) {
            log(LogLevel.WARN, "Microphone unavailable: $e")
            null
        }
    }

    /**
     * Blocks of 100 ms: each one is compared with the wake threshold; the level sent to Home Assistant is the
     * average energy over 2 s, sent when it moves by 2 dB or more.
     */
    private fun read(rec: AudioRecord, me: Thread) {
        val buf = ShortArray(RATE / 10)
        var sum = 0.0
        var count = 0
        var windowStart = SystemClock.elapsedRealtime()
        var sent = Float.NaN
        var wasLoud = true // no wake on the first block
        while (worker === me) {
            val n = rec.read(buf, 0, buf.size)
            if (n <= 0) throw IllegalStateException("read returned $n")
            tap?.let { listener ->
                try { listener(buf, n, System.nanoTime() / 1000 - n * 1_000_000L / RATE) } catch (e: Exception) {
                    log(LogLevel.WARN, "Sound of the video stopped: $e")
                    tap = null
                }
            }
            if (!settings.soundEnabled) { sent = Float.NaN; wasLoud = true; sum = 0.0; count = 0; continue }
            // The level is the one of the low half of the band, as the thresholds were set with 8000 samples a second.
            var e = 0.0
            for (i in 0 until n - 1 step 2) { val v = (buf[i] + buf[i + 1]) / 2.0; e += 2 * v * v }
            val db = toDb(e / n)
            val loud = db >= settings.wakeSoundDb
            if (loud && !wasLoud && settings.wakeOnSound) main.post { Screen.wakeBySensor("sound (${Math.round(db)} dB)") }
            wasLoud = loud
            sum += e
            count += n
            val now = SystemClock.elapsedRealtime()
            if (now - windowStart >= WINDOW_MS) {
                val avg = Math.round(toDb(sum / count)).toFloat()
                if (sent.isNaN() || abs(avg - sent) >= 2f) {
                    sent = avg
                    level.publish(avg)
                }
                sum = 0.0
                count = 0
                windowStart = now
            }
        }
    }

    /** Mean square of 16-bit samples → dB above the converter's floor (0 to about 90). */
    private fun toDb(meanSquare: Double): Float {
        val rms = sqrt(meanSquare)
        return if (rms < 1.0) 0f else (20 * log10(rms)).toFloat().coerceIn(0f, 90.3f)
    }

    companion object {
        const val RATE = 16000
        private const val WINDOW_MS = 2000L
        private const val RETRY_MS = 60_000L
    }
}
