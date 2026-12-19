package com.slimdash.satellite.esphome

/**
 * Demo server for the PC test with aioesphomeapi (tools/test_client.py).
 * One entity of each type; every command is echoed back as the new state and logged.
 * Arguments: [port] [base64 key or "plain"]
 */
fun main(args: Array<String>) {
    val port = args.getOrNull(0)?.toInt() ?: 16053
    val keyArg = args.getOrNull(1) ?: "plain"
    val psk = if (keyArg == "plain") null else java.util.Base64.getDecoder().decode(keyArg)
    lateinit var server: EspHomeServer
    server = EspHomeServer(
        DeviceInfo(
            name = "slimdash-demo",
            friendlyName = "SlimDash Demo",
            macAddress = "02:00:00:12:34:56",
            hardware = "PC demo 1.0",
            projectVersion = "0.2.0",
        ),
        psk, port,
    ) { level, msg -> println("[$level] $msg"); server.sendLog(level, msg) }

    val battery = SensorEntity(EntityMeta("battery", "Battery", deviceClass = "battery"), unit = "%")
    val presses = SensorEntity(EntityMeta("presses", "Reload presses"))
    val charging = BinarySensorEntity(EntityMeta("charging", "Charging", deviceClass = "battery_charging"))
    val url = TextSensorEntity(EntityMeta("current_url", "Current URL", category = EntityCategory.DIAGNOSTIC))
    lateinit var keepOn: SwitchEntity
    keepOn = SwitchEntity(EntityMeta("keep_on", "Keep screen on", category = EntityCategory.CONFIG)) { keepOn.publish(it) }
    lateinit var dashboard: SelectEntity
    dashboard = SelectEntity(EntityMeta("dashboard", "Dashboard"), listOf("maison", "cuisine")) { dashboard.publish(it) }
    lateinit var loadUrl: TextEntity
    loadUrl = TextEntity(EntityMeta("load_url", "Load URL")) { loadUrl.publish(it); url.publish(it) }
    lateinit var zoom: NumberEntity
    zoom = NumberEntity(EntityMeta("zoom", "Zoom", category = EntityCategory.CONFIG), 50f, 200f, 10f, "%") { zoom.publish(it) }
    var count = 0
    val reload = ButtonEntity(EntityMeta("reload", "Reload page", deviceClass = "restart")) {
        count++; presses.publish(count.toFloat())
    }
    listOf(battery, presses, charging, url, keepOn, dashboard, loadUrl, zoom, reload).forEach(server::addEntity)
    battery.publish(87f); presses.publish(0f); charging.publish(true); url.publish("http://demo/maison")
    keepOn.publish(true); dashboard.publish("maison"); loadUrl.publish(null); zoom.publish(100f)
    server.start()
    println("READY on $port")
    Thread.sleep(Long.MAX_VALUE)
}
