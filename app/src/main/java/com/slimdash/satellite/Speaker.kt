package com.slimdash.satellite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import com.slimdash.satellite.esphome.EspHomeServer
import com.slimdash.satellite.esphome.LogLevel
import com.slimdash.satellite.esphome.MediaCommand
import com.slimdash.satellite.esphome.MediaFormat
import com.slimdash.satellite.esphome.MediaPlayerCommand
import com.slimdash.satellite.esphome.MediaPlayerEntity
import com.slimdash.satellite.esphome.MediaPlayerState
import com.slimdash.satellite.esphome.MediaState

/**
 * The device's speaker as a Home Assistant media player: sounds, music, text-to-speech announcements, volume and
 * mute. Home Assistant converts what it sends to MP3 (its ffmpeg proxy), which every Android version plays.
 * The volume is the device's media volume, so the volume keys and Home Assistant agree.
 */
class Speaker(private val context: Context, private val log: (LogLevel, String) -> Unit) {
    private val thread = HandlerThread("speaker").apply { start() }
    private val handler = Handler(thread.looper)
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var music: MediaPlayer? = null
    private var musicPaused = false
    private val queue = ArrayDeque<String>()
    private var announce: MediaPlayer? = null
    /** Music paused by an announcement, played again after it. */
    private var resumeAfterAnnounce = false
    private var muted = false
    /** Players whose media is loaded (pause and start are allowed only then). */
    private val prepared = HashSet<MediaPlayer>()
    private var relay: HttpsRelay? = null
    /** Local addresses given to the players whose media goes through [relay]. */
    private val relayed = HashMap<MediaPlayer, String>()

    private val entity = MediaPlayerEntity(
        entityMeta("speaker", R.string.ha_speaker, icon = "mdi:speaker"),
        listOf(MediaFormat("mp3"), MediaFormat("mp3", announcement = true)),
    ) { cmd -> handler.post { onCommand(cmd) } }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) { handler.post { publish() } }
    }

    fun addTo(server: EspHomeServer) = server.addEntity(entity)

    fun start() {
        val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION") // sent by Android itself
        if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(volumeReceiver, filter, Context.RECEIVER_EXPORTED)
        else context.registerReceiver(volumeReceiver, filter)
        handler.post { publish() }
    }

    fun stop() {
        try { context.unregisterReceiver(volumeReceiver) } catch (_: Exception) {}
        handler.post {
            release(music); music = null
            release(announce); announce = null
            relay?.close(); relay = null
        }
        thread.quitSafely()
    }

    // ---- Commands (speaker thread) ----

    private fun onCommand(cmd: MediaPlayerCommand) {
        cmd.volume?.let { setVolume(it) }
        val url = cmd.url
        when {
            url != null && cmd.announcement -> playAnnouncement(url)
            url != null && cmd.command == MediaCommand.ENQUEUE ->
                if (music == null) playMusic(url) else queue.addLast(url)
            url != null -> { queue.clear(); playMusic(url) }
            else -> when (cmd.command) {
                MediaCommand.PLAY -> resumeMusic()
                MediaCommand.PAUSE -> pauseMusic()
                MediaCommand.TOGGLE -> if (musicPaused) resumeMusic() else pauseMusic()
                MediaCommand.STOP -> stopAll()
                MediaCommand.MUTE -> { muted = true; applyMute() }
                MediaCommand.UNMUTE -> { muted = false; applyMute() }
                MediaCommand.VOLUME_UP -> setVolume(volume() + 0.1f)
                MediaCommand.VOLUME_DOWN -> setVolume(volume() - 0.1f)
                else -> {}
            }
        }
        publish()
    }

    private fun playMusic(url: String) {
        release(music)
        musicPaused = false
        music = player(url, onDone = {
            release(music)
            music = null
            queue.removeFirstOrNull()?.let { playMusic(it) }
            publish()
        })
        log(LogLevel.INFO, "Speaker: playing ${shortUrl(url)}")
    }

    /** Also works while the media is still loading: it then stays paused once ready. */
    private fun pauseMusic() {
        val m = music ?: return
        if (musicPaused) return
        musicPaused = true
        resumeAfterAnnounce = false
        if (m in prepared) try { m.pause() } catch (_: Exception) {}
    }

    private fun resumeMusic() {
        val m = music ?: return
        if (!musicPaused) return
        musicPaused = false
        if (m in prepared && announce == null) m.start()
    }

    private fun playAnnouncement(url: String) {
        release(announce)
        music?.let { if (!musicPaused) { if (it in prepared) it.pause(); resumeAfterAnnounce = true } }
        announce = player(url, onDone = {
            release(announce)
            announce = null
            if (resumeAfterAnnounce) { music?.let { if (it in prepared) it.start() }; resumeAfterAnnounce = false }
            publish()
        })
        log(LogLevel.INFO, "Speaker: announcement ${shortUrl(url)}")
    }

    private fun stopAll() {
        queue.clear()
        release(music); music = null
        release(announce); announce = null
        musicPaused = false
        resumeAfterAnnounce = false
    }

    /** A player that starts as soon as the media is ready; [onDone] at the end or on an error. */
    @Suppress("DEPRECATION")
    private fun player(url: String, onDone: () -> Unit): MediaPlayer = MediaPlayer().apply {
        setAudioStreamType(AudioManager.STREAM_MUSIC)
        setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
        setOnPreparedListener {
            prepared.add(it)
            // Music paused while loading, or waiting for an announcement, stays silent.
            val hold = it === music && (musicPaused || announce != null)
            if (!hold) it.start()
            applyMute()
            publish()
        }
        setOnCompletionListener { onDone() }
        setOnErrorListener { _, what, extra ->
            log(LogLevel.WARN, "Speaker: cannot play ${shortUrl(url)} (error $what/$extra)")
            onDone()
            true
        }
        try {
            setDataSource(source(this, url))
            prepareAsync()
        } catch (e: Exception) {
            log(LogLevel.WARN, "Speaker: cannot play ${shortUrl(url)} ($e)")
            handler.post(onDone)
        }
    }

    /** The address [p] reads: through the app when Android's player cannot make this HTTPS connection. */
    private fun source(p: MediaPlayer, url: String): String {
        val server = Certs.server(url) ?: return url
        if (Build.VERSION.SDK_INT >= 21 && Certs.accepted(server) == null) return url
        val r = relay ?: HttpsRelay { log(LogLevel.WARN, it) }.also { relay = it }
        return r.address(url).also { relayed[p] = it }
    }

    private fun release(p: MediaPlayer?) {
        if (p == null) return
        prepared.remove(p)
        relayed.remove(p)?.let { relay?.forget(it) }
        try { p.stop() } catch (_: Exception) {}
        p.release()
    }

    private fun applyMute() {
        val v = if (muted) 0f else 1f
        listOfNotNull(music, announce).forEach { try { it.setVolume(v, v) } catch (_: Exception) {} }
    }

    // ---- Volume: the device's media volume ----

    private fun volume(): Float {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return if (max > 0) audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max else 0f
    }

    private fun setVolume(v: Float) {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val index = Math.round(v.coerceIn(0f, 1f) * max)
        try { audio.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0) } catch (e: SecurityException) {
            log(LogLevel.WARN, "Speaker: volume refused by Android ($e)") // Do not Disturb on some devices
        }
    }

    private fun publish() {
        val state = when {
            announce != null -> MediaState.PLAYING // as ESPHome does: Home Assistant does not know ANNOUNCING
            music == null -> MediaState.IDLE
            musicPaused -> MediaState.PAUSED
            else -> MediaState.PLAYING
        }
        entity.publish(MediaPlayerState(state, volume(), muted))
    }

    /** The address without its query: Home Assistant's proxy addresses carry a token. */
    private fun shortUrl(url: String) = url.substringBefore('?')
}
