package com.slimdash.satellite

import android.os.SystemClock
import java.io.File

/**
 * Load of the whole processor (all cores, all apps), averaged between two calls of [percent].
 * /proc/stat gives it directly, but Android 8+ closes it to apps: the time each core spent idle is used there.
 */
class CpuLoad {
    /** Time spent idle and total time, in the same unit, since the device started. */
    private class Times(val idle: Double, val total: Double)

    private val read: (() -> Times?)? = listOf(::fromProcStat, ::fromIdleStates).firstOrNull { it() != null }
    private var last: Times? = read?.invoke()

    val available: Boolean get() = read != null

    fun percent(): Float? {
        val now = read?.invoke() ?: return null
        val before = last
        last = now
        val total = now.total - (before ?: return null).total
        if (total <= 0) return null
        return (100 * (1 - (now.idle - before.idle) / total)).coerceIn(0.0, 100.0).toFloat()
    }

    private fun fromProcStat(): Times? = try {
        // cpu user nice system idle iowait irq softirq steal (guest times are already counted in user)
        val v = File("/proc/stat").bufferedReader().use { it.readLine() }
            .trim().split(Regex("\\s+")).drop(1).take(8).map { it.toDouble() }
        if (v.size >= 5) Times(v[3] + v[4], v.sum()) else null
    } catch (_: Exception) { null }

    private fun fromIdleStates(): Times? = try {
        val cores = File(CPU).listFiles { f -> f.name.matches(Regex("cpu\\d+")) }.orEmpty()
        val idle = cores.sumOf { core ->
            File(core, "cpuidle").listFiles { f -> f.name.startsWith("state") }.orEmpty()
                .sumOf { File(it, "time").readText().trim().toDouble() } // µs
        }
        if (idle > 0) Times(idle, cores.size * SystemClock.elapsedRealtimeNanos() / 1000.0) else null
    } catch (_: Exception) { null }

    private companion object { const val CPU = "/sys/devices/system/cpu" }
}
