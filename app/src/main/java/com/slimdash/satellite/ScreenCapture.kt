package com.slimdash.satellite

import android.graphics.Bitmap
import com.slimdash.satellite.esphome.CameraEntity
import com.slimdash.satellite.esphome.EspHomeServer
import com.slimdash.satellite.esphome.LogLevel
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Second camera for Home Assistant: a picture of the dashboard the satellite shows (or of its offline page).
 * Made only when Home Assistant asks for one; the black standby screen is not in it, the dashboard under it is.
 */
class ScreenCapture(private val log: (LogLevel, String) -> Unit) {
    private val image = CameraEntity(entityMeta("screen_capture", R.string.ha_screen_capture, icon = "mdi:monitor-screenshot")) { capture() }

    fun addTo(server: EspHomeServer) = server.addEntity(image)

    /** Called on a network thread: the view is drawn on the main thread, the JPEG is made here. */
    private fun capture(): ByteArray? {
        var bitmap: Bitmap? = null
        val done = CountDownLatch(1)
        SatelliteBus.onMain {
            try { bitmap = SatelliteBus.display?.snapshot() } catch (e: Throwable) { log(LogLevel.WARN, "Screen capture: $e") }
            done.countDown()
        }
        if (!done.await(5, TimeUnit.SECONDS)) return null
        val bmp = bitmap ?: return null
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
