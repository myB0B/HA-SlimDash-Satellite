package com.slimdash.satellite

import android.os.Handler
import android.os.Looper
import androidx.multidex.MultiDexApplication

class SatelliteApp : MultiDexApplication() {
    override fun onCreate() {
        super.onCreate()
        Lang.init(this)
        Kiosk.installCrashWatchdog(this)
    }
}

/** Links the ESPHome service and the display activity, which run in the same process. */
object SatelliteBus {
    private val main = Handler(Looper.getMainLooper())

    /** Set by the activity while it is alive. */
    @Volatile var display: DisplayControl? = null

    fun onMain(block: () -> Unit) { main.post(block) }

    /** Display state, for the sensors: the dashboard in front, and the address it shows. */
    @Volatile var shown = false
        private set
    @Volatile var url: String? = null
        private set

    /** Set by the service's sensors: called when [shown] or [url] change. */
    @Volatile var onDisplayState: (() -> Unit)? = null

    fun displayState(shown: Boolean = this.shown, url: String? = this.url) {
        this.shown = shown
        this.url = url
        onDisplayState?.invoke()
    }

    /** Set by the service: publishes the settings again after a change made on the device (setup, menu). */
    @Volatile var settingsChangedLocally: (() -> Unit)? = null

    /** Set by the service: the sound settings or the microphone permission changed on the device. */
    @Volatile var soundChangedLocally: (() -> Unit)? = null

    /** Set by the service: the camera settings or the camera permission changed on the device. */
    @Volatile var cameraChangedLocally: (() -> Unit)? = null

    /** Set by the service: the Bluetooth proxy setting or its permissions changed on the device. */
    @Volatile var bluetoothChangedLocally: (() -> Unit)? = null

    /** Set by the local menu while it is shown: something it displays, kept outside the settings, changed. */
    @Volatile var menuRefresh: (() -> Unit)? = null

    /** People watching the webcam now, for the light on the screen. */
    @Volatile var webcamViewers = 0

    /** Set by the service: publishes the kiosk options again after a change made on the device. */
    @Volatile var kioskChangedLocally: (() -> Unit)? = null

    /** Sends a line to the Android log and to Home Assistant (set by the service). */
    @Volatile var logger: ((com.slimdash.satellite.esphome.LogLevel, String) -> Unit)? = null

    fun log(level: com.slimdash.satellite.esphome.LogLevel, msg: String) {
        val l = logger
        if (l != null) l(level, msg) else android.util.Log.i(TAG, msg)
    }
}

/** What Home Assistant can ask the display activity. Called on the main thread. */
interface DisplayControl {
    /** The number of people watching the webcam changed. */
    fun webcamChanged()
    fun reloadPage()

    /** Applies the kiosk options again (after a change from Home Assistant). */
    fun applyKioskOptions(changed: KioskChange)

    /** The settings changed (dashboard, address, auto reload): load and schedule again if needed. */
    fun settingsChanged()

    /** Empties the WebView cache (after a SlimDash update on an old WebView) and loads the page again. */
    fun clearCacheAndReload()

    /** A certificate was accepted or forgotten (see [Certs]): load the page again with it. */
    fun certificatesChanged()

    /** Standby or brightness changed (see [Screen]): show, dim or hide the dashboard. */
    fun applyScreen()

    /** Asks the user for the permissions the enabled features need (microphone, camera, location for Bluetooth). */
    fun askPermissions()

    /** Picture of the dashboard (or the offline page) as shown, without the standby layers; null if not laid out. */
    fun snapshot(): android.graphics.Bitmap?

    /** [OnScreenMessage] shown, replaced or closed: show it over the dashboard, or remove it. */
    fun messageChanged()

    /** Leaves the kiosk (local menu): the display closes, the service stays for Home Assistant. */
    fun leave()
}

enum class KioskChange { BLOCK_SWIPES, LAUNCHER }

const val TAG = "SlimDashSatellite"
