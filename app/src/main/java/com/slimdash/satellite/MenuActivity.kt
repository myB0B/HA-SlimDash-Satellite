package com.slimdash.satellite

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.widget.ScrollView
import com.slimdash.satellite.Ui.addFull

/**
 * Local menu, the fallback when Home Assistant cannot be used: network address, dashboard, key, kiosk exit.
 * Opened by the hidden gesture (5 taps in the top left corner), after the PIN when one is set.
 */
class MenuActivity : Activity() {
    override fun attachBaseContext(base: android.content.Context) = super.attachBaseContext(Lang.wrap(base))

    private lateinit var settings: Settings
    private lateinit var scroll: ScrollView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        Certs.init(this)
        scroll = ScrollView(this)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        DisplayOptions.applyRotation(this, settings)
        build() // states may have changed in another screen or from Home Assistant
        Updates.onChange = { updateButton?.text = updateLabel() }
    }

    override fun onPause() {
        Updates.onChange = null
        super.onPause()
    }

    private fun build() {
        val col = Ui.column(this)
        scroll.removeAllViews()
        scroll.addView(col)
        col.addFull(Ui.title(this, getString(R.string.menu_title)))
        val url = Uri.parse(settings.dashboardUrl).buildUpon().clearQuery().build().toString()
        col.addFull(Ui.text(this, getString(R.string.menu_info,
            settings.friendlyName, settings.deviceName, wifiAddress(), url, BuildConfigCompat.versionName(this)), 14f))

        col.addFull(Ui.button(this, getString(R.string.menu_reload)) {
            SatelliteBus.display?.reloadPage()
            finish()
        }, 12)
        col.addFull(Ui.button(this, getString(R.string.menu_dashboard)) { startActivity(SetupActivity.intent(this)) })
        col.addFull(Ui.button(this, getString(R.string.menu_device)) { startActivity(SetupActivity.intent(this, onlyDevice = true)) })

        col.addFull(Ui.button(this, getString(R.string.menu_language) + " · " + languageName(settings.language)) { chooseLanguage() })

        // Servers reached over https: the dashboard's, and the standby page's if it is another one.
        for (address in listOf(settings.dashboardUrl, settings.screensaverUrl).distinctBy { Certs.server(it) }) {
            val server = Certs.server(address) ?: continue
            val state = if (Certs.accepted(server) != null) " · " + getString(R.string.cert_state_accepted) else ""
            col.addFull(Ui.button(this, getString(R.string.menu_certificate, server) + state) { checkCertificate(address, server) })
        }

        col.addFull(Ui.text(this, getString(R.string.menu_kiosk), 14f), 16)
        col.addFull(Ui.button(this, onOff(R.string.menu_block_swipes, settings.blockSwipes)) {
            settings.blockSwipes = !settings.blockSwipes
            kioskChanged(KioskChange.BLOCK_SWIPES)
        })
        col.addFull(Ui.button(this, onOff(R.string.menu_launcher, Kiosk.isLauncher(this))) {
            Kiosk.setLauncher(this, !Kiosk.isLauncher(this))
            kioskChanged(KioskChange.LAUNCHER)
        })
        col.addFull(Ui.button(this, getString(R.string.menu_rotation) + " · " +
            getString(DisplayOptions.rotation(settings).label)) { chooseRotation() })
        col.addFull(Ui.button(this, getString(R.string.menu_zoom) + " · ${settings.zoomPercent} %") { chooseZoom() })

        col.addFull(Ui.text(this, getString(R.string.menu_screen), 14f), 16)
        col.addFull(Ui.button(this, getString(R.string.menu_sleep_now)) {
            finish()
            Screen.sleep("local menu")
        })
        col.addFull(Ui.button(this, getString(R.string.menu_standby_mode) + " · " +
            getString(Screen.MODES.first { it.key == settings.standbyMode }.label)) { chooseStandbyMode() })
        if (settings.standbyMode == Screen.MODE_OFF && !Screen.Admin.isActive(this)) {
            col.addFull(Ui.button(this, getString(R.string.admin_enable)) { Ui.open(this, Screen.Admin.requestIntent(this)) })
        }
        col.addFull(Ui.button(this, getString(R.string.menu_screensaver_url) + " · " +
            (Screen.standbyDashboardTitle() ?: SlimDashProbe.hideKey(settings.screensaverUrl).ifEmpty { "—" })) { chooseStandbyPage() })
        col.addFull(Ui.button(this, getString(R.string.menu_standby_timeout) + " · " + seconds(settings.standbyTimeoutSec)) {
            choose(R.string.menu_standby_timeout, TIMEOUTS, settings.standbyTimeoutSec, ::seconds) { settings.standbyTimeoutSec = it }
        })
        col.addFull(Ui.button(this, getString(R.string.menu_brightness) + " · " + percent(settings.brightness)) {
            choose(R.string.menu_brightness, BRIGHTNESSES, settings.brightness, ::percent) { settings.brightness = it }
        })
        col.addFull(Ui.button(this, getString(R.string.menu_dim_brightness) + " · " + percent(settings.dimBrightness)) {
            choose(R.string.menu_dim_brightness, DIM_BRIGHTNESSES, settings.dimBrightness, ::percent) { settings.dimBrightness = it }
        })
        col.addFull(Ui.button(this, getString(R.string.menu_night) + " · " + if (settings.nightEnabled)
            "${hhmm(settings.nightStart)} – ${hhmm(settings.nightEnd)}" else getString(R.string.state_off)) { editNight() })
        val sm = getSystemService(SENSOR_SERVICE) as android.hardware.SensorManager
        fun has(type: Int) = sm.getDefaultSensor(type) != null
        if (has(android.hardware.Sensor.TYPE_PROXIMITY)) col.addFull(Ui.button(this, onOff(R.string.wake_proximity, settings.wakeOnProximity)) {
            settings.wakeOnProximity = !settings.wakeOnProximity
            screenChanged()
        })
        if (has(android.hardware.Sensor.TYPE_ACCELEROMETER)) col.addFull(Ui.button(this, onOff(R.string.wake_motion, settings.wakeOnMotion)) {
            settings.wakeOnMotion = !settings.wakeOnMotion
            screenChanged()
        })
        if (packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_MICROPHONE)) {
            col.addFull(Ui.button(this, onOff(R.string.sound_sensor, settings.soundEnabled)) {
                settings.soundEnabled = !settings.soundEnabled
                soundChanged()
            })
            col.addFull(Ui.button(this, onOff(R.string.wake_sound, settings.wakeOnSound)) {
                settings.wakeOnSound = !settings.wakeOnSound
                soundChanged()
            })
            col.addFull(Ui.button(this, getString(R.string.wake_sound_threshold) + " · ${settings.wakeSoundDb} dB") {
                choose(R.string.wake_sound_threshold, SOUND_THRESHOLDS, settings.wakeSoundDb, { "$it dB" }) { settings.wakeSoundDb = it }
            })
        }
        if (android.hardware.Camera.getNumberOfCameras() > 0) {
            col.addFull(Ui.button(this, onOff(R.string.camera_enabled, settings.cameraEnabled)) {
                settings.cameraEnabled = !settings.cameraEnabled
                cameraChanged()
                if (settings.cameraEnabled) showWebcamAddress()
            })
            col.addFull(Ui.button(this, onOff(R.string.wake_camera_motion, settings.wakeOnCameraMotion)) {
                settings.wakeOnCameraMotion = !settings.wakeOnCameraMotion
                if (settings.wakeOnCameraMotion) settings.cameraEnabled = true
                cameraChanged()
            })
            col.addFull(Ui.button(this, getString(R.string.motion_sensitivity) + " · ${settings.motionSensitivity} %") {
                choose(R.string.motion_sensitivity, SENSITIVITIES, settings.motionSensitivity, { "$it %" }) {
                    settings.motionSensitivity = it
                    SatelliteBus.cameraChangedLocally?.invoke()
                }
            })
            if (CameraSensor.hasBothLenses()) col.addFull(Ui.button(this, getString(R.string.camera_lens) + " · " +
                getString(if (settings.cameraBack) R.string.lens_back else R.string.lens_front)) {
                settings.cameraBack = !settings.cameraBack
                cameraChanged()
            })
            if (settings.cameraEnabled) {
                col.addFull(Ui.button(this, getString(R.string.webcam_address)) { showWebcamAddress() })
                if (packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_MICROPHONE)) {
                    col.addFull(Ui.button(this, onOff(R.string.camera_sound, settings.cameraSound)) {
                        settings.cameraSound = !settings.cameraSound
                        cameraChanged()
                    })
                }
                col.addFull(Ui.button(this, getString(R.string.webcam_resolution) + " · " + settings.webcamResolution) {
                    choose(R.string.webcam_resolution, CameraSensor.resolutions(), settings.webcamResolution, { it }) {
                        settings.webcamResolution = it
                        SatelliteBus.cameraChangedLocally?.invoke()
                    }
                })
                col.addFull(Ui.button(this, getString(R.string.webcam_fps) + " · ${settings.webcamFps}") {
                    choose(R.string.webcam_fps, WEBCAM_FPS, settings.webcamFps, { "$it" }) {
                        settings.webcamFps = it
                        SatelliteBus.cameraChangedLocally?.invoke()
                    }
                })
            }
        }
        if (BluetoothProxy.supported(this)) col.addFull(Ui.button(this, onOff(R.string.bluetooth_proxy, settings.bluetoothProxy)) {
            settings.bluetoothProxy = !settings.bluetoothProxy
            SatelliteBus.bluetoothChangedLocally?.invoke()
            build()
            if (settings.bluetoothProxy && !BluetoothProxy.locationOn(this)) askLocation()
        })
        if (has(android.hardware.Sensor.TYPE_LIGHT)) {
            col.addFull(Ui.button(this, onOff(R.string.wake_light, settings.wakeOnLight)) {
                settings.wakeOnLight = !settings.wakeOnLight
                screenChanged()
            })
            col.addFull(Ui.button(this, getString(R.string.wake_light_threshold) + " · ${settings.wakeLightLux} lx") {
                choose(R.string.wake_light_threshold, LUX_THRESHOLDS, settings.wakeLightLux, { "$it lx" }) { settings.wakeLightLux = it }
            })
        }
        if (Miui.isMiui) {
            val allowed = Miui.autostartAllowed(this)
            val label = getString(R.string.miui_autostart_open) + when (allowed) {
                true -> " · " + getString(R.string.state_on)
                false -> " · " + getString(R.string.state_off)
                null -> ""
            }
            col.addFull(Ui.button(this, label) { Miui.openAutostartSettings(this) })
        }
        updateButton = Ui.button(this, updateLabel()) { update() }.also { col.addFull(it) }
        col.addFull(Ui.button(this, onOff(R.string.update_auto, settings.checkUpdates)) {
            Updates.setAuto(!settings.checkUpdates)
            build()
        })
        col.addFull(Ui.button(this, getString(R.string.update_channel, channelName(settings.devUpdates))) { chooseChannel() })
        col.addFull(Ui.button(this, getString(R.string.menu_android_settings)) {
            Ui.open(this, Intent(android.provider.Settings.ACTION_SETTINGS))
        })
        col.addFull(Ui.button(this, getString(R.string.menu_restart)) { Kiosk.restartApp(this) })
        col.addFull(Ui.button(this, getString(R.string.menu_exit)) { confirmExit() }, 16)
        col.addFull(Ui.button(this, getString(R.string.close)) { finish() }, 16)
    }

    // ---- New version of the app ----

    private fun channelName(dev: Boolean) = getString(if (dev) R.string.update_channel_dev else R.string.update_channel_stable)

    private fun chooseChannel() {
        AlertDialog.Builder(this)
            .setTitle(R.string.ha_update_channel)
            .setSingleChoiceItems(arrayOf(channelName(false), channelName(true)), if (settings.devUpdates) 1 else 0) { d, i ->
                d.dismiss()
                Updates.setDev(i == 1)
                build()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private var updateButton: android.widget.Button? = null

    private fun updateLabel(): String {
        val version = Updates.available?.version ?: return getString(R.string.update_check)
        val progress = Updates.progress
        return when {
            progress != null -> getString(R.string.update_downloading, version, (progress * 100).toInt())
            Updates.ready() != null -> getString(R.string.update_install, version)
            else -> getString(R.string.update_download, version)
        }
    }

    /** The next step: look for a version, read about it and download it, then install it. */
    private fun update() {
        val release = Updates.available
        when {
            Updates.progress != null -> {}
            release == null -> {
                updateButton?.setText(R.string.update_checking)
                Updates.check { error ->
                    if (isFinishing) return@check
                    updateButton?.text = updateLabel()
                    if (error != null) tell(getString(R.string.update_failed, error))
                    else if (Updates.available == null) tell(getString(R.string.update_none, BuildConfigCompat.versionName(this)))
                    else update()
                }
            }
            Updates.ready() != null -> Updates.install(this)
            else -> AlertDialog.Builder(this)
                .setTitle(getString(R.string.update_title, release.version))
                .setMessage(release.notes.ifBlank { release.page })
                .setPositiveButton(R.string.update_download_short) { _, _ ->
                    Updates.download { error -> if (error != null && !isFinishing) tell(getString(R.string.update_failed, error)) }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun tell(text: String) {
        AlertDialog.Builder(this).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
    }

    /** Asks for a certificate that is refused; otherwise tells its state, and lets the user forget an accepted one. */
    private fun checkCertificate(address: String, server: String) {
        Certs.refused(server)?.let { return Certs.ask(this, server, it) { certificatesChanged() } }
        Thread {
            var failure: Exception? = null
            val refused = try { SlimDashProbe.untrusted(address) } catch (e: Exception) { failure = e; null }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (refused != null) {
                    Certs.ask(this, server, refused.certificate) { certificatesChanged() }
                    return@runOnUiThread
                }
                val accepted = Certs.accepted(server)
                if (accepted == null && failure != null) {
                    AlertDialog.Builder(this).setTitle(server)
                        .setMessage(getString(R.string.cert_unreadable, failure?.message ?: ""))
                        .setPositiveButton(android.R.string.ok, null).show()
                    return@runOnUiThread
                }
                val dialog = AlertDialog.Builder(this)
                    .setTitle(server)
                    .setMessage(if (accepted != null) getString(R.string.cert_accepted_info, accepted) else getString(R.string.cert_android_info))
                    .setPositiveButton(android.R.string.ok, null)
                if (accepted != null) dialog.setNegativeButton(R.string.cert_forget) { _, _ ->
                    Certs.forget(server)
                    certificatesChanged()
                }
                dialog.show()
            }
        }.start()
    }

    private fun certificatesChanged() {
        SatelliteBus.display?.certificatesChanged()
        SatelliteBus.settingsChangedLocally?.invoke() // the list of dashboards can be read now
        build()
    }

    private fun languageName(code: String) =
        Lang.CHOICES.firstOrNull { it.first == code }?.second.orEmpty().ifEmpty { getString(R.string.language_auto) }

    private fun chooseLanguage() {
        val codes = Lang.CHOICES.map { it.first }
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_language)
            .setSingleChoiceItems(codes.map(::languageName).toTypedArray(), codes.indexOf(settings.language)) { d, i ->
                d.dismiss()
                if (codes[i] == settings.language) return@setSingleChoiceItems
                AlertDialog.Builder(this)
                    .setTitle(languageName(codes[i]))
                    .setMessage(R.string.language_help)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        settings.language = codes[i]
                        Kiosk.restartApp(this) // the entities and their names are created again
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun chooseRotation() {
        val all = DisplayOptions.ROTATIONS
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_rotation)
            .setSingleChoiceItems(all.map { getString(it.label) }.toTypedArray(),
                all.indexOf(DisplayOptions.rotation(settings))) { d, i ->
                settings.rotation = all[i].key
                d.dismiss()
                displayChanged()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun chooseZoom() {
        val all = DisplayOptions.ZOOMS
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_zoom)
            .setSingleChoiceItems(all.map { "$it %" }.toTypedArray(), all.indexOf(settings.zoomPercent)) { d, i ->
                settings.zoomPercent = all[i]
                d.dismiss()
                displayChanged()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun seconds(s: Int) = if (s == 0) getString(R.string.never) else "$s s"
    private fun percent(p: Int) = if (p < 0) getString(R.string.brightness_system) else "$p %"
    private fun hhmm(m: Int) = String.format(java.util.Locale.ROOT, "%02d:%02d", m / 60, m % 60)

    private fun <T> choose(title: Int, values: List<T>, current: T, label: (T) -> String, set: (T) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(values.map(label).toTypedArray(), values.indexOf(current)) { d, i ->
                set(values[i])
                d.dismiss()
                screenChanged()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun chooseStandbyMode() {
        val all = Screen.MODES
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_standby_mode)
            .setSingleChoiceItems(all.map { getString(it.label) }.toTypedArray(),
                all.indexOfFirst { it.key == settings.standbyMode }) { d, i ->
                d.dismiss()
                Screen.setMode(all[i].key)
                if (all[i].key == Screen.MODE_OFF && !Screen.Admin.isActive(this)) Ui.open(this, Screen.Admin.requestIntent(this))
                screenChanged()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Nothing, a dashboard of SlimDash, or another address. */
    private fun chooseStandbyPage() {
        val all = Screen.dashboards.entries.toList()
        if (all.isEmpty()) return editScreensaverUrl() // SlimDash not reached yet
        val title = Screen.standbyDashboardTitle()
        val checked = when {
            settings.screensaverUrl.isEmpty() -> 0
            title != null -> 1 + all.indexOfFirst { it.key == title }
            else -> all.size + 1
        }
        val labels = listOf(getString(R.string.screensaver_none)) + all.map { it.key } + getString(R.string.screensaver_other)
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_screensaver_url)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, i ->
                d.dismiss()
                if (i == all.size + 1) {
                    editScreensaverUrl()
                } else {
                    Screen.setStandbyDashboard(if (i == 0) null else all[i - 1].value)
                    screenChanged()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun editScreensaverUrl() {
        val field = Ui.field(this, "http://…", SlimDashProbe.hideKey(settings.screensaverUrl),
            android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI)
        val pad = Ui.dp(this, 20)
        val box = android.widget.FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(field) }
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_screensaver_url)
            .setMessage(R.string.screensaver_help)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val text = field.text.toString().trim()
                val address = if (text.isEmpty()) "" else SlimDashProbe.withKey(text, settings.dashboardUrl)
                if (address == null) {
                    android.widget.Toast.makeText(this, R.string.url_invalid, android.widget.Toast.LENGTH_LONG).show()
                } else {
                    Screen.setStandbyAddress(address)
                    screenChanged()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun editNight() {
        val items = arrayOf(
            getString(if (settings.nightEnabled) R.string.night_disable else R.string.night_enable),
            getString(R.string.night_start) + " · " + hhmm(settings.nightStart),
            getString(R.string.night_end) + " · " + hhmm(settings.nightEnd),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_night)
            .setMessage(null)
            .setItems(items) { _, i ->
                when (i) {
                    0 -> { settings.nightEnabled = !settings.nightEnabled; screenChanged() }
                    1 -> pickTime(settings.nightStart) { settings.nightStart = it }
                    2 -> pickTime(settings.nightEnd) { settings.nightEnd = it }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pickTime(current: Int, set: (Int) -> Unit) {
        android.app.TimePickerDialog(this, { _, h, m -> set(h * 60 + m); screenChanged() },
            current / 60, current % 60, true).show()
    }

    private fun showWebcamAddress() {
        val address = "rtsp://${wifiAddress()}:${RtspServer.PORT}${RtspServer.PATH}"
        AlertDialog.Builder(this)
            .setTitle(R.string.webcam_address)
            .setMessage(getString(R.string.webcam_info, address))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** Android only gives the result of a Bluetooth scan with the location on. */
    private fun askLocation() {
        AlertDialog.Builder(this)
            .setTitle(R.string.bluetooth_proxy)
            .setMessage(R.string.bluetooth_location)
            .setPositiveButton(R.string.open_settings) { _, _ ->
                try { startActivity(android.content.Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                catch (e: Exception) { SatelliteBus.log(com.slimdash.satellite.esphome.LogLevel.WARN, "Cannot open the location settings: $e") }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun cameraChanged() {
        SatelliteBus.cameraChangedLocally?.invoke()
        build()
    }

    private fun soundChanged() {
        SatelliteBus.soundChangedLocally?.invoke()
        build()
    }

    private fun screenChanged() {
        Screen.changed()
        build()
    }

    private fun displayChanged() {
        SatelliteBus.settingsChangedLocally?.invoke()
        SatelliteBus.display?.settingsChanged()
        DisplayOptions.applyRotation(this, settings)
        build()
    }

    private fun onOff(label: Int, on: Boolean) =
        getString(label) + " · " + getString(if (on) R.string.state_on else R.string.state_off)

    private fun kioskChanged(change: KioskChange) {
        SatelliteBus.kioskChangedLocally?.invoke()
        SatelliteBus.display?.applyKioskOptions(change)
        build()
    }

    /** Leaves the kiosk: swipes allowed again, Android's own home screen back; Home Assistant stays connected. */
    private fun confirmExit() {
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_exit)
            .setMessage(R.string.menu_exit_help)
            .setPositiveButton(R.string.menu_exit_confirm) { _, _ ->
                settings.blockSwipes = false
                Kiosk.setLauncher(this, false)
                SatelliteBus.kioskChangedLocally?.invoke()
                SatelliteBus.display?.leave()
                finish()
                Ui.open(this, Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    companion object {
        private val TIMEOUTS = listOf(0, 10, 15, 20, 30, 45, 60, 90, 120, 180, 300, 600, 900, 1800, 3600)
        private val BRIGHTNESSES = listOf(-1, 5, 10, 25, 50, 75, 100)
        private val DIM_BRIGHTNESSES = listOf(1, 5, 10, 20, 30, 50)
        private val SOUND_THRESHOLDS = listOf(40, 50, 55, 60, 65, 70, 75, 80)
        private val SENSITIVITIES = listOf(10, 25, 50, 75, 90)
        private val WEBCAM_FPS = listOf(1, 2, 5, 8, 10, 12, 15)
        private val LUX_THRESHOLDS = listOf(5, 10, 20, 50, 100, 200, 500)
    }

    @Suppress("DEPRECATION")
    private fun wifiAddress(): String {
        val ip = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).connectionInfo?.ipAddress ?: 0
        if (ip == 0) return "—"
        return "${ip and 0xFF}.${ip shr 8 and 0xFF}.${ip shr 16 and 0xFF}.${ip shr 24 and 0xFF}"
    }
}
