package com.slimdash.satellite

import android.content.Context
import android.util.Base64
import java.security.SecureRandom

/** Device settings, kept in SharedPreferences. Identity (MAC, key) is created once, on first use. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("satellite", Context.MODE_PRIVATE)

    /** Called on the main thread after each change, wherever it comes from. Android keeps no strong reference to [l]. */
    fun listen(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener) = prefs.registerOnSharedPreferenceChangeListener(l)
    fun unlisten(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener) = prefs.unregisterOnSharedPreferenceChangeListener(l)

    var dashboardUrl: String
        get() = prefs.getString("dashboard_url", "") ?: ""
        set(v) { prefs.edit().putString("dashboard_url", v.trim()).apply() }

    /**
     * The last address whose SlimDash gave its list of dashboards: the way back, with its access key, when
     * [dashboardUrl] is a page of another site.
     */
    var slimdashUrl: String
        get() = prefs.getString("slimdash_url", null) ?: dashboardUrl
        set(v) { if (v != prefs.getString("slimdash_url", null)) prefs.edit().putString("slimdash_url", v).apply() }

    /** Friendly name shown in Home Assistant, e.g. "Cuisine". */
    var friendlyName: String
        get() = prefs.getString("friendly_name", "") ?: ""
        set(v) { prefs.edit().putString("friendly_name", v.trim()).apply() }

    val isConfigured: Boolean get() = dashboardUrl.isNotEmpty() && friendlyName.isNotEmpty()

    /** Language of the app: "fr", "en", or [Lang.AUTO]. Written at once, as the app restarts just after. */
    var language: String
        get() = prefs.getString("language", Lang.AUTO) ?: Lang.AUTO
        set(v) { prefs.edit().putString("language", v).commit() }

    /** Reload the page every N seconds (0: never). Old WebViews tend to slow down after days. */
    var autoReloadSec: Int
        get() = prefs.getInt("auto_reload_s", prefs.getInt("auto_reload_min", 0) * 60) // minutes until 0.4.6
        set(v) { prefs.edit().putInt("auto_reload_s", if (v <= 0) 0 else v.coerceIn(MIN_RELOAD_S, MAX_RELOAD_S)).apply() }

    /** Screen rotation, a key of [DisplayOptions.ROTATIONS]. */
    var rotation: String
        get() = prefs.getString("rotation", "system") ?: "system"
        set(v) { prefs.edit().putString("rotation", v).apply() }

    /** Page zoom in percent (100: as the page asks). */
    var zoomPercent: Int
        get() = prefs.getInt("zoom_percent", 100)
        set(v) { prefs.edit().putInt("zoom_percent", v.coerceIn(DisplayOptions.ZOOM_MIN, DisplayOptions.ZOOM_MAX)).apply() }

    /** Zoom of the screensaver page; the one of the dashboard until it is set. */
    var standbyZoomPercent: Int
        get() = prefs.getInt("standby_zoom_percent", zoomPercent)
        set(v) { prefs.edit().putInt("standby_zoom_percent", v.coerceIn(DisplayOptions.ZOOM_MIN, DisplayOptions.ZOOM_MAX)).apply() }

    /** What standby does: a key of [Screen.MODES] (black screen, screensaver, screen off). */
    var standbyMode: String
        get() = prefs.getString("standby_mode", Screen.MODE_BLACK) ?: Screen.MODE_BLACK
        set(v) { prefs.edit().putString("standby_mode", v).apply() }

    /** Page shown by the screensaver standby mode; empty: black screen. */
    var screensaverUrl: String
        get() = prefs.getString("screensaver_url", "") ?: ""
        set(v) { prefs.edit().putString("screensaver_url", v.trim()).apply() }

    /** Standby after N seconds without a touch (0: never; at night, 60 s). */
    var standbyTimeoutSec: Int
        get() = prefs.getInt("standby_timeout_s", prefs.getInt("standby_timeout_min", 0) * 60) // minutes until 0.4.6
        set(v) { prefs.edit().putInt("standby_timeout_s", if (v <= 0) 0 else v.coerceIn(MIN_STANDBY_S, MAX_STANDBY_S)).apply() }

    /** Brightness of the app's window in percent, or -1 to follow Android. */
    var brightness: Int
        get() = prefs.getInt("brightness", -1)
        set(v) { prefs.edit().putInt("brightness", if (v < 0) -1 else v.coerceIn(1, 100)).apply() }

    /** Brightness of the screensaver and of the screen woken at night, in percent. */
    var dimBrightness: Int
        get() = prefs.getInt("dim_brightness", 10)
        set(v) { prefs.edit().putInt("dim_brightness", v.coerceIn(1, 100)).apply() }

    /** Night range: standby from [nightStart] to [nightEnd] (minutes after midnight). */
    var nightEnabled: Boolean
        get() = prefs.getBoolean("night_enabled", false)
        set(v) { prefs.edit().putBoolean("night_enabled", v).apply() }
    var nightStart: Int
        get() = prefs.getInt("night_start", 22 * 60)
        set(v) { prefs.edit().putInt("night_start", v.coerceIn(0, 1439)).apply() }
    var nightEnd: Int
        get() = prefs.getInt("night_end", 7 * 60)
        set(v) { prefs.edit().putInt("night_end", v.coerceIn(0, 1439)).apply() }

    /** Sources that wake the screen from standby (besides a touch and Home Assistant). */
    var wakeOnProximity: Boolean
        get() = prefs.getBoolean("wake_proximity", false)
        set(v) { prefs.edit().putBoolean("wake_proximity", v).apply() }
    var wakeOnMotion: Boolean
        get() = prefs.getBoolean("wake_motion", false)
        set(v) { prefs.edit().putBoolean("wake_motion", v).apply() }
    var wakeOnLight: Boolean
        get() = prefs.getBoolean("wake_light", false)
        set(v) { prefs.edit().putBoolean("wake_light", v).apply() }
    /** The other way round: the light wakes the screen when it falls below [wakeLightLux]. */
    var wakeLightInverted: Boolean
        get() = prefs.getBoolean("wake_light_inverted", false)
        set(v) { prefs.edit().putBoolean("wake_light_inverted", v).apply() }
    /** The light wakes the screen when it rises above this level (the room light turned on). */
    var wakeLightLux: Int
        get() = prefs.getInt("wake_light_lux", 50)
        set(v) { prefs.edit().putInt("wake_light_lux", v.coerceIn(1, 10000)).apply() }

    /** Sound level sensor (microphone), and waking the screen when the sound rises above [wakeSoundDb]. */
    var soundEnabled: Boolean
        get() = prefs.getBoolean("sound_enabled", false)
        set(v) { prefs.edit().putBoolean("sound_enabled", v).apply() }
    var wakeOnSound: Boolean
        get() = prefs.getBoolean("wake_sound", false)
        set(v) { prefs.edit().putBoolean("wake_sound", v).apply() }
    var wakeSoundDb: Int
        get() = prefs.getInt("wake_sound_db", 65)
        set(v) { prefs.edit().putInt("wake_sound_db", v.coerceIn(20, 90)).apply() }

    /** Camera (motion detection, still images) and waking the screen on a motion it sees. */
    /** Motion detection, images for Home Assistant and live video (see [RtspServer]). */
    var cameraEnabled: Boolean
        get() = prefs.getBoolean("camera_enabled", false)
        set(v) { prefs.edit().putBoolean("camera_enabled", v).apply() }
    /** The live video has the sound of the microphone: anyone on the local network can then listen. */
    var cameraSound: Boolean
        get() = prefs.getBoolean("camera_sound", false)
        set(v) { prefs.edit().putBoolean("camera_sound", v).apply() }
    var wakeOnCameraMotion: Boolean
        get() = prefs.getBoolean("wake_camera_motion", false)
        set(v) { prefs.edit().putBoolean("wake_camera_motion", v).apply() }
    var motionSensitivity: Int
        get() = prefs.getInt("motion_sensitivity", 50)
        set(v) { prefs.edit().putInt("motion_sensitivity", v.coerceIn(1, 100)).apply() }

    var webcamFps: Int
        get() = prefs.getInt("webcam_fps", 10)
        set(v) { prefs.edit().putInt("webcam_fps", v.coerceIn(1, 15)).apply() }
    /** One of [CameraSensor.resolutions], for example "640x480"; used while someone watches, the video or in Home Assistant. */
    var webcamResolution: String
        get() = prefs.getString("webcam_resolution", null) ?: CameraSensor.DEFAULT_RESOLUTION
        set(v) { prefs.edit().putString("webcam_resolution", v).apply() }
    var cameraBack: Boolean
        get() = prefs.getBoolean("camera_back", false)
        set(v) { prefs.edit().putBoolean("camera_back", v).apply() }

    /** Bluetooth proxy for Home Assistant (see [BluetoothProxy]). */
    var bluetoothProxy: Boolean
        get() = prefs.getBoolean("bluetooth_proxy", false)
        set(v) { prefs.edit().putBoolean("bluetooth_proxy", v).apply() }

    /** Looks for a new version of the app on GitHub once a day (see [Updates]). */
    var checkUpdates: Boolean
        get() = prefs.getBoolean("check_updates", true)
        set(v) { prefs.edit().putBoolean("check_updates", v).apply() }

    /** Also proposes the test versions, published from the dev branch. */
    var devUpdates: Boolean
        get() = prefs.getBoolean("dev_updates", false)
        set(v) { prefs.edit().putBoolean("dev_updates", v).apply() }

    /** Kiosk option: swallow the swipes that open the notification shade (see Kiosk). */
    var blockSwipes: Boolean
        get() = prefs.getBoolean("block_swipes", false)
        set(v) { prefs.edit().putBoolean("block_swipes", v).apply() }

    /** PIN of the local menu, kept as a salted hash; empty when the menu is not protected. */
    val hasPin: Boolean get() = !prefs.getString("pin_hash", null).isNullOrEmpty()

    fun setPin(pin: String?) {
        if (pin.isNullOrEmpty()) {
            prefs.edit().remove("pin_hash").remove("pin_salt").apply()
            return
        }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        prefs.edit()
            .putString("pin_salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString("pin_hash", hash(salt, pin))
            .apply()
    }

    fun checkPin(pin: String): Boolean {
        val stored = prefs.getString("pin_hash", null) ?: return true
        val salt = Base64.decode(prefs.getString("pin_salt", "") ?: "", Base64.DEFAULT)
        return java.security.MessageDigest.isEqual(stored.toByteArray(), hash(salt, pin).toByteArray())
    }

    private fun hash(salt: ByteArray, pin: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update(salt)
        var h = md.digest(pin.toByteArray(Charsets.UTF_8))
        repeat(9999) { h = md.digest(h) } // slows down a brute force of a short PIN
        return Base64.encodeToString(h, Base64.NO_WRAP)
    }

    /** Host name derived from the friendly name: "slimdash-cuisine". */
    val deviceName: String
        get() {
            val slug = java.text.Normalizer.normalize(friendlyName, java.text.Normalizer.Form.NFD)
                .replace(Regex("\\p{M}"), "")
                .lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(22)
            return "slimdash-" + slug.ifEmpty { macAddress.replace(":", "").takeLast(6).lowercase() }
        }

    /**
     * Virtual MAC address, stable for the installation: the real one cannot be read since Android 6.
     * Locally administered unicast address (second bit of the first byte set).
     */
    val macAddress: String
        get() = prefs.getString("mac", null) ?: ByteArray(6).let { b ->
            SecureRandom().nextBytes(b)
            b[0] = ((b[0].toInt() and 0xFC) or 0x02).toByte()
            val mac = b.joinToString(":") { String.format("%02X", it.toInt() and 0xFF) }
            prefs.edit().putString("mac", mac).apply()
            mac
        }

    /** Noise encryption key, base64 (the form Home Assistant asks for). */
    var apiKey: String
        get() = prefs.getString("api_key", null) ?: newKey().also { apiKey = it }
        set(v) { prefs.edit().putString("api_key", v.trim()).apply() }

    /** True once the entity has had a value: the hardware is really there, see [addOnceKnown]. */
    fun isKnown(objectId: String) = prefs.getBoolean("known_$objectId", false)
    fun setKnown(objectId: String) = prefs.edit().putBoolean("known_$objectId", true).apply()

    fun apiKeyBytes(): ByteArray = Base64.decode(apiKey, Base64.DEFAULT)

    companion object {
        /** Shorter delays would leave no time to use the page. */
        const val MIN_STANDBY_S = 5
        const val MAX_STANDBY_S = 4 * 3600
        const val MIN_RELOAD_S = 10
        const val MAX_RELOAD_S = 24 * 3600
        fun newKey(): String = ByteArray(32).let {
            SecureRandom().nextBytes(it)
            Base64.encodeToString(it, Base64.NO_WRAP)
        }

        /** PIN of the local menu: 4 to 8 digits. */
        fun isValidPin(pin: String): Boolean = pin.length in 4..8 && pin.all { it in '0'..'9' }

        fun isValidKey(key: String): Boolean = try {
            Base64.decode(key.trim(), Base64.DEFAULT).size == 32
        } catch (e: IllegalArgumentException) {
            false
        }
    }
}
