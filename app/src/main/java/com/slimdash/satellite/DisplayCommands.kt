package com.slimdash.satellite

import android.os.Handler
import android.os.HandlerThread
import com.slimdash.satellite.esphome.ButtonEntity
import com.slimdash.satellite.esphome.EntityCategory
import com.slimdash.satellite.esphome.EspHomeServer
import com.slimdash.satellite.esphome.LogLevel
import com.slimdash.satellite.esphome.NumberEntity
import com.slimdash.satellite.esphome.NumberMode
import com.slimdash.satellite.esphome.SelectEntity
import com.slimdash.satellite.esphome.TextEntity

/**
 * What Home Assistant can change on the display: the dashboard (from the list SlimDash publishes), any address,
 * a periodic reload, and a cache reset. Settings are saved on the device, so they survive a restart.
 */
class DisplayCommands(private val settings: Settings, private val log: (LogLevel, String) -> Unit) {
    private val thread = HandlerThread("commands").apply { start() }
    private val handler = Handler(thread.looper)
    private var server: EspHomeServer? = null

    private val dashboard = SelectEntity(
        entityMeta("dashboard", R.string.ha_dashboard, icon = "mdi:view-dashboard", category = EntityCategory.CONFIG), emptyList(),
    ) { label ->
        val address = Screen.dashboards[label]?.let { Screen.address(it) } ?: return@SelectEntity
        log(LogLevel.INFO, "Dashboard set to '$label' by Home Assistant")
        apply(address)
    }

    private val url = TextEntity(entityMeta("url", R.string.ha_url, icon = "mdi:web", category = EntityCategory.CONFIG), maxLength = 255) { text ->
        val address = SlimDashProbe.withKey(text.trim(), settings.slimdashUrl)
        if (address == null) {
            log(LogLevel.WARN, "URL refused (http:// or https:// expected): $text")
            publishStates() // Home Assistant shows the address in use again
            return@TextEntity
        }
        log(LogLevel.INFO, "URL set by Home Assistant: ${SlimDashProbe.hideKey(address)}")
        apply(address)
    }

    private val autoReload = NumberEntity(
        entityMeta("auto_reload", R.string.ha_auto_reload, icon = "mdi:timer-refresh-outline", category = EntityCategory.CONFIG),
        min = 0f, max = Settings.MAX_RELOAD_S.toFloat(), step = 1f, unit = "s", mode = NumberMode.BOX,
    ) { seconds ->
        settings.autoReloadSec = seconds.toInt()
        publishStates()
        SatelliteBus.onMain { SatelliteBus.display?.settingsChanged() }
    }

    private val clearCache = ButtonEntity(
        entityMeta("clear_cache", R.string.ha_clear_cache, icon = "mdi:broom", category = EntityCategory.CONFIG)
    ) {
        log(LogLevel.INFO, "Cache cleared by Home Assistant")
        SatelliteBus.onMain { SatelliteBus.display?.clearCacheAndReload() }
    }

    private val rotation = SelectEntity(
        entityMeta("rotation", R.string.ha_rotation, icon = "mdi:screen-rotation", category = EntityCategory.CONFIG),
        DisplayOptions.ROTATIONS.map { it.haLabel },
    ) { label ->
        val r = DisplayOptions.ROTATIONS.firstOrNull { it.haLabel == label } ?: return@SelectEntity
        settings.rotation = r.key
        publishStates()
        SatelliteBus.onMain { SatelliteBus.display?.settingsChanged() }
    }

    private val zoom = NumberEntity(
        entityMeta("zoom", R.string.ha_zoom, icon = "mdi:magnify-plus-outline", category = EntityCategory.CONFIG),
        min = DisplayOptions.ZOOM_MIN.toFloat(), max = DisplayOptions.ZOOM_MAX.toFloat(), step = 1f, unit = "%",
        mode = NumberMode.SLIDER,
    ) { percent ->
        settings.zoomPercent = Math.round(percent)
        publishStates()
        SatelliteBus.onMain { SatelliteBus.display?.settingsChanged() }
    }

    private val standbyZoom = NumberEntity(
        entityMeta("standby_zoom", R.string.ha_standby_zoom, icon = "mdi:magnify-plus-outline", category = EntityCategory.CONFIG),
        min = DisplayOptions.ZOOM_MIN.toFloat(), max = DisplayOptions.ZOOM_MAX.toFloat(), step = 1f, unit = "%",
        mode = NumberMode.SLIDER,
    ) { percent ->
        settings.standbyZoomPercent = Math.round(percent)
        publishStates()
        SatelliteBus.onMain { SatelliteBus.display?.settingsChanged() }
    }

    fun addTo(server: EspHomeServer) {
        this.server = server
        listOf(dashboard, url, autoReload, clearCache, rotation, zoom, standbyZoom).forEach { server.addEntity(it) }
    }

    /**
     * Reads the list of dashboards before the server starts (Home Assistant reads the options when it connects),
     * then every 15 minutes: a new list makes Home Assistant reconnect to read the options again.
     */
    fun loadOptions() {
        refreshOptions()
        publishStates()
        handler.postDelayed(periodic, REFRESH_MS)
    }

    fun start() {
        SatelliteBus.settingsChangedLocally = { handler.post { refreshAndTell() } }
    }

    fun stop() {
        SatelliteBus.settingsChangedLocally = null
        handler.removeCallbacksAndMessages(null)
        thread.quit()
    }

    private val periodic = object : Runnable {
        override fun run() {
            refreshAndTell()
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    private fun refreshAndTell() {
        if (refreshOptions()) {
            log(LogLevel.INFO, "The list of dashboards changed: Home Assistant reconnects to read it")
            server?.dropClients()
        }
        publishStates()
    }

    /** True when the options changed. Keeps the previous list when SlimDash cannot be reached. */
    private fun refreshOptions(): Boolean {
        var address = settings.dashboardUrl
        var (base, key) = SlimDashProbe.split(address) ?: return false
        var result = SlimDashProbe.listDashboards(base, key)
        val known = SlimDashProbe.split(settings.slimdashUrl)
        if (!hasDashboards(result) && known != null && known.first != base) { // the page shown is not of SlimDash
            address = settings.slimdashUrl
            base = known.first
            key = known.second
            result = SlimDashProbe.listDashboards(base, key)
        }
        val r = when (result) {
            is SlimDashProbe.Result.Ok -> result
            is SlimDashProbe.Result.Failed -> { log(LogLevel.WARN, "Dashboard list unavailable: ${result.reason}"); return false }
            else -> return false
        }
        if (hasDashboards(r)) settings.slimdashUrl = address
        val titles = r.dashboards.groupingBy { it.title }.eachCount()
        // Titles may repeat ("SlimDash" twice): then the name tells them apart.
        val map = LinkedHashMap<String, String>()
        for (d in r.dashboards) map[if (titles[d.title] == 1) d.title else "${d.title} (${d.name})"] = d.name
        val pages = pages(base, key, r.dashboards, map)
        val changed = pages.keys.toList() != dashboard.options
        dashboard.options = pages.keys.toList()
        Screen.setDashboards(pages)
        return changed
    }

    private fun hasDashboards(r: SlimDashProbe.Result) = r is SlimDashProbe.Result.Ok && r.dashboards.isNotEmpty()

    /** Every view can be chosen: "SlimDash" (its first view), then "SlimDash · Weather"... */
    private fun pages(
        base: String, key: String, dashboards: List<SlimDashProbe.Dashboard>, titles: Map<String, String>,
    ): Map<String, Screen.DashboardPage> {
        val pages = LinkedHashMap<String, Screen.DashboardPage>()
        for ((title, name) in titles) {
            val views = SlimDashProbe.listViews(base, key, dashboards.first { it.name == name })
            if (views == null) { // no answer: the views known so far stay
                val known = Screen.dashboards.filterValues { it.name == name }
                pages.putAll(known.ifEmpty { mapOf(title to Screen.DashboardPage(name, null, true)) })
                continue
            }
            pages[title] = Screen.DashboardPage(name, views.firstOrNull()?.id, true)
            for (v in views.drop(1)) {
                val label = "$title · ${v.title}"
                pages[if (label in pages) "$label (${v.id})" else label] = Screen.DashboardPage(name, v.id, false)
            }
        }
        return pages
    }

    private fun publishStates() {
        val current = settings.dashboardUrl
        dashboard.publish(Screen.dashboardTitle(current))
        url.publish(SlimDashProbe.hideKey(current).take(255))
        autoReload.publish(settings.autoReloadSec.toFloat())
        rotation.publish(DisplayOptions.rotation(settings).haLabel)
        zoom.publish(settings.zoomPercent.toFloat())
        standbyZoom.publish(settings.standbyZoomPercent.toFloat())
    }

    private fun apply(address: String) {
        settings.dashboardUrl = address
        publishStates()
        SatelliteBus.onMain { SatelliteBus.display?.settingsChanged() }
    }

    companion object {
        private const val REFRESH_MS = 15 * 60_000L
    }
}
