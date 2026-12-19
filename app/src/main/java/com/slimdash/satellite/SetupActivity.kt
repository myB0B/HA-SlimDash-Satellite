package com.slimdash.satellite

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import com.slimdash.satellite.Ui.addFull

/**
 * Setup assistant: one subject per page, with the progress above and Back / Next below.
 * On the first start it goes through every page; from the local menu, only through the ones of the chosen subject.
 * The choices are saved by the last page, or when it opens on the first start: Home Assistant can then find the
 * device while its key is on the screen.
 */
class SetupActivity : Activity() {
    override fun attachBaseContext(base: Context) = super.attachBaseContext(Lang.wrap(base))

    private enum class Page(val title: Int) {
        WELCOME(R.string.setup_welcome_title),
        SERVER(R.string.setup_server_title),
        DASHBOARD(R.string.setup_dashboard_title),
        NAME(R.string.setup_name_title),
        PIN(R.string.setup_pin_title),
        STARTUP(R.string.setup_startup_title),
        KEY(R.string.setup_key_title),
    }

    private lateinit var settings: Settings
    private lateinit var pages: List<Page>
    private var current = 0
    private var firstSetup = false

    // The frame: header, content that scrolls, buttons.
    private lateinit var frame: LinearLayout
    private lateinit var step: TextView
    private lateinit var progress: LinearLayout
    private lateinit var title: TextView
    private lateinit var scroll: ScrollView
    private lateinit var backButton: Button
    private lateinit var nextButton: Button

    // What the assistant is building.
    private var base = ""
    private var address = ""
    private var accessKey = ""
    private var dashboard = ""
    private var dashboards: List<SlimDashProbe.Dashboard> = emptyList()
    private var name = ""
    private var apiKey = ""
    private var pin: String? = null
    private var pinChanged = false
    private var searched: List<String>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        Certs.init(this)
        DisplayOptions.applyRotation(this, settings)
        firstSetup = !settings.isConfigured
        pages = when {
            firstSetup -> Page.values().filter { it != Page.STARTUP || startupRows().isNotEmpty() }
            intent.getBooleanExtra(EXTRA_ONLY_DEVICE, false) -> listOf(Page.NAME, Page.PIN, Page.KEY)
            else -> listOf(Page.SERVER, Page.DASHBOARD)
        }
        apiKey = settings.apiKey
        name = settings.friendlyName.ifEmpty { hardwareName() }
        Uri.parse(settings.dashboardUrl).let { u ->
            if (!u.host.isNullOrEmpty()) {
                base = "${u.scheme}://${u.host}:${SlimDashProbe.port(u)}"
                dashboard = u.pathSegments.firstOrNull() ?: ""
                accessKey = u.getQueryParameter("k") ?: ""
                // As the user would type it: only the host when the rest is the default.
                address = if (u.scheme == "http" && SlimDashProbe.port(u) == SlimDashProbe.PORT) u.host ?: "" else base
            }
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // the key is read from another device
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { goBack() }
        }
        buildFrame()
        show(0)
    }

    // ---- Frame ----

    private fun buildFrame() {
        frame = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        step = Ui.text(this, "", 14f).apply { setTextColor(ACCENT) }
        progress = LinearLayout(this)
        for (i in pages.indices) progress.addView(View(this), LinearLayout.LayoutParams(0, Ui.dp(this, 4), 1f).apply {
            if (i > 0) leftMargin = Ui.dp(this@SetupActivity, 4)
        })
        title = Ui.title(this, "").apply { setPadding(0, Ui.dp(context, 12), 0, Ui.dp(context, 4)) }
        scroll = ScrollView(this)
        backButton = Ui.button(this, getString(R.string.back)) { goBack() }
        nextButton = Ui.button(this, "") {}
        val buttons = LinearLayout(this)
        buttons.addView(backButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        buttons.addView(nextButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = Ui.dp(this@SetupActivity, 8)
        })
        frame.addFull(step, 0)
        frame.addFull(progress, 0)
        frame.addFull(title, 0)
        frame.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        frame.addFull(buttons, 8)
        setContentView(frame)
        applyMargins()
    }

    /** On a wide screen, the content stays in a readable column in the middle. */
    private fun applyMargins() {
        val edge = Ui.dp(this, 16)
        val side = maxOf(Ui.dp(this, 20), (resources.displayMetrics.widthPixels - Ui.dp(this, 600)) / 2)
        frame.setPadding(side, edge, side, edge)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyMargins()
    }

    private fun show(index: Int) {
        current = index
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(frame.windowToken, 0)
        val page = pages[index]
        step.text = getString(R.string.setup_step, index + 1, pages.size)
        for (i in pages.indices) progress.getChildAt(i).setBackgroundColor(if (i <= index) ACCENT else PENDING)
        title.setText(page.title)
        backButton.visibility = if (index == 0 && firstSetup) View.INVISIBLE else View.VISIBLE
        nextButton.isEnabled = true
        nextButton.setText(if (index == pages.size - 1) R.string.setup_finish else R.string.next)
        val col = Ui.column(this, 0)
        scroll.removeAllViews()
        scroll.addView(col)
        scroll.scrollTo(0, 0)
        when (page) {
            Page.WELCOME -> showWelcome(col)
            Page.SERVER -> showServer(col)
            Page.DASHBOARD -> showDashboard(col)
            Page.NAME -> showName(col)
            Page.PIN -> showPin(col)
            Page.STARTUP -> showStartup(col)
            Page.KEY -> showKey(col)
        }
    }

    private fun onNext(action: () -> Unit) = nextButton.setOnClickListener { action() }

    private fun goNext() {
        if (current < pages.size - 1) {
            if (firstSetup && pages[current + 1] == Page.KEY) save()
            show(current + 1)
            return
        }
        save()
        if (!firstSetup) Ui.toast(this, R.string.saved)
        setResult(RESULT_OK)
        finish()
    }

    private fun goBack() {
        if (current > 0) show(current - 1) else if (!firstSetup) finish()
    }

    @Deprecated("Back is handled the same way on every Android version.")
    @android.annotation.SuppressLint("GestureBackNavigation", "MissingSuperCall")
    override fun onBackPressed() = goBack()

    override fun onResume() {
        super.onResume()
        if (pages[current] == Page.STARTUP) show(current) // back from Android's settings
    }

    private fun choice(group: RadioGroup, text: CharSequence, checked: Boolean, onChosen: () -> Unit) {
        val b = RadioButton(this).apply {
            this.text = text
            textSize = 18f
            id = group.childCount + 1
            minHeight = Ui.dp(context, 56)
            gravity = Gravity.CENTER_VERTICAL
        }
        group.addView(b, RadioGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (checked) group.check(b.id)
        b.setOnClickListener { onChosen() }
    }

    /** The action key of the keyboard does the same as the Next button. */
    private fun EditText.nextOnEnter() = apply { setOnEditorActionListener { _, _, _ -> nextButton.performClick(); true } }

    // ---- Welcome ----

    private fun showWelcome(col: LinearLayout) {
        col.addFull(Ui.text(this, getString(R.string.setup_welcome)))
        col.addFull(Ui.text(this, getString(R.string.menu_language), 14f), 16)
        val group = RadioGroup(this)
        for ((code, label) in Lang.CHOICES) {
            choice(group, label.ifEmpty { getString(R.string.language_auto) }, code == settings.language) {
                if (code != settings.language) {
                    settings.language = code
                    recreate()
                }
            }
        }
        col.addFull(group)
        onNext { goNext() }
    }

    // ---- SlimDash ----

    private fun showServer(col: LinearLayout) {
        col.addFull(Ui.text(this, getString(R.string.setup_server_help)))
        val found = Ui.column(this, 0)
        col.addFull(found)
        col.addFull(Ui.text(this, getString(R.string.setup_server_address), 14f), 12)
        val field = Ui.field(this, getString(R.string.setup_server_hint), address, InputType.TYPE_TEXT_VARIATION_URI).nextOnEnter()
        col.addFull(field)
        // The access key is asked only when SlimDash wants one.
        val keyBlock = Ui.column(this, 0)
        val key = Ui.field(this, getString(R.string.setup_access_key_hint), accessKey).nextOnEnter()
        keyBlock.addFull(Ui.text(this, getString(R.string.setup_access_key), 14f), 8)
        keyBlock.addFull(key)
        keyBlock.visibility = if (accessKey.isEmpty()) View.GONE else View.VISIBLE
        col.addFull(keyBlock)
        val status = Ui.text(this, "", 15f)
        col.addFull(status, 8)
        val skip = Ui.button(this, getString(R.string.setup_server_skip)) {
            base = SlimDashProbe.baseUrl(field.text.toString()) ?: return@button
            address = field.text.toString().trim()
            accessKey = key.text.toString().trim()
            dashboards = emptyList()
            goNext()
        }
        skip.visibility = View.GONE
        col.addFull(skip)

        fun tryServer() {
            val b = SlimDashProbe.baseUrl(field.text.toString())
            if (b == null) {
                status.text = getString(R.string.setup_server_missing)
                return
            }
            val k = key.text.toString().trim()
            status.text = getString(R.string.setup_server_checking, b)
            nextButton.isEnabled = false
            background({ SlimDashProbe.listDashboards(b, k) }) { r ->
                nextButton.isEnabled = true
                when (r) {
                    is SlimDashProbe.Result.Ok -> {
                        base = b
                        address = field.text.toString().trim()
                        accessKey = k
                        dashboards = r.dashboards
                        goNext()
                    }
                    SlimDashProbe.Result.Denied -> {
                        status.text = getString(R.string.setup_server_denied)
                        keyBlock.visibility = View.VISIBLE
                        key.requestFocus()
                    }
                    is SlimDashProbe.Result.Untrusted -> {
                        status.text = getString(R.string.cert_refused)
                        Certs.ask(this, r.server, r.certificate) { tryServer() }
                    }
                    is SlimDashProbe.Result.Failed -> {
                        status.text = getString(R.string.setup_server_failed, b, r.reason)
                        // Old Android, strict server: the list cannot be read, but the page may work in the WebView.
                        if (b.startsWith("https://")) skip.visibility = View.VISIBLE
                    }
                }
            }
        }
        onNext { tryServer() }

        fun showFound(hosts: List<String>) {
            found.removeAllViews()
            found.addFull(Ui.text(this, getString(
                if (hosts.isEmpty()) R.string.setup_search_none else R.string.setup_search_found), 14f), 12)
            if (field.text.isEmpty() && hosts.size == 1) field.setText(hosts[0])
            val group = RadioGroup(this)
            for (h in hosts) choice(group, "Home Assistant · $h", field.text.toString() == h) { field.setText(h) }
            found.addFull(group)
        }
        val known = searched
        if (known != null) {
            showFound(known)
        } else {
            found.addFull(Ui.text(this, getString(R.string.setup_searching), 14f), 12)
            background({ SlimDashProbe.discoverHomeAssistant(this) }) { hosts ->
                searched = hosts
                showFound(hosts)
            }
        }
    }

    // ---- Dashboard ----

    private fun showDashboard(col: LinearLayout) {
        col.addFull(Ui.text(this, getString(
            if (dashboards.isEmpty()) R.string.setup_dashboard_none else R.string.setup_dashboard_help)))
        if (dashboard.isEmpty() && dashboards.isNotEmpty()) dashboard = dashboards[0].name
        var typed = dashboards.none { it.name == dashboard }
        val other = Ui.field(this, getString(R.string.setup_dashboard_hint), if (typed) dashboard else "").nextOnEnter()
        if (dashboards.isNotEmpty()) {
            other.visibility = if (typed) View.VISIBLE else View.GONE
            val group = RadioGroup(this)
            for (d in dashboards) {
                val label = if (d.label.isEmpty() || d.label == d.title) d.title else "${d.title} · ${d.label}"
                choice(group, label, d.name == dashboard) {
                    dashboard = d.name
                    typed = false
                    other.visibility = View.GONE
                }
            }
            choice(group, getString(R.string.setup_dashboard_other), typed) {
                typed = true
                other.visibility = View.VISIBLE
                other.requestFocus()
            }
            col.addFull(group, 8)
        }
        col.addFull(other)
        onNext {
            val text = other.text.toString().trim().trim('/')
            if (typed && text.isEmpty()) {
                other.error = getString(R.string.setup_dashboard_hint)
                other.requestFocus()
            } else {
                if (typed) dashboard = text
                goNext()
            }
        }
    }

    // ---- Name ----

    private fun showName(col: LinearLayout) {
        col.addFull(Ui.text(this, getString(R.string.setup_name_help)))
        val field = Ui.field(this, getString(R.string.setup_name_hint), name,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS).nextOnEnter()
        col.addFull(field, 12)
        onNext {
            val n = field.text.toString().trim()
            if (n.isEmpty()) {
                field.error = getString(R.string.setup_name_missing)
                field.requestFocus()
            } else {
                name = n
                goNext()
            }
        }
    }

    // ---- PIN ----

    private fun showPin(col: LinearLayout) {
        col.addFull(Ui.text(this, getString(R.string.setup_pin_help)))
        val state = Ui.text(this, "", 18f)
        fun showState() {
            val has = if (pinChanged) pin != null else settings.hasPin
            state.text = getString(if (has) R.string.pin_set else R.string.pin_none)
        }
        showState()
        col.addFull(state, 16)
        col.addFull(Ui.button(this, getString(R.string.pin_change)) {
            Ui.askNewPin(this) { p -> pin = p; pinChanged = true; showState() }
        }, 8)
        onNext { goNext() }
    }

    // ---- Keep the app running ----

    /** An Android setting that keeps the app running; [allowed] is null when it cannot be read. */
    private class Row(val label: Int, val help: Int, val allowed: Boolean?, val open: () -> Unit)

    /** Only what this device needs. */
    private fun startupRows(): List<Row> {
        val rows = ArrayList<Row>()
        if (Miui.isMiui) rows.add(Row(R.string.miui_autostart_open, R.string.miui_autostart_help, Miui.autostartAllowed(this)) {
            Miui.openAutostartSettings(this)
        })
        if (Build.VERSION.SDK_INT >= 29) rows.add(Row(R.string.setup_overlay, R.string.setup_overlay_help,
            android.provider.Settings.canDrawOverlays(this)) { Kiosk.overlayPermissionIntent(this)?.let { Ui.open(this, it) } })
        if (Build.VERSION.SDK_INT >= 23) rows.add(Row(R.string.setup_battery, R.string.setup_battery_help,
            (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)) {
            Ui.open(this, Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        })
        return rows
    }

    private fun showStartup(col: LinearLayout) {
        col.addFull(Ui.text(this, getString(R.string.setup_startup_help)))
        for (r in startupRows()) {
            val done = r.allowed == true
            col.addFull(Ui.text(this, (if (done) "✓  " else "") + getString(r.label), 18f).apply { if (done) setTextColor(ACCENT) }, 16)
            col.addFull(Ui.text(this, getString(r.help), 14f), 0)
            if (!done) col.addFull(Ui.button(this, getString(R.string.setup_open_setting)) { r.open() })
        }
        onNext { goNext() }
    }

    // ---- Key ----

    private fun showKey(col: LinearLayout) {
        col.addFull(Ui.text(this,
            if (firstSetup) getString(R.string.setup_key_steps, name, settings.deviceName) else getString(R.string.setup_key)))
        val qr = ImageView(this)
        val size = minOf(Ui.dp(this, 220), resources.displayMetrics.widthPixels - Ui.dp(this, 40))
        col.addView(qr, LinearLayout.LayoutParams(size, size).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = Ui.dp(this@SetupActivity, 12)
        })
        val keyText = Ui.centered(Ui.text(this, "", 15f)).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        col.addFull(keyText)
        fun refresh() {
            qr.setImageBitmap(Ui.qrCode(apiKey, size))
            keyText.text = apiKey
        }
        fun change(key: String) {
            apiKey = key
            refresh()
            if (firstSetup) save() // Home Assistant may be asking for it right now
        }
        refresh()
        col.addFull(Ui.button(this, getString(R.string.setup_key_copy)) { Ui.copy(this, "ESPHome key", apiKey) })
        col.addFull(Ui.button(this, getString(R.string.setup_key_other)) {
            AlertDialog.Builder(this)
                .setTitle(R.string.setup_key_other)
                .setItems(arrayOf(getString(R.string.setup_key_new), getString(R.string.setup_key_enter))) { _, i ->
                    if (i == 0) change(Settings.newKey()) else enterKey { change(it) }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        })
        if (!firstSetup) col.addFull(Ui.text(this, getString(R.string.setup_key_change_warning), 14f))
        onNext { goNext() }
    }

    private fun enterKey(done: (String) -> Unit) {
        val field = Ui.field(this, "base64", "")
        val layout = Ui.column(this, 20).apply { addFull(field) }
        AlertDialog.Builder(this)
            .setTitle(R.string.setup_key_enter)
            .setView(layout)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val k = field.text.toString().trim()
                if (Settings.isValidKey(k)) done(k) else Ui.toast(this, R.string.setup_key_invalid)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---- Saving ----

    private fun save() {
        val restart = settings.isConfigured && (name != settings.friendlyName || apiKey != settings.apiKey)
        if (Page.SERVER in pages) settings.dashboardUrl = SlimDashProbe.dashboardUrl(base, dashboard, accessKey)
        settings.friendlyName = name
        settings.apiKey = apiKey
        if (pinChanged) settings.setPin(pin)
        // The ESPHome server takes its name and key when it starts.
        if (restart) stopService(Intent(this, SatelliteService::class.java))
        else SatelliteBus.settingsChangedLocally?.invoke()
        SatelliteService.start(this)
    }

    /** Runs [work] on a background thread, then [done] on the main thread if the page is still the same. */
    private fun <T> background(work: () -> T, done: (T) -> Unit) {
        val content = scroll.getChildAt(0)
        Thread({
            val r = work()
            runOnUiThread { if (!isFinishing && scroll.getChildAt(0) === content) done(r) }
        }, "setup").start()
    }

    companion object {
        const val EXTRA_ONLY_DEVICE = "only_device"
        private const val ACCENT = 0xFF29B6F6.toInt()
        private const val PENDING = 0xFF444444.toInt()

        fun intent(context: Context, onlyDevice: Boolean = false): Intent =
            Intent(context, SetupActivity::class.java).putExtra(EXTRA_ONLY_DEVICE, onlyDevice)
    }
}
