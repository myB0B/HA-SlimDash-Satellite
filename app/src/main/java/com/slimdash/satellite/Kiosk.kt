package com.slimdash.satellite

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

/** Kiosk helpers: home screen (launcher) mode, restart, crash watchdog, blocking of the status bar. */
object Kiosk {
    private const val HOME_ALIAS = "com.slimdash.satellite.HomeAlias"
    private const val CRASH_WINDOW_MS = 60_000L
    private const val MAX_CRASHES = 3

    // ---- Home screen (launcher) ----

    fun isLauncher(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(ComponentName(context, HOME_ALIAS)) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    /**
     * Declares (or not) the app as a home screen. Android then offers it when the Home button is pressed;
     * when another launcher is already the default, the user picks SlimDash Satellite in Android's settings.
     */
    fun setLauncher(context: Context, enabled: Boolean) {
        context.packageManager.setComponentEnabledSetting(
            ComponentName(context, HOME_ALIAS),
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
        SatelliteBus.menuRefresh?.invoke()
    }

    /** Opens the screen where the default home app is chosen (Android 5+), from the display activity. */
    fun openHomeSettings(activity: Activity) {
        val intent = if (Build.VERSION.SDK_INT >= 21) Intent(android.provider.Settings.ACTION_HOME_SETTINGS)
        else Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        try { activity.startActivity(intent) } catch (e: Exception) { Log.w(TAG, "No home settings: $e") }
    }

    // ---- Restart and watchdog ----

    /** Shows the display again in [delayMs], even if the process has died in the meantime. */
    fun scheduleDisplay(context: Context, delayMs: Long) {
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val flags = PendingIntent.FLAG_CANCEL_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val pi = PendingIntent.getActivity(context, 1, intent, flags)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + delayMs, pi)
    }

    /** Restarts the whole app (process included). */
    fun restartApp(context: Context) {
        scheduleDisplay(context, 1500)
        Process.killProcess(Process.myPid())
    }

    /**
     * Crash watchdog: after an uncaught exception the display is started again 2 s later,
     * unless the app crashed [MAX_CRASHES] times within a minute (it would loop).
     */
    fun installCrashWatchdog(context: Context) {
        val app = context.applicationContext
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            Log.e(TAG, "Crash in thread ${thread.name}", e)
            try {
                val prefs = app.getSharedPreferences("watchdog", Context.MODE_PRIVATE)
                val now = System.currentTimeMillis()
                val recent = (prefs.getString("crashes", "") ?: "").split(',')
                    .mapNotNull { it.toLongOrNull() }.filter { now - it < CRASH_WINDOW_MS } + now
                prefs.edit().putString("crashes", recent.joinToString(",")).commit()
                if (recent.size <= MAX_CRASHES && Settings(app).isConfigured) scheduleDisplay(app, 2000)
                else Log.e(TAG, "Too many crashes: no automatic restart")
            } catch (_: Throwable) {}
            Process.killProcess(Process.myPid())
            System.exit(10)
        }
    }

    // ---- Blocking of the status bar ----

    /** Closes the notification shade. Works up to Android 11; from Android 12 only Device Owner mode can. */
    @SuppressLint("WrongConstant", "MissingPermission")
    fun collapseStatusBar(context: Context) {
        if (Build.VERSION.SDK_INT > 30) return
        try {
            @Suppress("DEPRECATION")
            context.sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS))
        } catch (_: Exception) {}
        try {
            val sbm = context.getSystemService("statusbar")
            val method = sbm?.javaClass?.getMethod("collapsePanels")
            method?.invoke(sbm)
        } catch (_: Exception) {}
    }

    /** True when an overlay can be drawn over the status bar (Android 4.4 to 7.1, with the overlay permission). */
    fun canBlockStatusBarTouches(context: Context): Boolean =
        Build.VERSION.SDK_INT < 26 && (Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(context))

    fun overlayPermissionIntent(context: Context): Intent? =
        if (Build.VERSION.SDK_INT >= 23) Intent(
            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName)
        ) else null

    /**
     * Invisible strip over the status bar that swallows the swipe opening the notification shade.
     * Touches are passed to [onTouch] so that the corner gesture still works there.
     */
    @Suppress("DEPRECATION")
    @SuppressLint("ClickableViewAccessibility")
    fun addStatusBarBlocker(context: Context, onTouch: (MotionEvent) -> Unit): View? {
        if (!canBlockStatusBarTouches(context)) return null
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = context.resources.displayMetrics.density
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            (30 * density).toInt(),
            WindowManager.LayoutParams.TYPE_SYSTEM_ERROR,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSPARENT,
        ).apply { gravity = Gravity.TOP }
        val view = View(context)
        view.setOnTouchListener { _, ev -> onTouch(ev); true }
        return try {
            wm.addView(view, params)
            view
        } catch (e: Exception) {
            Log.w(TAG, "Status bar blocker refused: $e")
            null
        }
    }

    fun removeView(context: Context, view: View?) {
        if (view == null) return
        try { (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(view) } catch (_: Exception) {}
    }
}
