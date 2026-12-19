package com.slimdash.satellite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Starts the app after the device boots and after an update of the app.
 * The service starts in every case; the display starts directly up to Android 9, and from Android 10 when the
 * app is the home screen (Android shows it) or has the "display over other apps" permission.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in ACTIONS) return
        if (!Settings(context).isConfigured) return
        Log.i(TAG, "Starting after $action")
        SatelliteService.start(context, showDisplay = true)
    }

    companion object {
        private val ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            Intent.ACTION_MY_PACKAGE_REPLACED,
        )
    }
}
