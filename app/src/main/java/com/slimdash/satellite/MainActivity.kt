package com.slimdash.satellite

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.window.OnBackInvokedDispatcher
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.slimdash.satellite.esphome.LogLevel

/**
 * Full screen display of the SlimDash dashboard, with an offline page that retries by itself,
 * recovery when the WebView renderer dies, and the kiosk options.
 */
class MainActivity : Activity(), DisplayControl {
    override fun attachBaseContext(base: android.content.Context) = super.attachBaseContext(Lang.wrap(base))

    private lateinit var settings: Settings
    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private lateinit var offline: OfflineView
    private val cornerTaps = ArrayList<Long>()
    private val handler = Handler(Looper.getMainLooper())

    /**
     * Error of the current load; null while it loads normally. Only load() clears it: the WebView's own
     * error page also "finishes loading" and must not hide the offline page.
     */
    private var loadError: String? = null
    private var retryDelayS = RETRY_MIN_S
    private var retryAt = 0L
    private var statusBarBlocker: View? = null
    private lateinit var standbyView: View
    /** Over everything, standby included: created on the first message. */
    private var messageView: MessageView? = null
    /** Shown while someone watches the webcam, over everything; touches go through it. */
    private var webcamLight: View? = null
    private var screensaver: WebView? = null
    /** The touch that woke the screen: its following events are not passed to the page. */
    private var swallowTouch = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        Certs.init(this)
        Screen.init(this)
        DisplayOptions.applyRotation(this, settings)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showOverLockScreen()
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30)
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        webView = createWebView()
        offline = OfflineView(this) { retryNow() }
        root.addView(webView)
        root.addView(offline)
        standbyView = View(this).apply { setBackgroundColor(Color.BLACK); visibility = View.GONE }
        root.addView(standbyView)
        setContentView(root)
        SatelliteBus.display = this
        webcamChanged()
        registerBackHandler()
        @Suppress("DEPRECATION")
        registerReceiver(networkReceiver, IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION))
        language = settings.language
        if (!settings.isConfigured) startActivity(SetupActivity.intent(this))
        // The dashboard is loaded by onResume, also after the setup assistant.
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(screensaverPage: Boolean = false) = WebView(this).apply {
        // Development builds: the page can be inspected from a computer (chrome://inspect, adb).
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        setBackgroundColor(Color.BLACK)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.useWideViewPort = true // the page's viewport is used, which the zoom relies on
        settings.userAgentString = settings.userAgentString + " SlimDashSatellite/" +
            BuildConfigCompat.versionName(this@MainActivity)
        // The screensaver has no offline page: it stays black.
        webViewClient = if (screensaverPage) PageClient() else Client()
        // Rotation or window change: the zoomed page needs its width again.
        addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ -> if (r - l != or - ol) applyZoom(this) }
    }

    /** Address loaded last; null until the first load. */
    private var loadedUrl: String? = null

    private fun start() {
        SatelliteService.start(this)
        load()
    }

    private fun load() {
        handler.removeCallbacks(retryTick)
        loadError = null
        offline.showConnecting()
        loadedUrl = settings.dashboardUrl
        Certs.clearRefused() // filled again if the server still presents one
        webView.loadUrl(settings.dashboardUrl)
        scheduleAutoReload()
    }

    override fun settingsChanged() {
        if (settings.isConfigured && loadedUrl != settings.dashboardUrl) {
            retryDelayS = RETRY_MIN_S
            load()
        }
        scheduleAutoReload()
        DisplayOptions.applyRotation(this, settings)
        applyZoom(webView)
        screensaver?.let { applyZoom(it) }
    }

    private fun applyZoom(view: WebView) {
        val width = view.width / resources.displayMetrics.density
        val percent = if (view === screensaver) settings.standbyZoomPercent else settings.zoomPercent
        if (width > 0) view.evaluateJavascript(DisplayOptions.zoomScript(percent, width), null)
    }

    // ---- Standby (see Screen) ----

    override fun applyScreen() {
        val asleep = Screen.asleep
        val saver = asleep && !Screen.isOff && Screen.mode() == Screen.MODE_SCREENSAVER
        window.attributes = window.attributes.apply { screenBrightness = Screen.windowBrightness() }
        standbyView.visibility = if (asleep && !saver) View.VISIBLE else View.GONE
        if (saver) {
            val url = settings.screensaverUrl
            val view = screensaver ?: createWebView(screensaverPage = true).also {
                screensaver = it
                root.addView(it, root.indexOfChild(standbyView))
            }
            if (view.url != url) view.loadUrl(url)
        } else {
            screensaver?.let { root.removeView(it); it.destroy() }
            screensaver = null
        }
    }

    override fun messageChanged() {
        val message = OnScreenMessage.current
        if (message == null) {
            messageView?.visibility = View.GONE
            return
        }
        val view = messageView ?: MessageView(this).also {
            messageView = it
            root.addView(it)
        }
        view.show(message)
        view.visibility = View.VISIBLE
        webcamLight?.bringToFront()
    }

    override fun webcamChanged() {
        if (SatelliteBus.webcamViewers == 0) {
            webcamLight?.let { root.removeView(it) }
            webcamLight = null
            return
        }
        if (webcamLight != null) return
        val dp = resources.displayMetrics.density
        webcamLight = TextView(this).apply {
            setText(R.string.webcam_live)
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding((10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xE0C62828.toInt())
                cornerRadius = 14 * dp
            }
        }
        val margin = (10 * dp).toInt()
        root.addView(webcamLight, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { setMargins(margin, margin, margin, margin) })
    }

    override fun snapshot(): android.graphics.Bitmap? {
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return null
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        canvas.drawColor(Color.BLACK)
        for (v in listOfNotNull<View>(webView, offline, messageView)) {
            if (v.visibility != View.VISIBLE) continue
            canvas.save()
            canvas.translate(v.left.toFloat(), v.top.toFloat())
            v.draw(canvas)
            canvas.restore()
        }
        return bmp
    }

    /**
     * Microphone (sound sensor) and camera, when enabled: asked once per start of the app, so that a refusal is not
     * asked again and again.
     */
    /** A permission dialog is open: the next request waits for its answer (onRequestPermissionsResult asks again). */
    private var asking = false

    override fun askPermissions() {
        if (Build.VERSION.SDK_INT < 23 || asking) return
        val wanted = ArrayList<String>()
        if (settings.soundEnabled || settings.cameraEnabled && settings.cameraSound) wanted.add(android.Manifest.permission.RECORD_AUDIO)
        if (settings.cameraEnabled) wanted.add(android.Manifest.permission.CAMERA)
        if (settings.bluetoothProxy && BluetoothProxy.supported(this)) wanted.addAll(BluetoothProxy.permissions())
        // Each permission is asked once per start of the app: a refusal is not asked again and again.
        val missing = wanted.filter {
            it !in permissionsAsked && checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return
        permissionsAsked.addAll(missing)
        asking = true
        requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        asking = false
        SatelliteBus.soundChangedLocally?.invoke()
        SatelliteBus.cameraChangedLocally?.invoke()
        SatelliteBus.bluetoothChangedLocally?.invoke()
    }

    @Suppress("DEPRECATION")
    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
        }
    }

    /**
     * A lock screen without code or pattern is only a swipe: the app removes it, like FLAG_DISMISS_KEYGUARD did before
     * Android 8.1. A lock screen with a code stays (the dashboard is shown over it).
     */
    private fun dismissPlainLockScreen() {
        if (Build.VERSION.SDK_INT < 27) return
        val km = getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager
        if (km.isKeyguardLocked && !km.isKeyguardSecure) km.requestDismissKeyguard(this, null)
    }

    override fun certificatesChanged() {
        webView.clearSslPreferences()
        screensaver?.clearSslPreferences()
        load()
    }

    override fun clearCacheAndReload() {
        webView.clearCache(true)
        load()
    }

    private val autoReload = Runnable { reloadPage() }

    /** Reloads every N seconds, counted from the last (re)load. */
    private fun scheduleAutoReload() {
        handler.removeCallbacks(autoReload)
        val seconds = settings.autoReloadSec
        if (seconds > 0) handler.postDelayed(autoReload, seconds * 1000L)
    }

    /** Asked by the local menu: leave the kiosk, the service keeps running for Home Assistant. */
    override fun leave() {
        finish()
    }

    override fun reloadPage() {
        if (offline.visibility == View.VISIBLE) {
            load()
        } else {
            webView.reload()
            scheduleAutoReload()
        }
    }

    private fun retryNow() {
        if (settings.isConfigured) load()
    }

    /** Accepts the certificates the user accepted ([Certs]), and refuses the others as Android does. */
    private open inner class PageClient : WebViewClient() {
        override fun onPageFinished(view: WebView, url: String?) = applyZoom(view)

        @SuppressLint("WebViewClientOnReceivedSslError") // only one exact certificate per server
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            if (Certs.isAccepted(error)) {
                handler.proceed()
            } else {
                handler.cancel()
                refused(error)
            }
        }

        open fun refused(error: SslError) {}

        /** The renderer of the screensaver died: the screen stays black until the next standby, the app goes on. */
        @TargetApi(26) // only called from Android 8
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            SatelliteBus.log(LogLevel.WARN, "Renderer of the screensaver gone (crash: ${detail.didCrash()})")
            root.removeView(view)
            view.destroy()
            if (screensaver === view) {
                screensaver = null
                standbyView.visibility = View.VISIBLE // black, instead of the dashboard behind
            }
            return true
        }
    }

    private inner class Client : PageClient() {
        override fun refused(error: SslError) {
            val server = Certs.server(error.url ?: "")
            SatelliteBus.log(LogLevel.WARN, "Certificate of $server refused")
            if (server == Certs.server(settings.dashboardUrl)) pageFailed(getString(R.string.cert_refused_offline))
        }

        override fun onPageFinished(view: WebView, url: String?) {
            super.onPageFinished(view, url)
            SatelliteBus.displayState(url = if (loadError == null) url else null)
            if (loadError == null) {
                retryDelayS = RETRY_MIN_S
                offline.visibility = View.GONE
            }
        }

        /** Network errors of the page itself (Android calls this one for the main frame only). */
        @Deprecated("Kept for Android 4.4 to 5.1; newer versions call it for the main frame.")
        override fun onReceivedError(view: WebView, errorCode: Int, description: String?, failingUrl: String?) {
            pageFailed(description ?: "error $errorCode")
        }

        @TargetApi(23) // only called from Android 6
        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (!request.isForMainFrame) return
            val code = response.statusCode
            pageFailed(
                if (code == 403) getString(R.string.offline_access_denied)
                else getString(R.string.offline_http_error, code)
            )
        }

        /** The renderer died (crash or memory): a new WebView replaces it, instead of the whole app dying. */
        @TargetApi(26) // only called from Android 8
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            SatelliteBus.log(LogLevel.WARN, "WebView renderer gone (crash: ${detail.didCrash()}), reloading")
            root.removeView(view)
            view.destroy()
            webView = createWebView()
            root.addView(webView, 0)
            load()
            return true
        }
    }

    private fun pageFailed(reason: String) {
        val first = loadError == null && offline.visibility != View.VISIBLE
        loadError = reason
        if (first || retryDelayS == RETRY_MIN_S) SatelliteBus.log(LogLevel.WARN, "Dashboard unreachable: $reason")
        retryAt = SystemClock.elapsedRealtime() + retryDelayS * 1000L
        retryDelayS = minOf(retryDelayS * 2, RETRY_MAX_S)
        offline.showError(settings.dashboardUrl, reason)
        handler.removeCallbacks(retryTick)
        handler.post(retryTick)
    }

    private val retryTick = object : Runnable {
        override fun run() {
            val left = ((retryAt - SystemClock.elapsedRealtime() + 999) / 1000).toInt()
            if (left <= 0) {
                load()
            } else {
                offline.showCountdown(left)
                handler.postDelayed(this, 1000)
            }
        }
    }

    /** Back on the network: retry at once instead of waiting for the countdown. */
    private val networkReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val connected = (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                .activeNetworkInfo?.isConnected == true
            if (connected && loadError != null && settings.isConfigured) {
                retryDelayS = RETRY_MIN_S
                load()
            }
        }
    }

    // ---- Kiosk ----

    override fun applyKioskOptions(changed: KioskChange) {
        when (changed) {
            KioskChange.BLOCK_SWIPES -> {
                updateStatusBarBlocker()
                if (settings.blockSwipes && Build.VERSION.SDK_INT in 23..25 && !Kiosk.canBlockStatusBarTouches(this)) {
                    // The overlay needs a permission that only the user can grant, on the device.
                    Kiosk.overlayPermissionIntent(this)?.let { startActivitySafely(it) }
                }
            }
            KioskChange.LAUNCHER -> if (Kiosk.isLauncher(this)) Kiosk.openHomeSettings(this)
        }
    }

    private fun updateStatusBarBlocker() {
        val wanted = settings.blockSwipes && !isFinishing
        if (wanted && statusBarBlocker == null) {
            statusBarBlocker = Kiosk.addStatusBarBlocker(applicationContext) { ev -> cornerTap(ev.rawX, ev.rawY, ev) }
        } else if (!wanted && statusBarBlocker != null) {
            Kiosk.removeView(applicationContext, statusBarBlocker)
            statusBarBlocker = null
        }
    }

    private fun startActivitySafely(intent: Intent) {
        try { startActivity(intent) } catch (e: Exception) { SatelliteBus.log(LogLevel.WARN, "Cannot open $intent: $e") }
    }

    /** The app never leaves by Back: it goes back in the page history only. */
    private fun goBack() {
        if (webView.canGoBack()) webView.goBack()
    }

    /** Back gesture and button up to Android 12 (from Android 13, see registerBackHandler). */
    @Deprecated("Replaced by OnBackInvokedCallback from Android 13")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() = goBack()

    private fun registerBackHandler() {
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { goBack() }
        }
    }

    /** Language this screen was made in. */
    private var language = ""

    override fun onResume() {
        super.onResume()
        if (settings.language != language) { // chosen in the setup assistant
            recreate()
            return
        }
        SatelliteBus.displayState(shown = true)
        // Keeps the camera and the microphone allowed once the screen is off, see SatelliteService.
        if (Build.VERSION.SDK_INT >= 30 && settings.isConfigured) SatelliteService.start(this)
        DisplayOptions.applyRotation(this, settings)
        hideSystemBars()
        updateStatusBarBlocker()
        applyScreen()
        dismissPlainLockScreen()
        messageChanged()
        askPermissions()
        if (settings.isConfigured && loadedUrl != settings.dashboardUrl) {
            retryDelayS = RETRY_MIN_S
            if (loadedUrl == null) start() else load()
        }
    }

    /** Another screen of the app or of Android is in front (menu, settings): it must stay usable. */
    override fun onPause() {
        SatelliteBus.displayState(shown = false)
        super.onPause()
    }

    override fun onStop() {
        Kiosk.removeView(applicationContext, statusBarBlocker)
        statusBarBlocker = null
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
        } else if (settings.blockSwipes) {
            // The notification shade took the focus: close it (Android 11 and older).
            Kiosk.collapseStatusBar(this)
            handler.postDelayed({ Kiosk.collapseStatusBar(this) }, 300)
        }
    }

    override fun onDestroy() {
        if (SatelliteBus.display === this) SatelliteBus.display = null
        handler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(networkReceiver) } catch (_: Exception) {}
        Kiosk.removeView(applicationContext, statusBarBlocker)
        statusBarBlocker = null
        webView.destroy()
        screensaver?.destroy()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN)
        }
    }

    /** Five taps in the top left corner within 3 seconds open the settings. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) swallowTouch = Screen.userActivity()
        if (swallowTouch) return true
        if (cornerTap(ev.rawX, ev.rawY, ev)) return true
        return super.dispatchTouchEvent(ev)
    }

    /** Counts the taps in the corner; true when the fifth one opened the settings. */
    private fun cornerTap(x: Float, y: Float, ev: MotionEvent): Boolean {
        if (ev.actionMasked != MotionEvent.ACTION_DOWN) return false
        val corner = 80 * resources.displayMetrics.density
        if (x < corner && y < corner) {
            val now = SystemClock.elapsedRealtime()
            cornerTaps.add(now)
            cornerTaps.removeAll { now - it > 3000 }
            if (cornerTaps.size >= 5) {
                cornerTaps.clear()
                openMenu()
                return true
            }
        } else {
            cornerTaps.clear()
        }
        return false
    }

    /** The local menu, after the PIN when one is set. */
    private fun openMenu() {
        if (!settings.isConfigured) {
            startActivity(SetupActivity.intent(this))
            return
        }
        if (!settings.hasPin) {
            startActivity(Intent(this, MenuActivity::class.java))
            return
        }
        val wait = (pinLockedUntil - SystemClock.elapsedRealtime() + 999) / 1000
        if (wait > 0) {
            Toast.makeText(this, getString(R.string.pin_locked, wait), Toast.LENGTH_LONG).show()
            return
        }
        val field = EditText(this).apply {
            setSingleLine(true)
            inputType = Ui.PIN_INPUT // after setSingleLine, which would show the digits
        }
        val pad = Ui.dp(this, 20)
        val box = FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(field) }
        @Suppress("DEPRECATION") AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setTitle(R.string.pin_ask)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (settings.checkPin(field.text.toString())) {
                    pinFailures = 0
                    startActivity(Intent(this, MenuActivity::class.java))
                } else {
                    pinFailures++
                    SatelliteBus.log(LogLevel.WARN, "Wrong PIN for the local menu ($pinFailures)")
                    if (pinFailures >= PIN_MAX_FAILURES) {
                        pinFailures = 0
                        pinLockedUntil = SystemClock.elapsedRealtime() + PIN_LOCK_MS
                    }
                    Toast.makeText(this, R.string.pin_wrong, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
            .also(Ui::atTop)
            .show()
    }

    companion object {
        private const val RETRY_MIN_S = 5
        private const val RETRY_MAX_S = 60
        private const val PIN_MAX_FAILURES = 5
        private const val PIN_LOCK_MS = 60_000L

        // Kept for the life of the process, so that closing the dialog does not reset them.
        private var pinFailures = 0
        private val permissionsAsked = HashSet<String>()
        private var pinLockedUntil = 0L
    }
}

/** Native page shown over the WebView while SlimDash cannot be reached. */
private class OfflineView(context: Context, onRetry: () -> Unit) : LinearLayout(context) {
    private val title = TextView(context)
    private val detail = TextView(context)
    private val status = TextView(context)

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        setBackgroundColor(Color.BLACK)
        isClickable = true // touches do not reach the error page underneath
        val pad = (24 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad, pad, pad)
        title.setTextColor(Color.WHITE)
        title.textSize = 22f
        title.gravity = Gravity.CENTER
        title.text = context.getString(R.string.offline_title)
        detail.setTextColor(Color.LTGRAY)
        detail.textSize = 15f
        detail.gravity = Gravity.CENTER
        detail.setPadding(0, pad / 2, 0, pad / 2)
        status.setTextColor(Color.GRAY)
        status.textSize = 15f
        status.gravity = Gravity.CENTER
        addView(title)
        addView(detail)
        addView(status)
        addView(Button(context).apply {
            text = context.getString(R.string.offline_retry_now)
            setOnClickListener { onRetry() }
        }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = pad / 2 })
        visibility = GONE
    }

    /** First load: stays hidden (the black page) unless the page fails. */
    fun showConnecting() {
        status.text = context.getString(R.string.offline_retrying)
    }

    fun showError(url: String, reason: String) {
        detail.text = url + "\n" + reason
        visibility = VISIBLE
    }

    fun showCountdown(seconds: Int) {
        status.text = context.getString(R.string.offline_retry, seconds)
    }
}
