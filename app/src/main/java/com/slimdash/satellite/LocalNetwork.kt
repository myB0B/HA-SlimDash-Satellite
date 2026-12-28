package com.slimdash.satellite

import android.content.Context
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** The device on the local network, by Wi-Fi or by cable. */
object LocalNetwork {
    /** IPv4 address of the Wi-Fi, else of the cable; null without either. */
    fun address(context: Context): InetAddress? = wifi(context) ?: cable()

    @Suppress("DEPRECATION")
    private fun wifi(context: Context): InetAddress? {
        val manager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val ip = manager?.connectionInfo?.ipAddress ?: 0
        if (ip == 0) return null
        return InetAddress.getByAddress(ByteArray(4) { (ip shr 8 * it and 0xFF).toByte() })
    }

    private fun cable(): InetAddress? = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.name.startsWith("eth") && it.isUp }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
    } catch (_: Exception) { null }
}
