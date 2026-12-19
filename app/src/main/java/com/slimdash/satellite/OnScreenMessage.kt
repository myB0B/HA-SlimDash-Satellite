package com.slimdash.satellite

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.slimdash.satellite.esphome.ActionArgType
import com.slimdash.satellite.esphome.ActionEntity
import com.slimdash.satellite.esphome.BinarySensorEntity
import com.slimdash.satellite.esphome.EspHomeServer
import com.slimdash.satellite.esphome.LogLevel

/**
 * A message from Home Assistant shown over the dashboard (actions "show_message" and "clear_message").
 * It wakes the screen, and closes when touched or after its duration. One message at a time: a new one
 * replaces the one shown. Kept here (not in the activity) so it survives the menu or a restart of the display.
 */
object OnScreenMessage {
    data class Message(val title: String, val text: String, val durationS: Int)

    @Volatile var current: Message? = null
        private set

    private val main = Handler(Looper.getMainLooper())
    private var log: (LogLevel, String) -> Unit = { _, _ -> }
    private val shownSensor = BinarySensorEntity(entityMeta("message_shown", R.string.ha_message_shown, icon = "mdi:message-alert"))

    private val closeLater = Runnable { clear("timeout") }

    fun addTo(server: EspHomeServer, log: (LogLevel, String) -> Unit) {
        this.log = log
        server.addEntity(ActionEntity("show_message", listOf(
            "title" to ActionArgType.STRING,
            "message" to ActionArgType.STRING,
            "duration" to ActionArgType.INT,
        )) { args -> main.post { show(args[0] as String, args[1] as String, args[2] as Int) } })
        server.addEntity(ActionEntity("clear_message", emptyList()) { main.post { clear("Home Assistant") } })
        server.addEntity(shownSensor)
        shownSensor.publish(current != null)
    }

    /** [durationS] 0 or less: shown until touched or cleared. */
    fun show(title: String, text: String, durationS: Int) {
        if (title.isBlank() && text.isBlank()) { clear("empty message"); return }
        current = Message(title.trim(), text.trim(), durationS)
        main.removeCallbacks(closeLater)
        if (durationS > 0) main.postAtTime(closeLater, SystemClock.uptimeMillis() + durationS * 1000L)
        log(LogLevel.INFO, "Message shown" + if (durationS > 0) " for $durationS s" else " until touched")
        Screen.wake("message")
        changed()
    }

    fun clear(reason: String) {
        main.removeCallbacks(closeLater)
        if (current == null) return
        current = null
        log(LogLevel.INFO, "Message closed ($reason)")
        changed()
    }

    private fun changed() {
        shownSensor.publish(current != null)
        SatelliteBus.display?.messageChanged()
    }
}
