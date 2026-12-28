package com.slimdash.satellite

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.slimdash.satellite.esphome.ButtonEntity
import com.slimdash.satellite.esphome.DeviceInfo
import com.slimdash.satellite.esphome.EntityCategory
import com.slimdash.satellite.esphome.EspHomeServer
import com.slimdash.satellite.esphome.LogLevel
import com.slimdash.satellite.esphome.SwitchEntity
import java.net.InetAddress
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo as MdnsServiceInfo

/**
 * Foreground service that keeps the ESPHome API server and its mDNS announcement alive,
 * independently of the display activity.
 */
class SatelliteService : Service() {
    private var server: EspHomeServer? = null
    private var jmdns: JmDNS? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var stopped = false
    private var sensors: DeviceSensors? = null
    private var commands: DisplayCommands? = null
    private var sound: SoundSensor? = null
    private var camera: CameraSensor? = null
    private var speaker: Speaker? = null
    private var bluetooth: BluetoothProxy? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundCompat()
        val settings = Settings(this)
        Certs.init(this)
        val info = DeviceInfo(
            name = settings.deviceName,
            friendlyName = settings.friendlyName.ifEmpty { "SlimDash Satellite" },
            macAddress = settings.macAddress,
            hardware = hardwareName(),
            projectVersion = BuildConfigCompat.versionName(this),
        )
        val srv = EspHomeServer(info, settings.apiKeyBytes()) { level, msg -> log(level, msg) }
        server = srv
        SatelliteBus.logger = { level, msg -> log(level, msg) }
        val sensors = DeviceSensors(this).also { this.sensors = it }
        sensors.addTo(srv, settings)
        srv.addEntity(ButtonEntity(entityMeta("reload", R.string.ha_reload, icon = "mdi:refresh")) {
            SatelliteBus.onMain { SatelliteBus.display?.reloadPage() }
        })
        srv.addEntity(ButtonEntity(entityMeta("restart", R.string.ha_restart, deviceClass = "restart", category = EntityCategory.CONFIG)) {
            log(LogLevel.INFO, "Restart requested by Home Assistant")
            SatelliteBus.onMain { Kiosk.restartApp(this) }
        })
        addKioskEntities(srv, settings)
        val commands = DisplayCommands(settings) { level, msg -> log(level, msg) }.also { this.commands = it }
        commands.addTo(srv)
        commands.start()
        Screen.addTo(srv)
        val sound = SoundSensor(this, settings) { level, msg -> log(level, msg) }.also { this.sound = it }
        sound.addTo(srv)
        sound.start()
        val camera = CameraSensor(this, settings, sound) { level, msg -> log(level, msg) }.also { this.camera = it }
        camera.addTo(srv)
        camera.start()
        ScreenCapture { level, msg -> log(level, msg) }.addTo(srv)
        OnScreenMessage.addTo(srv) { level, msg -> log(level, msg) }
        val speaker = Speaker(this) { level, msg -> log(level, msg) }.also { this.speaker = it }
        speaker.addTo(srv)
        speaker.start()
        if (BluetoothProxy.supported(this)) {
            bluetooth = BluetoothProxy(this, settings) { level, msg -> log(level, msg) }.also { it.addTo(srv); it.start() }
        }
        Updates.start(this, settings) { level, msg -> log(level, msg) }
        Updates.addTo(srv)
        Screen.start(this)
        sensors.start()
        // Network work is not allowed on the main thread.
        Thread({
            // Home Assistant reads the dashboard options when it connects: get them first.
            try { commands.loadOptions() } catch (e: Throwable) { log(LogLevel.WARN, "Dashboard list unavailable: $e") }
            sensors.awaitFirstValues()
            camera.awaitTrial()
            // After a restart with new settings, the previous server may still hold the port for a moment.
            var attempt = 0
            while (true) {
                try {
                    srv.start()
                    break
                } catch (e: java.net.BindException) {
                    if (++attempt >= 10) { log(LogLevel.ERROR, "ESPHome server failed to start: $e"); return@Thread }
                    Thread.sleep(500)
                } catch (e: Throwable) {
                    log(LogLevel.ERROR, "ESPHome server failed to start: $e")
                    return@Thread
                }
            }
            // Without mDNS the device still works: it can be added in Home Assistant by its IP address.
            try {
                announce(info, srv)
            } catch (e: Throwable) {
                log(LogLevel.ERROR, "mDNS announcement failed: $e")
            }
        }, "satellite-start").start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= 30) startForegroundCompat()
        // After a boot, an update or a restart of the service by Android (crash, low memory): show the display.
        val show = intent == null || intent.getBooleanExtra(EXTRA_SHOW_DISPLAY, false)
        if (show && SatelliteBus.display == null) showDisplay()
        return START_STICKY
    }

    private fun showDisplay() {
        try {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            log(LogLevel.WARN, "Cannot show the display from the background: $e")
        }
    }

    /** Kiosk options, as configuration entities of the device in Home Assistant. */
    private fun addKioskEntities(srv: EspHomeServer, settings: Settings) {
        lateinit var block: SwitchEntity
        block = SwitchEntity(entityMeta("block_swipes", R.string.ha_block_swipes, icon = "mdi:gesture-swipe-down", category = EntityCategory.CONFIG)) { on ->
            settings.blockSwipes = on
            block.publish(on)
            SatelliteBus.onMain { SatelliteBus.display?.applyKioskOptions(KioskChange.BLOCK_SWIPES) }
        }
        block.publish(settings.blockSwipes)
        lateinit var launcher: SwitchEntity
        launcher = SwitchEntity(entityMeta("launcher", R.string.ha_launcher, icon = "mdi:home-import-outline", category = EntityCategory.CONFIG)) { on ->
            Kiosk.setLauncher(this, on)
            launcher.publish(Kiosk.isLauncher(this))
            SatelliteBus.onMain { SatelliteBus.display?.applyKioskOptions(KioskChange.LAUNCHER) }
        }
        launcher.publish(Kiosk.isLauncher(this))
        SatelliteBus.kioskChangedLocally = {
            block.publish(settings.blockSwipes)
            launcher.publish(Kiosk.isLauncher(this))
        }
        srv.addEntity(block)
        srv.addEntity(launcher)
    }

    override fun onDestroy() {
        stopped = true
        SatelliteBus.logger = null
        SatelliteBus.kioskChangedLocally = null
        sensors?.stop()
        commands?.stop()
        Screen.stop()
        sound?.stop()
        camera?.stop()
        speaker?.stop()
        bluetooth?.stop()
        Updates.stop()
        val mdns = jmdns
        val srv = server
        Thread({
            try { mdns?.unregisterAllServices(); mdns?.close() } catch (_: Exception) {}
            srv?.stop()
        }, "satellite-stop").start()
        multicastLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    /** Address of the device; after a boot, the app often starts before the network. Null once the service stops. */
    private fun awaitAddress(): InetAddress? {
        var waiting = false
        while (!stopped) {
            LocalNetwork.address(this)?.let { return it }
            if (!waiting) log(LogLevel.WARN, "No network address yet: the mDNS announcement waits")
            waiting = true
            Thread.sleep(ADDRESS_RETRY_MS)
        }
        return null
    }

    /** Announces _esphomelib._tcp so that Home Assistant discovers the device. */
    private fun announce(info: DeviceInfo, srv: EspHomeServer) {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("slimdash-mdns").apply { setReferenceCounted(false); acquire() }
        val addr = awaitAddress() ?: return
        val mdns = JmDNS.create(addr, info.name)
        val service = MdnsServiceInfo.create(
            "_esphomelib._tcp.local.", info.name, srv.port, 0, 0, EspHomeServer.mdnsTxt(info, srv.encrypted)
        )
        mdns.registerService(service)
        jmdns = mdns
        log(LogLevel.INFO, "Announced ${info.name}.local (${addr.hostAddress}:${srv.port})")
    }

    private fun log(level: LogLevel, msg: String) {
        when (level) {
            LogLevel.ERROR -> Log.e(TAG, msg)
            LogLevel.WARN -> Log.w(TAG, msg)
            else -> Log.i(TAG, msg)
        }
        server?.sendLog(level, msg)
    }

    companion object {
        private const val ADDRESS_RETRY_MS = 5000L
        const val EXTRA_SHOW_DISPLAY = "show_display"

        /** Starts the service (foreground from Android 8); with [showDisplay], it also brings up the display. */
        fun start(context: Context, showDisplay: Boolean = false) {
            val intent = Intent(context, SatelliteService::class.java).putExtra(EXTRA_SHOW_DISPLAY, showDisplay)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Cannot start the service: $e")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun startForegroundCompat() {
        val channelId = "satellite"
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(channelId, "SlimDash Satellite", NotificationManager.IMPORTANCE_MIN)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0,
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channelId)
        else Notification.Builder(this).setPriority(Notification.PRIORITY_MIN)
        val notification = builder
            .setContentTitle("SlimDash Satellite")
            .setContentText("Connected to Home Assistant through ESPHome")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT < 30) return startForeground(1, notification)
        // From Android 11, the camera, the microphone and the location stop with the screen unless the service names them, and unless
        // it was started while the app was on the screen: MainActivity starts it again each time it shows.
        val base = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        var types = base
        if (granted(android.Manifest.permission.CAMERA)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (granted(android.Manifest.permission.RECORD_AUDIO)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (Settings(this).bluetoothProxy && BluetoothProxy.supported(this) && BluetoothProxy.permitted(this)) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION // Bluetooth scans need it
        }
        try {
            startForeground(1, notification, types)
        } catch (e: SecurityException) { // Android 14 refuses them to an app that is not on the screen
            Log.w(TAG, "Service without camera and microphone for now: $e")
            startForeground(1, notification, base)
        }
    }

    @android.annotation.TargetApi(23)
    private fun granted(permission: String) = checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
}

/** "Samsung SM-T210": the model alone when it already starts with the maker ("Xiaomi M2006C3LG" stays as is). */
fun hardwareName(): String {
    val maker = Build.MANUFACTURER.replaceFirstChar { it.uppercaseChar() }
    val model = Build.MODEL
    return if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model"
}

object BuildConfigCompat {
    fun versionName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
    } catch (e: Exception) {
        "0"
    }
}
