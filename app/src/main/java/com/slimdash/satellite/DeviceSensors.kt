package com.slimdash.satellite

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import com.slimdash.satellite.esphome.BinarySensorEntity
import com.slimdash.satellite.esphome.EntityCategory
import com.slimdash.satellite.esphome.EspHomeServer
import com.slimdash.satellite.esphome.SensorEntity
import com.slimdash.satellite.esphome.StateClass
import com.slimdash.satellite.esphome.StatefulEntity
import com.slimdash.satellite.esphome.TextSensorEntity
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The read-only entities of the device: battery, display state, environment sensors and system figures. Those of the
 * hardware come with their first value, as Android may declare sensors, or a battery, that the device does not have.
 * Values are sent only when they change, and noisy ones are rounded and throttled.
 */
class DeviceSensors(private val context: Context) {
    private val diag = EntityCategory.DIAGNOSTIC
    private val thread = HandlerThread("sensors").apply { start() }
    private val handler = Handler(thread.looper)
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    // ---- Battery ----
    private val battery = SensorEntity(entityMeta("battery", R.string.ha_battery, deviceClass = "battery", category = diag), "%")
    private val charging = BinarySensorEntity(entityMeta("charging", R.string.ha_charging, deviceClass = "battery_charging"))
    private val powerSource = TextSensorEntity(entityMeta("power_source", R.string.ha_power_source, icon = "mdi:power-plug"))
    private val batteryTemp = SensorEntity(
        entityMeta("battery_temperature", R.string.ha_battery_temperature, deviceClass = "temperature", category = diag), "°C", accuracyDecimals = 1)
    private val batteryVoltage = SensorEntity(
        entityMeta("battery_voltage", R.string.ha_battery_voltage, deviceClass = "voltage", category = diag), "V", accuracyDecimals = 2)
    private val batteryHealth = TextSensorEntity(entityMeta("battery_health", R.string.ha_battery_health, icon = "mdi:battery-heart-variant", category = diag))

    // ---- Display ----
    private val screen = BinarySensorEntity(entityMeta("screen", R.string.ha_screen, icon = "mdi:tablet"))
    private val shown = BinarySensorEntity(entityMeta("dashboard_shown", R.string.ha_dashboard_shown, icon = "mdi:application-outline"))
    private val url = TextSensorEntity(entityMeta("current_url", R.string.ha_current_url, icon = "mdi:web"))

    // ---- Environment (created only when Android declares the sensor) ----
    private var illuminance: SensorEntity? = null
    private var proximity: BinarySensorEntity? = null
    private var moved: BinarySensorEntity? = null
    private var pressure: SensorEntity? = null
    private var ambientTemp: SensorEntity? = null
    private var humidity: SensorEntity? = null

    // ---- System ----
    private val wifiSignal = SensorEntity(
        entityMeta("wifi_signal", R.string.ha_wifi_signal, deviceClass = "signal_strength", category = diag), "dBm")
    private val ip = TextSensorEntity(entityMeta("ip_address", R.string.ha_ip_address, icon = "mdi:ip-network", category = diag))
    private val uptime = SensorEntity(
        entityMeta("uptime", R.string.ha_uptime, deviceClass = "duration", category = diag), "s", StateClass.TOTAL_INCREASING)
    private val cpu = CpuLoad()
    private val cpuLoad = SensorEntity(entityMeta("cpu_load", R.string.ha_cpu_load, icon = "mdi:cpu-64-bit", category = diag), "%")
    private val ramFree = SensorEntity(
        entityMeta("ram_free", R.string.ha_ram_free, deviceClass = "data_size", icon = "mdi:memory", category = diag), "MB")
    private val storageFree = SensorEntity(
        entityMeta("storage_free", R.string.ha_storage_free, deviceClass = "data_size", icon = "mdi:harddisk", category = diag), "GB", accuracyDecimals = 1)
    private val appVersion = TextSensorEntity(entityMeta("app_version", R.string.ha_app_version, icon = "mdi:package-variant", category = diag))
    private val androidVersion = TextSensorEntity(entityMeta("android_version", R.string.ha_android_version, icon = "mdi:android", category = diag))

    /** Sensors declared, but never heard until now. */
    private var expected = emptyList<StatefulEntity<*>>()

    fun addTo(server: EspHomeServer, settings: Settings) {
        listOf(powerSource, screen, shown, url).forEach { server.addEntity(it) }
        server.addOnceKnown(settings, battery, listOf(charging))
        listOf(batteryTemp, batteryVoltage, batteryHealth).forEach { server.addOnceKnown(settings, it) }
        if (sensor(Sensor.TYPE_LIGHT) != null) illuminance = SensorEntity(
            entityMeta("illuminance", R.string.ha_illuminance, deviceClass = "illuminance"), "lx")
        if (sensor(Sensor.TYPE_PROXIMITY) != null) proximity = BinarySensorEntity(
            entityMeta("proximity", R.string.ha_proximity, icon = "mdi:hand-back-left-outline"))
        if (sensor(Sensor.TYPE_ACCELEROMETER) != null) moved = BinarySensorEntity(
            entityMeta("moved", R.string.ha_moved, deviceClass = "vibration"))
        if (sensor(Sensor.TYPE_PRESSURE) != null) pressure = SensorEntity(
            entityMeta("pressure", R.string.ha_pressure, deviceClass = "atmospheric_pressure"), "hPa", accuracyDecimals = 1)
        if (sensor(Sensor.TYPE_AMBIENT_TEMPERATURE) != null) ambientTemp = SensorEntity(
            entityMeta("temperature", R.string.ha_temperature, deviceClass = "temperature"), "°C", accuracyDecimals = 1)
        if (sensor(Sensor.TYPE_RELATIVE_HUMIDITY) != null) humidity = SensorEntity(
            entityMeta("humidity", R.string.ha_humidity, deviceClass = "humidity"), "%")
        illuminance?.let { server.addOnceKnown(settings, it, Screen.wakeEntities(Sensor.TYPE_LIGHT)) }
        proximity?.let { server.addOnceKnown(settings, it, Screen.wakeEntities(Sensor.TYPE_PROXIMITY)) }
        moved?.let { server.addOnceKnown(settings, it, Screen.wakeEntities(Sensor.TYPE_ACCELEROMETER)) }
        listOfNotNull(pressure, ambientTemp, humidity).forEach { server.addOnceKnown(settings, it) }
        expected = listOfNotNull(illuminance, proximity, moved, pressure, ambientTemp, humidity)
            .filterNot { settings.isKnown(it.objectId) }
        if (cpu.available) server.addEntity(cpuLoad)
        server.addOnceKnown(settings, wifiSignal) // none on a device connected by cable
        listOf(ip, uptime, ramFree, storageFree, appVersion, androidVersion).forEach { server.addEntity(it) }
    }

    fun start() {
        appVersion.publish(BuildConfigCompat.versionName(context))
        androidVersion.publish("${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        context.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        context.registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        })
        publishScreen()
        SatelliteBus.onDisplayState = { publishDisplay() }
        publishDisplay()
        listen(Sensor.TYPE_LIGHT, illuminance != null)
        listen(Sensor.TYPE_PROXIMITY, proximity != null)
        listen(Sensor.TYPE_ACCELEROMETER, moved != null)
        listen(Sensor.TYPE_PRESSURE, pressure != null)
        listen(Sensor.TYPE_AMBIENT_TEMPERATURE, ambientTemp != null)
        listen(Sensor.TYPE_RELATIVE_HUMIDITY, humidity != null)
        handler.post(systemPoll)
    }

    /** Before the server starts: gives new sensors the time to speak, for Home Assistant to get them all at once. */
    fun awaitFirstValues() {
        val until = SystemClock.elapsedRealtime() + FIRST_VALUES_MS
        while (expected.any { it.value == null } && SystemClock.elapsedRealtime() < until) Thread.sleep(100)
    }

    fun stop() {
        SatelliteBus.onDisplayState = null
        try { context.unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        try { context.unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        sensorManager.unregisterListener(listener)
        handler.removeCallbacksAndMessages(null)
        thread.quit()
    }

    private fun sensor(type: Int): Sensor? = sensorManager.getDefaultSensor(type)

    private fun listen(type: Int, wanted: Boolean) {
        val s = sensor(type) ?: return
        if (wanted) sensorManager.registerListener(listener, s, SensorManager.SENSOR_DELAY_NORMAL, handler)
    }

    // ---- Battery ----

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            powerSource.publish(when (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) {
                BatteryManager.BATTERY_PLUGGED_AC -> "AC"
                BatteryManager.BATTERY_PLUGGED_USB -> "USB"
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Wireless"
                0 -> "Battery"
                else -> "Other"
            })
            if (!hasBattery(i)) return
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            battery.publish(if (level >= 0 && scale > 0) Math.round(level * 100f / scale).toFloat() else null)
            charging.publish(i.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING)
            val t = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            batteryTemp.publish(if (t != Int.MIN_VALUE) t / 10f else null)
            val mv = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
            // Some devices report volts instead of millivolts.
            batteryVoltage.publish(if (mv > 0) (if (mv < 100) mv.toFloat() else mv / 1000f) else null)
            batteryHealth.publish(when (i.getIntExtra(BatteryManager.EXTRA_HEALTH, 0)) {
                BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
                BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheat"
                BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
                BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over voltage"
                BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "Failure"
                BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
                else -> null
            })
        }
    }

    /**
     * Wall panels and TV boxes have no battery. Android says so, or makes one up: a level, but no technology
     * ("Li-ion") nor health.
     */
    private fun hasBattery(i: Intent): Boolean {
        if (!i.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)) return false
        val health = i.getIntExtra(BatteryManager.EXTRA_HEALTH, 0)
        return !i.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY).isNullOrBlank() ||
            health > BatteryManager.BATTERY_HEALTH_UNKNOWN
    }

    // ---- Display ----

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = publishScreen()
    }

    @Suppress("DEPRECATION")
    private fun publishScreen() {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        screen.publish(if (Build.VERSION.SDK_INT >= 20) pm.isInteractive else pm.isScreenOn)
    }

    private fun publishDisplay() {
        shown.publish(SatelliteBus.shown)
        url.publish(SatelliteBus.url?.let { SlimDashProbe.hideKey(it) })
    }

    // ---- Environment ----

    private var lastLux = -1f
    private var lastLuxAt = 0L
    private val gravity = FloatArray(3)
    private var gravityReady = false
    private val movedOff = Runnable { moved?.publish(false) }

    private val listener = object : SensorEventListener {
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

        override fun onSensorChanged(e: SensorEvent) {
            when (e.sensor.type) {
                Sensor.TYPE_LIGHT -> { Screen.onLight(e.values[0]); light(e.values[0]) }
                Sensor.TYPE_PROXIMITY -> {
                    val near = e.values[0] < minOf(e.sensor.maximumRange, 5f)
                    Screen.onProximity(near)
                    proximity?.publish(near)
                }
                Sensor.TYPE_ACCELEROMETER -> accel(e.values)
                Sensor.TYPE_PRESSURE -> pressure?.publish(Math.round(e.values[0] * 10) / 10f)
                Sensor.TYPE_AMBIENT_TEMPERATURE -> ambientTemp?.publish(Math.round(e.values[0] * 10) / 10f)
                Sensor.TYPE_RELATIVE_HUMIDITY -> humidity?.publish(Math.round(e.values[0]).toFloat())
            }
        }
    }

    /** Light changes all the time: sent when it moves by 10 % (or 5 lx), at most once a second. */
    private fun light(lux: Float) {
        val now = SystemClock.elapsedRealtime()
        val change = abs(lux - lastLux)
        if (lastLux >= 0 && (change < 5f && change < lastLux * 0.1f || now - lastLuxAt < 1000)) return
        lastLux = lux
        lastLuxAt = now
        illuminance?.publish(Math.round(lux).toFloat())
    }

    /** "Moved": a jolt away from the slow (gravity) part of the acceleration; stays on for 3 s. */
    private fun accel(v: FloatArray) {
        if (!gravityReady) {
            v.copyInto(gravity)
            gravityReady = true
            moved?.publish(false)
            return
        }
        var sum = 0f
        for (i in 0..2) {
            gravity[i] = 0.9f * gravity[i] + 0.1f * v[i]
            val d = v[i] - gravity[i]
            sum += d * d
        }
        if (sqrt(sum) > MOVE_THRESHOLD) {
            Screen.onMotion()
            moved?.publish(true)
            handler.removeCallbacks(movedOff)
            handler.postDelayed(movedOff, 3000)
        }
    }

    // ---- System ----

    private val systemPoll = object : Runnable {
        override fun run() {
            try { pollSystem() } catch (e: Exception) { /* a figure missing on this device: keep the others */ }
            handler.postDelayed(this, SYSTEM_PERIOD_MS)
        }
    }

    @Suppress("DEPRECATION")
    private fun pollSystem() {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val info = wifi.connectionInfo
        val addr = info?.ipAddress ?: 0
        wifiSignal.publish(if (addr != 0) info!!.rssi.toFloat() else null)
        ip.publish(if (addr != 0) "${addr and 0xFF}.${addr shr 8 and 0xFF}.${addr shr 16 and 0xFF}.${addr shr 24 and 0xFF}" else cableAddress())
        cpu.percent()?.let { cpuLoad.publish(Math.round(it).toFloat()) }
        uptime.publish((SystemClock.elapsedRealtime() / 1000).toFloat())
        val mem = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mem)
        ramFree.publish((mem.availMem / 1_000_000).toFloat())
        val fs = StatFs(Environment.getDataDirectory().path)
        storageFree.publish(Math.round(fs.availableBytes / 1e8).toFloat() / 10f)
    }

    /** IPv4 address of a device connected by cable. */
    private fun cableAddress(): String? = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { it.name.startsWith("eth") && it.isUp }
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress

    companion object {
        private const val FIRST_VALUES_MS = 3000L
        private const val MOVE_THRESHOLD = 1.2f // m/s², above the noise of a still device
        private const val SYSTEM_PERIOD_MS = 60_000L
    }
}
