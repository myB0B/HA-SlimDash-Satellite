package com.slimdash.satellite

import android.Manifest
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import com.slimdash.satellite.esphome.BluetoothAdvertisement
import com.slimdash.satellite.esphome.EntityCategory
import com.slimdash.satellite.esphome.EspHomeServer
import com.slimdash.satellite.esphome.LogLevel
import com.slimdash.satellite.esphome.SensorEntity
import com.slimdash.satellite.esphome.SwitchEntity
import java.util.UUID

/**
 * Bluetooth proxy of ESPHome, listening only: what the Bluetooth Low Energy devices around broadcast is passed on to
 * Home Assistant as it is. Off by default, and only while Home Assistant listens. No connection to the devices.
 *
 * Android's conditions: the location permission and the location switched on (a scan tells where the device is), and
 * with the screen off, a scan that has filters (see [filters]).
 * Everything here runs on the main thread, except the commands of Home Assistant; the network is the server's business.
 */
@TargetApi(21)
class BluetoothProxy(private val context: Context, private val settings: Settings, private val log: (LogLevel, String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var server: EspHomeServer? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanStartedAt = 0L
    private var lastHeardAt = 0L
    private var filterSet = 0
    private var problem: String? = null
    private val pending = ArrayList<BluetoothAdvertisement>()
    private val heard = HashSet<Long>()
    private var countFrom = 0L

    private val enabled = SwitchEntity(
        entityMeta("bluetooth_proxy", R.string.ha_bluetooth_proxy, icon = "mdi:bluetooth-transfer", category = EntityCategory.CONFIG)
    ) { on -> settings.bluetoothProxy = on; main.post { changed() } }

    /** Devices heard during the last minute: shows whether the proxy really listens. */
    private val count = SensorEntity(
        entityMeta("bluetooth_devices", R.string.ha_bluetooth_devices, icon = "mdi:bluetooth", category = EntityCategory.DIAGNOSTIC))

    fun addTo(server: EspHomeServer) {
        this.server = server
        server.addEntity(enabled)
        server.addOnceKnown(settings, count)
        server.bluetoothMac = if (settings.bluetoothProxy) mac() else null
        server.onBluetoothListeners = { main.post { update() } }
    }

    fun start() {
        SatelliteBus.bluetoothChangedLocally = { main.post { changed() } }
        context.registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        })
        changed()
    }

    fun stop() {
        SatelliteBus.bluetoothChangedLocally = null
        try { context.unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        server?.onBluetoothListeners = null
        main.removeCallbacksAndMessages(null)
        stopScan()
    }

    /** The setting or a permission changed. */
    private fun changed() {
        val srv = server ?: return
        val on = settings.bluetoothProxy
        enabled.publish(on)
        if (!on) count.publish(null)
        if (on && !permitted(context)) {
            log(LogLevel.WARN, "Bluetooth proxy: the location permission is missing; it is asked on the device")
            SatelliteBus.display?.askPermissions()
        } else if (on && Build.VERSION.SDK_INT >= 30 && SatelliteBus.shown) {
            SatelliteService.start(context) // the service has to name the location too, see startForegroundCompat()
        }
        val mac = if (on) mac() else null
        if (srv.bluetoothMac != mac) {
            srv.bluetoothMac = mac
            // Home Assistant reads what the device can do when it connects; the new state of the switch goes first.
            main.postDelayed({ Thread({ srv.dropClients() }, "bluetooth-settings").start() }, 500)
        }
        update()
    }

    /** Starts, keeps or stops the scan, then checks again every [CHECK_MS] while the proxy is in use. */
    private fun update() {
        main.removeCallbacks(check)
        val wanted = settings.bluetoothProxy && server?.bluetoothListeners == true
        if (!wanted) {
            stopScan()
            problem = null
            return
        }
        main.postDelayed(check, CHECK_MS)
        val now = SystemClock.elapsedRealtime()
        val obstacle = obstacle(context)
        if (obstacle != problem) {
            problem = obstacle
            if (obstacle != null) log(LogLevel.WARN, "Bluetooth proxy waiting: $obstacle")
        }
        if (obstacle != null) {
            stopScan()
            count.publish(null)
            return
        }
        if (now - countFrom >= COUNT_MS) {
            if (scanner != null) count.publish(heard.size.toFloat())
            heard.clear()
            countFrom = now
        }
        when {
            scanner == null -> startScan()
            now - lastHeardAt >= SILENCE_MS -> {
                // Android may hold back a scan without an error: the other set of filters may get through.
                filterSet = 1 - filterSet
                log(LogLevel.INFO, "Bluetooth proxy: nothing heard for ${(now - lastHeardAt) / 1000} s, scanning again (filters $filterSet)")
                startScan()
            }
            now - scanStartedAt >= RENEW_MS -> startScan() // Android slows down a scan after 30 minutes
        }
    }

    private val check = Runnable { update() }

    /**
     * MIUI stops the scan without a word about a minute after the screen goes off, whatever its filters, but leaves
     * alone one started after that. So a short silence is enough to scan again during the first minutes.
     */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            main.removeCallbacks(watchCut)
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                watchUntil = SystemClock.elapsedRealtime() + WATCH_MS
                main.postDelayed(watchCut, WATCH_STEP_MS)
            } else if (scanner != null && filterSet != 0) {
                filterSet = 0
                startScan()
            }
        }
    }
    private var watchUntil = 0L

    private val watchCut: Runnable = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            // At most one scan per 15 s: Android refuses more than 5 in 30 s.
            if (scanner != null && now - lastHeardAt >= CUT_MS) {
                log(LogLevel.INFO, "Bluetooth proxy: scan cut with the screen off, scanning again")
                startScan()
            }
            if (now < watchUntil) main.postDelayed(this, WATCH_STEP_MS)
        }
    }

    @SuppressLint("MissingPermission") // checked by obstacle()
    private fun startScan() {
        val first = scanner == null
        stopScan()
        val now = SystemClock.elapsedRealtime()
        if (first) { heard.clear(); countFrom = now; filterSet = 0 }
        try {
            val s = adapter(context)?.bluetoothLeScanner ?: return
            // Balanced: the radio is shared with the Wi-Fi on many devices.
            s.startScan(filters(), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build(), callback)
            scanner = s
            scanStartedAt = now
            lastHeardAt = now
            if (first) log(LogLevel.INFO, "Bluetooth proxy listening")
        } catch (e: Exception) {
            log(LogLevel.WARN, "Bluetooth scan refused: $e")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        val s = scanner ?: return
        scanner = null
        try { s.stopScan(callback) } catch (_: Exception) {} // Bluetooth turned off, permission withdrawn
        pending.clear()
    }

    /**
     * From Android 8.1, a scan without filters stops with the screen. Set 0 is one filter that accepts everything.
     * Should a device see through it, set 1 names the usual makers and services: the others are not heard then.
     */
    private fun filters(): List<ScanFilter> {
        if (filterSet == 0) return listOf(ScanFilter.Builder().build())
        val none = ByteArray(0)
        return MAKERS.map { ScanFilter.Builder().setManufacturerData(it, none).build() } +
            SERVICES.map { ScanFilter.Builder().setServiceData(uuid(it), none).build() } +
            ScanFilter.Builder().setServiceUuid(ParcelUuid(UUID(0, 0)), ParcelUuid(UUID(0, 0))).build() // any service
    }

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = heard(result)
        override fun onBatchScanResults(results: List<ScanResult>) = results.forEach { heard(it) }
        override fun onScanFailed(errorCode: Int) {
            log(LogLevel.WARN, "Bluetooth scan failed (error $errorCode): new try in ${CHECK_MS / 1000} s")
            scanner = null
        }
    }

    private fun heard(r: ScanResult) {
        if (scanner == null) return
        val address = r.device.address.replace(":", "").toLongOrNull(16) ?: return
        val data = r.scanRecord?.bytes?.let { trim(it) } ?: return
        lastHeardAt = SystemClock.elapsedRealtime()
        heard.add(address)
        if (pending.isEmpty()) main.postDelayed(flush, FLUSH_MS)
        if (pending.size < MAX_PENDING) pending.add(BluetoothAdvertisement(address, r.rssi, data))
    }

    private val flush = Runnable {
        if (pending.isEmpty()) return@Runnable
        server?.sendBluetooth(ArrayList(pending))
        pending.clear()
    }

    /** The fields of the advertisement without the zeros Android adds after them. */
    private fun trim(bytes: ByteArray): ByteArray {
        var end = 0
        while (end < bytes.size) {
            val length = bytes[end].toInt() and 0xFF
            if (length == 0 || end + 1 + length > bytes.size) break
            end += 1 + length
        }
        return bytes.copyOf(minOf(end, MAX_DATA))
    }

    /** Android hides the real address: one next to the device's virtual MAC, as an ESP32 has. */
    private fun mac(): String {
        val mac = settings.macAddress
        return mac.dropLast(2) + String.format("%02X", (mac.takeLast(2).toInt(16) + 1) and 0xFF)
    }

    companion object {
        private const val CHECK_MS = 30_000L
        private const val COUNT_MS = 60_000L
        private const val SILENCE_MS = 90_000L
        private const val RENEW_MS = 20 * 60_000L
        private const val FLUSH_MS = 100L
        private const val WATCH_MS = 4 * 60_000L
        private const val WATCH_STEP_MS = 5_000L
        private const val CUT_MS = 15_000L
        private const val MAX_PENDING = 200
        private const val MAX_DATA = 62

        /**
         * Apple, Microsoft, Samsung, Google, Nordic, Xiaomi, SwitchBot, Ruuvi, Govee, then the sensors Home Assistant
         * knows: Inkbird, ThermoBeacon (0x10 to 0x1B), Oral-B, Blue Maestro, Yale, Espressif, Airthings, Aranet, Shelly.
         */
        private val MAKERS = listOf(0x004C, 0x0006, 0x0075, 0x00E0, 0x0059, 0x038F, 0x0969, 0x0499, 0xEC88,
            0x0001, 0x0009, 0x0010, 0x0011, 0x0012, 0x0014, 0x0015, 0x0018, 0x001B, 0x00DC, 0x0133, 0x01D1, 0x02E5,
            0x0334, 0x0702, 0x0BA9)

        /** BTHome, Xiaomi, SwitchBot, environment, Eddystone, Qingping, Google (4), exposure, Tile, SmartTag. */
        private val SERVICES = listOf("fcd2", "fe95", "fd3d", "181a", "feaa", "fdcd", "fef3", "fcf1", "fe9f", "fe2c",
            "fd6f", "feed", "fd5a")

        private fun uuid(short: String) = ParcelUuid.fromString("0000$short-0000-1000-8000-00805f9b34fb")

        private fun adapter(context: Context) =
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

        fun supported(context: Context) = Build.VERSION.SDK_INT >= 21 &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) &&
            adapter(context) != null // some devices declare a Bluetooth they do not have

        fun permissions(): List<String> = when {
            Build.VERSION.SDK_INT >= 31 -> listOf(Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.BLUETOOTH_SCAN)
            else -> listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        fun permitted(context: Context) = Build.VERSION.SDK_INT < 23 || permissions().all {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }

        fun locationOn(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < 23) return true
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            return if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled
            else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }

        /** What keeps the device from listening, or null. */
        private fun obstacle(context: Context): String? = when {
            !permitted(context) -> "the location permission is missing"
            !locationOn(context) -> "the location is off in Android's settings"
            adapter(context)?.isEnabled != true -> "Bluetooth is off in Android's settings"
            else -> null
        }
    }
}
