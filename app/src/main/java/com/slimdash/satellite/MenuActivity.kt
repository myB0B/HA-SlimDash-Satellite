package com.slimdash.satellite

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.window.OnBackInvokedDispatcher
import com.slimdash.satellite.Ui.addFull

/**
 * Local menu, the fallback when Home Assistant cannot be used: network address, dashboard, key, kiosk exit.
 * Opened by the hidden gesture (5 taps in the top left corner), after the PIN when one is set.
 */
class MenuActivity : Activity() {
    override fun attachBaseContext(base: android.content.Context) = super.attachBaseContext(Lang.wrap(base))

    private lateinit var settings: Settings
    private lateinit var scroll: ScrollView

    /** One page for each kind of feature, opened from the first page of the menu. */
    private enum class Section(val label: Int) {
        DASHBOARD(R.string.section_dashboard),
        SCREEN(R.string.section_screen),
        STANDBY(R.string.section_standby),
        WAKE(R.string.section_wake),
        CAMERA(R.string.section_camera),
        SENSORS(R.string.section_sensors),
        KIOSK(R.string.section_kiosk),
        DEVICE(R.string.section_device),
        UPDATES(R.string.section_updates),
    }

    /** The page shown; null for the first one. */
    private var section: Section? = null
    private var homeScroll = 0

    private val handler = Handler(Looper.getMainLooper())
    private val rebuild = Runnable { if (!isFinishing) build() }

    /** A setting changed, here or from Home Assistant: show it, once for several changes in a row. */
    private val refresh = {
        handler.removeCallbacks(rebuild)
        handler.postDelayed(rebuild, 150)
        Unit
    }
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        Certs.init(this)
        section = savedInstanceState?.getString(STATE_SECTION)?.let { name -> Section.values().firstOrNull { it.name == name } }
        scroll = ScrollView(this)
        setContentView(scroll)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { goBack() }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SECTION, section?.name)
    }

    @Deprecated("Replaced by OnBackInvokedCallback from Android 13")
    @Suppress("DEPRECATION", "GestureBackNavigation")
    override fun onBackPressed() = goBack()

    /** From a section to the first page, then out of the menu. */
    private fun goBack() {
        if (section == null) finish() else open(null)
    }

    private fun open(to: Section?) {
        if (section == null) homeScroll = scroll.scrollY
        section = to
        build()
        scroll.post { scroll.scrollTo(0, if (to == null) homeScroll else 0) }
    }

    override fun onResume() {
        super.onResume()
        DisplayOptions.applyRotation(this, settings)
        settings.listen(settingsListener)
        SatelliteBus.menuRefresh = refresh
        Updates.onChange = { updateButton?.text = if (section == null) sectionLabel(Section.UPDATES) else updateLabel() }
        build() // states may have changed in another screen or from Home Assistant
    }

    override fun onPause() {
        Updates.onChange = null
        SatelliteBus.menuRefresh = null
        settings.unlisten(settingsListener)
        handler.removeCallbacks(rebuild)
        super.onPause()
    }

    private val hasMicrophone get() = packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
    private val hasCamera get() = android.hardware.Camera.getNumberOfCameras() > 0

    /** Declared by Android, and heard at least once: see [addOnceKnown]. */
    private fun hasSensor(type: Int) = (getSystemService(SENSOR_SERVICE) as SensorManager).getDefaultSensor(type) != null &&
        settings.isKnown(when (type) {
            Sensor.TYPE_PROXIMITY -> "proximity"
            Sensor.TYPE_ACCELEROMETER -> "moved"
            else -> "illuminance"
        })

    /** False for a section that would be empty on this device. */
    private fun exists(s: Section) = when (s) {
        Section.WAKE -> hasSensor(Sensor.TYPE_PROXIMITY) || hasSensor(Sensor.TYPE_ACCELEROMETER) ||
            hasSensor(Sensor.TYPE_LIGHT) || hasMicrophone || hasCamera
        Section.CAMERA -> hasCamera
        Section.SENSORS -> hasMicrophone || BluetoothProxy.supported(this)
        else -> true
    }

    /** The updates section tells when a new version is waiting. */
    private fun sectionLabel(s: Section): String {
        val version = if (s == Section.UPDATES) Updates.available?.version else null
        return getString(s.label) + if (version == null) "" else " · $version"
    }

    private fun build() {
        val col = Ui.column(this)
        updateButton = null
        when (section) {
            null -> home(col)
            Section.DASHBOARD -> dashboard(col)
            Section.SCREEN -> screen(col)
            Section.STANDBY -> standby(col)
            Section.WAKE -> wake(col)
            Section.CAMERA -> camera(col)
            Section.SENSORS -> sensors(col)
            Section.KIOSK -> kiosk(col)
            Section.DEVICE -> device(col)
            Section.UPDATES -> updates(col)
        }
        scroll.removeAllViews()
        scroll.addView(col)
    }

    private fun LinearLayout.item(label: CharSequence, topDp: Int = 4, onClick: () -> Unit): Button {
        val button = Ui.button(context, label, onClick)
        addFull(button, topDp)
        return button
    }

    private fun home(col: LinearLayout) {
        col.addFull(Ui.title(this, getString(R.string.menu_title)))
        val url = Uri.parse(settings.dashboardUrl).buildUpon().clearQuery().build().toString()
        col.addFull(Ui.text(this, getString(R.string.menu_info,
            settings.friendlyName, settings.deviceName, localAddress(), url, BuildConfigCompat.versionName(this)), 14f))
        col.item(getString(R.string.menu_reload), 12) {
            SatelliteBus.display?.reloadPage()
            finish()
        }
        col.item(getString(R.string.menu_sleep_now)) {
            finish()
            Screen.sleep("local menu")
        }
        col.addFull(Ui.text(this, getString(R.string.menu_settings), 14f), 16)
        for (s in Section.values()) {
            if (!exists(s)) continue
            val button = col.item(sectionLabel(s)) { open(s) }
            if (s == Section.UPDATES) updateButton = button
        }
        col.item(getString(R.string.close), 16) { finish() }
    }

    /** Title of a section; the way back is at the end, and on the back button of Android. */
    private fun page(col: LinearLayout, fill: () -> Unit) {
        col.addFull(Ui.title(this, getString(section!!.label)))
        fill()
        col.item(getString(R.string.back), 16) { open(null) }
    }

    private fun dashboard(col: LinearLayout) = page(col) {
        col.item(getString(R.string.menu_dashboard_page) + " · " +
            (Screen.dashboardTitle(settings.dashboardUrl) ?: SlimDashProbe.hideKey(settings.dashboardUrl))) { chooseDashboard() }
        col.item(getString(R.string.menu_dashboard)) { startActivity(SetupActivity.intent(this)) }
        col.item(getString(R.string.menu_zoom) + " · ${settings.zoomPercent} %") {
            chooseZoom(R.string.menu_zoom, settings.zoomPercent) { settings.zoomPercent = it }
        }
        // Servers reached over https: the dashboard's, and the standby page's if it is another one.
        for (address in listOf(settings.dashboardUrl, settings.screensaverUrl).distinctBy { Certs.server(it) }) {
            val server = Certs.server(address) ?: continue
            val state = if (Certs.accepted(server) != null) " · " + getString(R.string.cert_state_accepted) else ""
            col.item(getString(R.string.menu_certificate, server) + state) { checkCertificate(address, server) }
        }
    }

    private fun screen(col: LinearLayout) = page(col) {
        col.item(getString(R.string.menu_rotation) + " · " + getString(DisplayOptions.rotation(settings).label)) { chooseRotation() }
        col.item(getString(R.string.menu_brightness) + " · " + percent(settings.brightness)) {
            enterValue(R.string.menu_brightness, (5..100 step 5).toList(), 1..100, settings.brightness, "%",
                special = -1 to R.string.brightness_system) { settings.brightness = it }
        }
        col.item(getString(R.string.menu_dim_brightness) + " · " + percent(settings.dimBrightness)) {
            enterValue(R.string.menu_dim_brightness, (1..100).toList(), 1..100, settings.dimBrightness, "%") { settings.dimBrightness = it }
        }
        col.item(getString(R.string.menu_night) + " · " + if (settings.nightEnabled)
            "${hhmm(settings.nightStart)} – ${hhmm(settings.nightEnd)}" else getString(R.string.state_off)) { editNight() }
    }

    private fun standby(col: LinearLayout) = page(col) {
        col.item(getString(R.string.menu_standby_mode) + " · " +
            getString(Screen.MODES.first { it.key == settings.standbyMode }.label)) { chooseStandbyMode() }
        if (settings.standbyMode == Screen.MODE_OFF && !Screen.Admin.isActive(this)) {
            col.item(getString(R.string.admin_enable)) { Ui.open(this, Screen.Admin.requestIntent(this)) }
        }
        col.item(getString(R.string.menu_standby_timeout) + " · " + seconds(settings.standbyTimeoutSec)) {
            enterValue(R.string.menu_standby_timeout, TIMEOUTS, Settings.MIN_STANDBY_S..Settings.MAX_STANDBY_S,
                settings.standbyTimeoutSec, "s", special = 0 to R.string.never) { settings.standbyTimeoutSec = it }
        }
        col.item(getString(R.string.menu_screensaver_url) + " · " +
            (Screen.standbyDashboardTitle() ?: SlimDashProbe.hideKey(settings.screensaverUrl).ifEmpty { "—" })) { chooseStandbyPage() }
        col.item(getString(R.string.menu_standby_zoom) + " · ${settings.standbyZoomPercent} %") {
            chooseZoom(R.string.menu_standby_zoom, settings.standbyZoomPercent) { settings.standbyZoomPercent = it }
        }
    }

    private fun wake(col: LinearLayout) = page(col) {
        if (hasSensor(Sensor.TYPE_PROXIMITY)) col.item(onOff(R.string.wake_proximity, settings.wakeOnProximity)) {
            settings.wakeOnProximity = !settings.wakeOnProximity
            screenChanged()
        }
        if (hasSensor(Sensor.TYPE_ACCELEROMETER)) col.item(onOff(R.string.wake_motion, settings.wakeOnMotion)) {
            settings.wakeOnMotion = !settings.wakeOnMotion
            screenChanged()
        }
        if (hasSensor(Sensor.TYPE_LIGHT)) {
            col.item(onOff(if (settings.wakeLightInverted) R.string.wake_dark else R.string.wake_light, settings.wakeOnLight)) {
                settings.wakeOnLight = !settings.wakeOnLight
                screenChanged()
            }
            col.item(getString(R.string.wake_light_threshold) + " · ${settings.wakeLightLux} lx") {
                enterValue(R.string.wake_light_threshold, LUX_THRESHOLDS, 1..10000, settings.wakeLightLux, "lx") { settings.wakeLightLux = it }
            }
            col.item(onOff(R.string.wake_light_inverted, settings.wakeLightInverted)) {
                settings.wakeLightInverted = !settings.wakeLightInverted
                screenChanged()
            }
        }
        if (hasMicrophone) {
            col.item(onOff(R.string.wake_sound, settings.wakeOnSound)) {
                settings.wakeOnSound = !settings.wakeOnSound
                soundChanged()
            }
            col.item(getString(R.string.wake_sound_threshold) + " · ${settings.wakeSoundDb} dB") {
                enterValue(R.string.wake_sound_threshold, (20..90).toList(), 20..90, settings.wakeSoundDb, "dB") { settings.wakeSoundDb = it }
            }
        }
        if (hasCamera) {
            col.item(onOff(R.string.wake_camera_motion, settings.wakeOnCameraMotion)) {
                settings.wakeOnCameraMotion = !settings.wakeOnCameraMotion
                if (settings.wakeOnCameraMotion) settings.cameraEnabled = true
                cameraChanged()
            }
            col.item(getString(R.string.motion_sensitivity) + " · ${settings.motionSensitivity} %") {
                enterValue(R.string.motion_sensitivity, (1..100).toList(), 1..100, settings.motionSensitivity, "%") {
                    settings.motionSensitivity = it
                    SatelliteBus.cameraChangedLocally?.invoke()
                }
            }
        }
    }

    private fun camera(col: LinearLayout) = page(col) {
        col.item(onOff(R.string.camera_enabled, settings.cameraEnabled)) {
            settings.cameraEnabled = !settings.cameraEnabled
            cameraChanged()
            if (settings.cameraEnabled) showWebcamAddress()
        }
        if (CameraSensor.hasBothLenses()) col.item(getString(R.string.camera_lens) + " · " +
            getString(if (settings.cameraBack) R.string.lens_back else R.string.lens_front)) {
            settings.cameraBack = !settings.cameraBack
            cameraChanged()
        }
        if (settings.cameraEnabled) {
            col.item(getString(R.string.webcam_address)) { showWebcamAddress() }
            if (hasMicrophone) col.item(onOff(R.string.camera_sound, settings.cameraSound)) {
                settings.cameraSound = !settings.cameraSound
                cameraChanged()
            }
            col.item(getString(R.string.webcam_resolution) + " · " + settings.webcamResolution) {
                choose(R.string.webcam_resolution, CameraSensor.resolutions(), settings.webcamResolution, { it }) {
                    settings.webcamResolution = it
                    SatelliteBus.cameraChangedLocally?.invoke()
                }
            }
            col.item(getString(R.string.webcam_fps) + " · ${settings.webcamFps}") {
                enterValue(R.string.webcam_fps, (1..15).toList(), 1..15, settings.webcamFps, "FPS") {
                    settings.webcamFps = it
                    SatelliteBus.cameraChangedLocally?.invoke()
                }
            }
        }
    }

    private fun sensors(col: LinearLayout) = page(col) {
        if (hasMicrophone) col.item(onOff(R.string.sound_sensor, settings.soundEnabled)) {
            settings.soundEnabled = !settings.soundEnabled
            soundChanged()
        }
        if (BluetoothProxy.supported(this)) col.item(onOff(R.string.bluetooth_proxy, settings.bluetoothProxy)) {
            settings.bluetoothProxy = !settings.bluetoothProxy
            SatelliteBus.bluetoothChangedLocally?.invoke()
            build()
            if (settings.bluetoothProxy && !BluetoothProxy.locationOn(this)) askLocation()
        }
    }

    private fun kiosk(col: LinearLayout) = page(col) {
        col.item(onOff(R.string.menu_block_swipes, settings.blockSwipes)) {
            settings.blockSwipes = !settings.blockSwipes
            kioskChanged(KioskChange.BLOCK_SWIPES)
        }
        col.item(onOff(R.string.menu_launcher, Kiosk.isLauncher(this))) {
            Kiosk.setLauncher(this, !Kiosk.isLauncher(this))
            kioskChanged(KioskChange.LAUNCHER)
        }
        if (Miui.isMiui) {
            val state = when (Miui.autostartAllowed(this)) {
                true -> " · " + getString(R.string.state_on)
                false -> " · " + getString(R.string.state_off)
                null -> ""
            }
            col.item(getString(R.string.miui_autostart_open) + state) { Miui.openAutostartSettings(this) }
        }
        col.item(getString(R.string.menu_exit), 16) { confirmExit() }
    }

    private fun device(col: LinearLayout) = page(col) {
        col.item(getString(R.string.menu_device)) { startActivity(SetupActivity.intent(this, onlyDevice = true)) }
        col.item(getString(R.string.menu_language) + " · " + languageName(settings.language)) { chooseLanguage() }
        col.item(getString(R.string.menu_android_settings)) { Ui.open(this, Intent(android.provider.Settings.ACTION_SETTINGS)) }
        col.item(getString(R.string.menu_restart)) { Kiosk.restartApp(this) }
    }

    private fun updates(col: LinearLayout) = page(col) {
        col.addFull(Ui.text(this, getString(R.string.update_title, BuildConfigCompat.versionName(this)), 14f))
        updateButton = col.item(updateLabel()) { update() }
        col.item(onOff(R.string.update_auto, settings.checkUpdates)) {
            Updates.setAuto(!settings.checkUpdates)
            build()
        }
        col.item(getString(R.string.update_channel, channelName(settings.devUpdates))) { chooseChannel() }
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

    private var updateButton: Button? = null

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
            Updates.ready() != null -> if (!Miui.isMiui) Updates.install(this) else AlertDialog.Builder(this)
                .setTitle(getString(R.string.update_title, release.version))
                .setMessage(R.string.update_miui) // MIUI then blocks the start of the app after its own update
                .setPositiveButton(R.string.update_install_short) { _, _ -> Updates.install(this) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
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

    private fun chooseZoom(title: Int, current: Int, set: (Int) -> Unit) = enterValue(title,
        (DisplayOptions.ZOOM_MIN..DisplayOptions.ZOOM_MAX step 5).toList(),
        DisplayOptions.ZOOM_MIN..DisplayOptions.ZOOM_MAX, current, "%") {
        set(it)
        displayChanged()
    }

    private fun seconds(s: Int) = if (s == 0) getString(R.string.never) else "$s s"
    private fun percent(p: Int) = if (p < 0) getString(R.string.brightness_system) else "$p %"
    private fun hhmm(m: Int) = String.format(java.util.Locale.ROOT, "%02d:%02d", m / 60, m % 60)

    /**
     * A number: a slider for the usual values ([stops]), a field for any value of [range], always in step with each other.
     * [special] is a value outside the range with a name and its own button (never, as Android).
     */
    private fun enterValue(title: Int, stops: List<Int>, range: IntRange, current: Int, unit: String,
                           special: Pair<Int, Int>? = null, set: (Int) -> Unit) {
        val shown = current.coerceIn(range)
        val field = Ui.field(this, "${range.first} – ${range.last}", shown.toString(), android.text.InputType.TYPE_CLASS_NUMBER).apply {
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            gravity = Gravity.END
            minEms = 4
            setSelectAllOnFocus(true)
        }
        fun nearest(v: Int) = stops.indices.minByOrNull { kotlin.math.abs(stops[it] - v) } ?: 0
        val bar = SeekBar(this).apply {
            max = stops.size - 1
            progress = nearest(shown)
        }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return // moved by the field below: keep what was typed
                field.error = null
                field.setText(stops[progress].toString())
                field.setSelection(field.length())
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        field.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) {
                // Only for a typed value: the slider must not jump under the finger.
                val v = s.toString().toIntOrNull() ?: return
                if (!bar.isPressed) bar.progress = nearest(v)
            }
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
        })
        val pad = Ui.dp(this, 20)
        val box = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad / 2)
            isFocusableInTouchMode = true // takes the focus first, so that the keyboard waits for a touch on the field
            addView(bar, LinearLayout.LayoutParams(0, Ui.dp(context, 48), 1f))
            addView(field)
            addView(Ui.text(context, unit))
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
        if (special != null) builder.setNeutralButton(getString(special.second).replaceFirstChar { it.uppercase() }) { _, _ ->
            set(special.first)
            screenChanged()
        }
        val dialog = builder.create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        Ui.atTop(dialog)
        dialog.show()
        // Set after show(): a value out of range is explained and the dialog stays open.
        val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        ok.setOnClickListener {
            val v = field.text.toString().toIntOrNull()
            if (v == null || v !in range) {
                field.requestFocus()
                field.error = "${range.first} – ${range.last} $unit"
            } else {
                dialog.dismiss()
                set(v)
                screenChanged()
            }
        }
        field.setOnEditorActionListener { _, _, event ->
            if (event == null || event.action == android.view.KeyEvent.ACTION_DOWN) ok.performClick() // the keypad, or Enter on a real keyboard
            true
        }
    }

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

    /** The page of the screen: a dashboard of SlimDash, one of its views, or another address. */
    private fun chooseDashboard() {
        val all = Screen.dashboards.entries.toList()
        if (all.isEmpty()) return editDashboardUrl() // SlimDash not reached yet
        val title = Screen.dashboardTitle(settings.dashboardUrl)
        val checked = if (title != null) all.indexOfFirst { it.key == title } else all.size
        val labels = all.map { it.key } + getString(R.string.screensaver_other)
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_dashboard_page)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, i ->
                d.dismiss()
                if (i == all.size) editDashboardUrl()
                else Screen.address(all[i].value)?.let { settings.dashboardUrl = it; displayChanged() }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun editDashboardUrl() =
        editAddress(R.string.menu_dashboard_page, R.string.dashboard_help, settings.dashboardUrl, optional = false) {
            settings.dashboardUrl = it
            displayChanged()
        }

    private fun editScreensaverUrl() =
        editAddress(R.string.menu_screensaver_url, R.string.screensaver_help, settings.screensaverUrl, optional = true) {
            Screen.setStandbyAddress(it)
            screenChanged()
        }

    /** The address of a page, shown without the access key of SlimDash, which is added back. */
    private fun editAddress(title: Int, help: Int, current: String, optional: Boolean, set: (String) -> Unit) {
        val field = Ui.field(this, "http://…", SlimDashProbe.hideKey(current),
            android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI)
        val pad = Ui.dp(this, 20)
        val box = android.widget.FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(field) }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(help)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val text = field.text.toString().trim()
                val address = if (text.isEmpty() && optional) "" else SlimDashProbe.withKey(text, settings.slimdashUrl)
                if (address == null) {
                    android.widget.Toast.makeText(this, R.string.url_invalid, android.widget.Toast.LENGTH_LONG).show()
                } else {
                    set(address)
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
        val address = "rtsp://${localAddress()}:${RtspServer.PORT}${RtspServer.PATH}"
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
        private const val STATE_SECTION = "section"

        /** Slider stops, closer together for small values. */
        private val TIMEOUTS = listOf(5, 10, 15, 20, 30, 45, 60, 90, 120, 180, 300, 600, 900, 1800, 3600, 7200, 14400)
        private val LUX_THRESHOLDS = listOf(1, 2, 5, 10, 20, 30, 50, 75, 100, 150, 200, 300, 500, 1000, 2000, 5000, 10000)
    }

    private fun localAddress() = LocalNetwork.address(this)?.hostAddress ?: "—"
}
