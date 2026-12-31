package com.slimdash.satellite

import android.annotation.SuppressLint
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.slimdash.satellite.esphome.ButtonEntity
import com.slimdash.satellite.esphome.Entity
import com.slimdash.satellite.esphome.EntityCategory
import com.slimdash.satellite.esphome.EspHomeServer
import com.slimdash.satellite.esphome.LightEntity
import com.slimdash.satellite.esphome.LightState
import com.slimdash.satellite.esphome.LogLevel
import com.slimdash.satellite.esphome.NumberEntity
import com.slimdash.satellite.esphome.NumberMode
import com.slimdash.satellite.esphome.SelectEntity
import com.slimdash.satellite.esphome.SwitchEntity
import com.slimdash.satellite.esphome.TextEntity
import com.slimdash.satellite.esphome.TimeEntity
import java.util.Calendar

/**
 * The screen as a light in Home Assistant: on = the dashboard, off = standby (black screen, screensaver or
 * screen really off). Standby also comes after a time without touch and during the night range.
 * The state lives on the main thread; the display activity reads it in applyScreen().
 */
@SuppressLint("StaticFieldLeak") // application context only
object Screen {
    const val MODE_BLACK = "black"
    const val MODE_SCREENSAVER = "screensaver"
    private const val NO_DASHBOARD = "None"
    const val MODE_OFF = "off"

    class Mode(val key: String, val haLabel: String, val label: Int)

    val MODES = listOf(
        Mode(MODE_BLACK, "Black screen", R.string.standby_black),
        Mode(MODE_SCREENSAVER, "Screensaver", R.string.standby_screensaver),
        Mode(MODE_OFF, "Screen off", R.string.standby_off),
    )

    private val main = Handler(Looper.getMainLooper())
    private var context: Context? = null
    private lateinit var settings: Settings
    private var io: Handler? = null

    /** True while in standby. */
    var asleep = false
        private set
    private var lastActivity = SystemClock.elapsedRealtime()
    private var wasNight = false
    /** The screen is really off, by lockNow() or on the device: waking needs to turn it on again. */
    var isOff = false
        private set
    /** Turned off on the device (power button): the sensors leave it off. */
    private var offByHand = false
    private var cpuLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private fun log(level: LogLevel, msg: String) = SatelliteBus.log(level, msg)

    // ---- Home Assistant entities ----

    private val light = LightEntity(entityMeta("screen_light", R.string.ha_screen_light, icon = "mdi:tablet-dashboard")) { on, brightness ->
        main.post {
            if (brightness != null) setBrightness(Math.round(brightness * 100).coerceIn(1, 100))
            when (on) {
                true -> wake("Home Assistant")
                false -> sleep("Home Assistant")
                null -> {} // brightness only: already applied
            }
        }
    }

    private val mode = SelectEntity(
        entityMeta("standby_mode", R.string.ha_standby_mode, icon = "mdi:sleep", category = EntityCategory.CONFIG),
        MODES.map { it.haLabel },
    ) { label ->
        val m = MODES.firstOrNull { it.haLabel == label } ?: return@SelectEntity
        main.post { setMode(m.key) }
    }

    private val screensaverUrl = TextEntity(
        entityMeta("screensaver_url", R.string.ha_screensaver_url, icon = "mdi:image-frame", category = EntityCategory.CONFIG),
        maxLength = 255,
    ) { text ->
        main.post {
            val t = text.trim()
            val address = if (t.isEmpty()) "" else SlimDashProbe.withKey(t, settings.slimdashUrl)
            if (address == null) log(LogLevel.WARN, "Screensaver URL refused (http:// or https:// expected): $text")
            else setStandbyAddress(address)
            changed()
        }
    }

    /** A view of a SlimDash dashboard; [first]: the one shown when the address names no view. */
    class DashboardPage(val name: String, val view: String?, val first: Boolean)

    /** What the screen and standby can show, title → page (read by DisplayCommands, empty until then). */
    @Volatile var dashboards: Map<String, DashboardPage> = emptyMap()
        private set

    /** The same as the screensaver URL, chosen among the dashboards of SlimDash. */
    private val standbyDashboard = SelectEntity(
        entityMeta("standby_dashboard", R.string.ha_standby_dashboard, icon = "mdi:view-dashboard-outline", category = EntityCategory.CONFIG),
        listOf(NO_DASHBOARD),
    ) { label -> main.post { setStandbyDashboard(if (label == NO_DASHBOARD) null else dashboards[label] ?: return@post) } }

    fun setDashboards(map: Map<String, DashboardPage>) {
        dashboards = map
        standbyDashboard.options = listOf(NO_DASHBOARD) + map.keys
        main.post { publish() }
    }

    /** Main thread. Choosing a dashboard also selects the screensaver mode, the only one that shows it. */
    fun setStandbyDashboard(page: DashboardPage?) {
        if (page == null) settings.screensaverUrl = "" else setStandbyAddress(address(page) ?: return)
        changed()
    }

    /** Main thread. An address also selects the screensaver mode; none leaves the mode alone (black screen). */
    fun setStandbyAddress(address: String) {
        settings.screensaverUrl = address
        if (address.isNotEmpty() && settings.standbyMode != MODE_SCREENSAVER) setMode(MODE_SCREENSAVER)
    }

    /** Address of a page of the list, with the access key. */
    fun address(page: DashboardPage): String? {
        val (base, key) = SlimDashProbe.split(settings.slimdashUrl) ?: return null
        return SlimDashProbe.dashboardUrl(base, page.name, key, if (page.first) null else page.view)
    }

    /** Title of the dashboard and view shown in standby; null for another page. */
    fun standbyDashboardTitle(): String? = dashboardTitle(settings.screensaverUrl)

    /** Title of the dashboard and view of an address; null for a page that is not in the list. */
    fun dashboardTitle(url: String): String? {
        if (url.isEmpty()) return null
        if (SlimDashProbe.split(url)?.first != SlimDashProbe.split(settings.slimdashUrl)?.first) return null
        val uri = android.net.Uri.parse(url)
        val name = uri.pathSegments.singleOrNull() ?: return null
        val view = uri.getQueryParameter("view")
        return dashboards.entries.firstOrNull { (_, p) ->
            p.name == name && (if (view.isNullOrEmpty()) p.first else p.view == view)
        }?.key
    }

    private val timeout = NumberEntity(
        entityMeta("standby_timeout", R.string.ha_standby_timeout, icon = "mdi:timer-sand", category = EntityCategory.CONFIG),
        min = 0f, max = Settings.MAX_STANDBY_S.toFloat(), step = 1f, unit = "s", mode = NumberMode.BOX,
    ) { v -> main.post { settings.standbyTimeoutSec = v.toInt(); changed() } }

    /** The same as turning the light off, easier to find. */
    private val standbyNow = ButtonEntity(entityMeta("standby_now", R.string.ha_standby_now, icon = "mdi:power-sleep")) {
        main.post { sleep("Home Assistant") }
    }

    /** The one by day, which the light sets too; 0 follows Android. */
    private val brightness = NumberEntity(
        entityMeta("brightness", R.string.ha_brightness, icon = "mdi:brightness-6", category = EntityCategory.CONFIG),
        min = 0f, max = 100f, step = 1f, unit = "%", mode = NumberMode.SLIDER,
    ) { v -> main.post { settings.brightness = v.toInt().takeIf { it > 0 } ?: -1; changed() } }

    private val dim = NumberEntity(
        entityMeta("dim_brightness", R.string.ha_dim_brightness, icon = "mdi:brightness-4", category = EntityCategory.CONFIG),
        min = 1f, max = 100f, step = 1f, unit = "%", mode = NumberMode.SLIDER,
    ) { v -> main.post { settings.dimBrightness = v.toInt(); changed() } }

    private val night = SwitchEntity(
        entityMeta("night_mode", R.string.ha_night_mode, icon = "mdi:weather-night", category = EntityCategory.CONFIG)
    ) { on -> main.post { settings.nightEnabled = on; changed() } }

    private val nightStart = TimeEntity(
        entityMeta("night_start", R.string.ha_night_start, icon = "mdi:weather-sunset-down", category = EntityCategory.CONFIG)
    ) { m -> main.post { settings.nightStart = m; changed() } }

    private val nightEnd = TimeEntity(
        entityMeta("night_end", R.string.ha_night_end, icon = "mdi:weather-sunset-up", category = EntityCategory.CONFIG)
    ) { m -> main.post { settings.nightEnd = m; changed() } }

    // Wake sources, only for the sensors the device has.
    private val wakeProximity = SwitchEntity(
        entityMeta("wake_on_proximity", R.string.ha_wake_on_proximity, icon = "mdi:hand-wave-outline", category = EntityCategory.CONFIG)
    ) { on -> main.post { settings.wakeOnProximity = on; changed() } }

    private val wakeMotion = SwitchEntity(
        entityMeta("wake_on_motion", R.string.ha_wake_on_motion, icon = "mdi:vibrate", category = EntityCategory.CONFIG)
    ) { on -> main.post { settings.wakeOnMotion = on; changed() } }

    private val wakeLight = SwitchEntity(
        entityMeta("wake_on_light", R.string.ha_wake_on_light, icon = "mdi:lightbulb-on-outline", category = EntityCategory.CONFIG)
    ) { on -> main.post { settings.wakeOnLight = on; changed() } }

    private val wakeLightLux = NumberEntity(
        entityMeta("wake_light_threshold", R.string.ha_wake_light_threshold, icon = "mdi:brightness-7", category = EntityCategory.CONFIG),
        min = 1f, max = 10000f, step = 1f, unit = "lx", mode = NumberMode.BOX,
    ) { v -> main.post { settings.wakeLightLux = v.toInt(); changed() } }

    private val wakeLightInverted = SwitchEntity(
        entityMeta("wake_light_inverted", R.string.ha_wake_light_inverted, icon = "mdi:lightbulb-off-outline", category = EntityCategory.CONFIG)
    ) { on -> main.post { settings.wakeLightInverted = on; changed() } }

    fun addTo(server: EspHomeServer) {
        listOf(light, brightness, standbyNow, mode, standbyDashboard, screensaverUrl, timeout, dim, night, nightStart, nightEnd).forEach { server.addEntity(it) }
    }

    /** The settings that need a sensor: added with it (see [DeviceSensors]). */
    fun wakeEntities(sensorType: Int): List<Entity> = when (sensorType) {
        Sensor.TYPE_PROXIMITY -> listOf(wakeProximity)
        Sensor.TYPE_ACCELEROMETER -> listOf(wakeMotion)
        Sensor.TYPE_LIGHT -> listOf(wakeLight, wakeLightLux, wakeLightInverted)
        else -> emptyList()
    }

    // ---- Wake by sensors (called on the sensors' thread) ----

    @Volatile private var wasNear = false
    /** Light below the threshold at the last reading; null until the first reading. */
    @Volatile private var luxBelow: Boolean? = null

    fun onProximity(near: Boolean) {
        val approached = near && !wasNear
        wasNear = near
        if (approached && ::settings.isInitialized && settings.wakeOnProximity) main.post { wakeBySensor("proximity") }
    }

    fun onMotion() {
        if (::settings.isInitialized && settings.wakeOnMotion) main.post { wakeBySensor("vibration") }
    }

    /** True while the motion sensor of the camera is on. */
    @Volatile private var cameraMotion = false

    /**
     * Follows the motion sensor of the camera, which stays on for a while after the last motion. When the camera wakes
     * the screen, the time before standby only starts once the sensor is off: no standby while it is on (see [tick]).
     */
    fun onCameraMotion(on: Boolean) {
        val ended = cameraMotion && !on
        cameraMotion = on
        if (!::settings.isInitialized || !settings.wakeOnCameraMotion) return
        if (on) main.post { wakeBySensor("camera motion") }
        else if (ended) main.post { lastActivity = SystemClock.elapsedRealtime() }
    }

    fun onLight(lux: Float) {
        if (!::settings.isInitialized) return
        val below = lux < settings.wakeLightLux
        val before = luxBelow
        luxBelow = below
        if (!settings.wakeOnLight || before == null || before == below || below != settings.wakeLightInverted) return
        // The screen going dark takes its own light away: that is not the room getting darker.
        if (below && SystemClock.elapsedRealtime() - sleptAt < OWN_LIGHT_MS) return
        main.post { wakeBySensor("light (${Math.round(lux)} lx)") }
    }

    // ---- Life cycle (main thread) ----

    /** Reads the settings; the display may ask for the brightness before the service has started. */
    fun init(context: Context) {
        if (!::settings.isInitialized) settings = Settings(context.applicationContext)
    }

    fun start(context: Context) {
        init(context)
        this.context = context.applicationContext
        io = Handler(HandlerThread("screen").apply { start() }.looper)
        context.applicationContext.registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        })
        if (!interactive()) turnedOffOnDevice()
        wasNight = false
        main.removeCallbacks(tick)
        main.post(tick)
        publish()
    }

    fun stop() {
        main.removeCallbacks(tick)
        try { context?.unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        releaseLocks()
        io?.looper?.quit()
        io = null
        context = null
    }

    /** A setting changed on the device (menu) or from Home Assistant. */
    fun changed() {
        if (context == null) return
        apply() // a new night range takes effect at the next tick (20 s at most)
    }

    // ---- Standby ----

    /** A touch on the dashboard. Returns true when it woke the screen (the touch is then not passed to the page). */
    fun userActivity(): Boolean {
        lastActivity = SystemClock.elapsedRealtime()
        if (!asleep) return false
        wake("touch")
        return true
    }

    /** When the screen last went to standby: the camera ignores the change of light it makes. */
    @Volatile var sleptAt = 0L
        private set

    fun sleep(reason: String) {
        if (asleep || context == null) return
        asleep = true
        sleptAt = SystemClock.elapsedRealtime()
        log(LogLevel.INFO, "Standby (${settings.standbyMode}) by $reason")
        if (settings.standbyMode == MODE_OFF) turnOff()
        apply()
    }

    fun wake(reason: String) {
        lastActivity = SystemClock.elapsedRealtime()
        if (!asleep || context == null) return
        asleep = false
        offByHand = false
        log(LogLevel.INFO, "Screen woken by $reason")
        if (isOff) turnOn()
        apply()
    }

    /** Motion, light, sound…: they do not undo the power button. */
    fun wakeBySensor(reason: String) { if (!offByHand) wake(reason) }

    /** The screen was turned on or off on the device (power button): standby follows. */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            // The real state, as the news may come late, after the app changed it again.
            val on = interactive()
            if (on && isOff) {
                isOff = false
                releaseLocks()
                wake("power button")
            } else if (!on && !isOff) {
                turnedOffOnDevice()
            }
        }
    }

    private fun interactive(): Boolean {
        val pm = context?.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        @Suppress("DEPRECATION")
        return if (android.os.Build.VERSION.SDK_INT >= 20) pm.isInteractive else pm.isScreenOn
    }

    /** Same state as the standby "screen off", so that Home Assistant sees it and can turn the screen on again. */
    private fun turnedOffOnDevice() {
        isOff = true
        offByHand = true
        asleep = true
        sleptAt = SystemClock.elapsedRealtime()
        keepReachable()
        log(LogLevel.INFO, "Screen turned off on the device")
        apply()
    }

    private val tick = object : Runnable {
        override fun run() {
            val n = isNight()
            if (n != wasNight) {
                wasNight = n
                if (n) sleep("night range") else wake("end of night range")
            } else if (!asleep && SatelliteBus.shown) {
                val seconds = settings.standbyTimeoutSec.takeIf { it > 0 } ?: if (n) 60 else 0
                if (cameraMotion && settings.wakeOnCameraMotion) lastActivity = SystemClock.elapsedRealtime()
                if (seconds > 0 && SystemClock.elapsedRealtime() - lastActivity >= seconds * 1000L) sleep("inactivity")
            }
            main.postDelayed(this, TICK_MS)
        }
    }

    fun isNight(): Boolean {
        if (!settings.nightEnabled) return false
        val c = Calendar.getInstance()
        val now = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        val s = settings.nightStart
        val e = settings.nightEnd
        return when {
            s == e -> false
            s < e -> now in s until e
            else -> now >= s || now < e
        }
    }

    // ---- Brightness ----

    /** Window brightness for the activity: -1 follows Android, 0 is the darkest. */
    fun windowBrightness(): Float = when {
        asleep && mode() == MODE_SCREENSAVER -> settings.dimBrightness / 100f
        asleep -> 0f
        isNight() -> settings.dimBrightness / 100f
        settings.brightness < 0 -> -1f
        else -> settings.brightness / 100f
    }

    /** Standby mode in effect: the screensaver needs an address, screen off needs the device admin. */
    fun mode(): String {
        val m = settings.standbyMode
        if (m == MODE_SCREENSAVER && settings.screensaverUrl.isEmpty()) return MODE_BLACK
        return m
    }

    /** Brightness from Home Assistant or the menu: the dim one at night, the normal one by day. */
    fun setBrightness(percent: Int) {
        if (isNight()) settings.dimBrightness = percent else settings.brightness = percent
        apply()
    }

    fun setMode(key: String) {
        settings.standbyMode = key
        if (key != MODE_OFF) Admin.remove(context ?: return) // no longer needed: the app can be uninstalled again
        apply()
    }

    /** Brightness the light shows in Home Assistant (0 to 1). */
    private fun shownBrightness(): Float {
        val p = if (isNight()) settings.dimBrightness else settings.brightness
        if (p > 0) return p / 100f
        val c = context ?: return 1f
        return try {
            android.provider.Settings.System.getInt(c.contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f
        } catch (e: Exception) { 1f }
    }

    private fun apply() {
        SatelliteBus.display?.applyScreen()
        publish()
    }

    private fun publish() {
        if (context == null) return
        val state = LightState(!asleep, shownBrightness().coerceIn(0f, 1f))
        val m = MODES.firstOrNull { it.key == settings.standbyMode }?.haLabel
        val url = SlimDashProbe.hideKey(settings.screensaverUrl).take(255)
        val sd = if (url.isEmpty()) NO_DASHBOARD else standbyDashboardTitle()
        val t = settings.standbyTimeoutSec.toFloat()
        val b = settings.brightness.coerceAtLeast(0).toFloat()
        val d = settings.dimBrightness.toFloat()
        val n = settings.nightEnabled
        val s = settings.nightStart
        val e = settings.nightEnd
        val wp = settings.wakeOnProximity
        val wm = settings.wakeOnMotion
        val wl = settings.wakeOnLight
        val lux = settings.wakeLightLux.toFloat()
        val li = settings.wakeLightInverted
        // Sending goes through the network: not on the main thread.
        io?.post {
            light.publish(state)
            brightness.publish(b)
            mode.publish(m)
            standbyDashboard.publish(sd)
            screensaverUrl.publish(url)
            timeout.publish(t)
            dim.publish(d)
            night.publish(n)
            nightStart.publish(s)
            nightEnd.publish(e)
            wakeProximity.publish(wp) // entities the device lacks are not on the server: nothing is sent
            wakeMotion.publish(wm)
            wakeLight.publish(wl)
            wakeLightLux.publish(lux)
            wakeLightInverted.publish(li)
        }
    }

    // ---- Screen really off (device admin) ----

    private fun turnOff() {
        val c = context ?: return
        if (!Admin.isActive(c)) {
            log(LogLevel.WARN, "Screen off needs the device admin (local menu): black screen instead")
            return
        }
        keepReachable()
        isOff = true
        try {
            (c.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager).lockNow()
        } catch (e: SecurityException) {
            log(LogLevel.WARN, "Cannot turn the screen off: $e")
            isOff = false
            releaseLocks()
        }
    }

    /** The CPU and the Wi-Fi stay awake, so that Home Assistant can still wake the screen. */
    @SuppressLint("WakelockTimeout")
    private fun keepReachable() {
        val c = context ?: return
        releaseLocks()
        val pm = c.getSystemService(Context.POWER_SERVICE) as PowerManager
        cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "slimdash:standby").apply { acquire() }
        @Suppress("DEPRECATION")
        wifiLock = (c.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "slimdash:standby").apply { acquire() }
    }

    @Suppress("DEPRECATION")
    private fun turnOn() {
        val c = context ?: return
        isOff = false
        val pm = c.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "slimdash:wake",
        ).acquire(5000)
        // The display shows over the lock screen and turns the screen on as it comes to the front.
        try {
            c.startActivity(Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            log(LogLevel.WARN, "Cannot bring the display back: $e")
        }
        releaseLocks()
    }

    private fun releaseLocks() {
        cpuLock?.let { if (it.isHeld) it.release() }
        cpuLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    private const val TICK_MS = 1000L
    /** After standby starts, how long a fall of the light may come from the screen itself. */
    private const val OWN_LIGHT_MS = 3000L

    /** Device admin, used only to turn the screen off (lockNow). */
    object Admin {
        fun component(c: Context) = ComponentName(c, AdminReceiver::class.java)

        fun isActive(c: Context) =
            (c.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager).isAdminActive(component(c))

        /** Screen of Android where the user accepts the device admin. */
        fun requestIntent(c: Context): Intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
            .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, component(c))
            .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, c.getString(R.string.admin_explanation))

        fun remove(c: Context) {
            if (isActive(c)) (c.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager).removeActiveAdmin(component(c))
        }
    }
}

class AdminReceiver : DeviceAdminReceiver()
