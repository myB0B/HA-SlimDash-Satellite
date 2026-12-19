package com.slimdash.satellite

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.text.Html
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import javax.jmdns.JmDNS
import javax.net.ssl.HttpsURLConnection

/**
 * Finds SlimDash on the network and reads its list of dashboards. Blocking calls: never on the main thread.
 *
 * SlimDash itself is not announced on the network (the add-on container is not on the host network), so the
 * search looks for Home Assistant's own announcement (`_home-assistant._tcp`) and tries port 8099 there.
 */
object SlimDashProbe {
    const val PORT = 8099

    class Dashboard(val name: String, val title: String, val label: String)

    /** A view (tab) of a dashboard; [id] is what its address takes: `?view=<id>`. */
    class View(val id: String, val title: String)

    sealed class Result {
        class Ok(val dashboards: List<Dashboard>) : Result()
        /** HTTP 403: the access key is missing or wrong, or this network is not allowed. */
        object Denied : Result()
        /** HTTPS with a certificate that neither Android nor the user accepted. */
        class Untrusted(val server: String, val certificate: java.security.cert.X509Certificate) : Result()
        class Failed(val reason: String) : Result()
    }

    /** Home Assistant servers announced on the local network, as IPv4 addresses. */
    @Suppress("DEPRECATION")
    fun discoverHomeAssistant(context: Context, timeoutMs: Long = 5000): List<String> {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val ip = wifi.connectionInfo?.ipAddress ?: 0
        if (ip == 0) return emptyList()
        val addr = InetAddress.getByAddress(byteArrayOf(
            (ip and 0xFF).toByte(), (ip shr 8 and 0xFF).toByte(), (ip shr 16 and 0xFF).toByte(), (ip shr 24 and 0xFF).toByte()
        ))
        val lock = wifi.createMulticastLock("slimdash-search").apply { setReferenceCounted(false); acquire() }
        var mdns: JmDNS? = null
        try {
            mdns = JmDNS.create(addr, "slimdash-search")
            val found = LinkedHashSet<String>()
            for (info in mdns.list("_home-assistant._tcp.local.", timeoutMs)) {
                info.inet4Addresses.forEach { found.add(it.hostAddress ?: return@forEach) }
                // The announcement also carries the address set in Home Assistant.
                for (prop in listOf("internal_url", "base_url")) {
                    val host = info.getPropertyString(prop)?.let { Uri.parse(it).host }
                    if (!host.isNullOrEmpty() && host.matches(Regex("[0-9.]+"))) found.add(host)
                }
            }
            return found.toList()
        } catch (e: Throwable) {
            return emptyList()
        } finally {
            try { mdns?.close() } catch (_: Throwable) {}
            if (lock.isHeld) lock.release()
        }
    }

    /**
     * Base address of SlimDash from what the user typed: an IP address or host ("192.168.1.10"),
     * or a full address ("http://ha.local:8099/kitchen", whose path is dropped).
     */
    fun baseUrl(input: String): String? {
        val text = input.trim().trimEnd('/')
        if (text.isEmpty()) return null
        val uri = Uri.parse(if (text.contains("://")) text else "http://$text")
        val host = uri.host ?: return null
        if (host.isEmpty()) return null
        return "${uri.scheme ?: "http"}://$host:${port(uri)}"
    }

    /** Port of an address: without one, SlimDash's own for http, the usual one for https (reverse proxy). */
    fun port(u: Uri): Int = if (u.port > 0) u.port else if (u.scheme?.lowercase() == "https") 443 else PORT

    /** Android's refusal of the server's certificate, if any (null: accepted, or not https). Blocking. */
    fun untrusted(address: String): Certs.Untrusted? {
        val server = Certs.server(address) ?: return null
        try { get("https://$server/") } catch (e: Certs.Untrusted) { return e }
        return null
    }

    /** The address without the SlimDash access key (`k`), for what leaves the device. */
    fun hideKey(address: String): String {
        val u = Uri.parse(address)
        if (u.getQueryParameter("k") == null) return address
        val b = u.buildUpon().clearQuery()
        for (name in u.queryParameterNames) if (name != "k") u.getQueryParameters(name).forEach { b.appendQueryParameter(name, it) }
        return b.build().toString()
    }

    /** Base address ("http://host:8099") and access key of a configured dashboard address. */
    fun split(address: String): Pair<String, String>? {
        val u = Uri.parse(address)
        val host = u.host
        if (host.isNullOrEmpty()) return null
        return "${u.scheme}://$host:${port(u)}" to (u.getQueryParameter("k") ?: "")
    }

    /**
     * Address typed in Home Assistant, which never sees the access key: an address on the same SlimDash as
     * [current] gets the key back. Null when it is not an http:// or https:// address.
     */
    fun withKey(text: String, current: String): String? {
        if (!text.startsWith("http://") && !text.startsWith("https://")) return null
        val (base, key) = split(current) ?: return text
        val target = split(text) ?: return null
        if (key.isEmpty() || target.first != base || target.second.isNotEmpty()) return text
        return text + (if (text.contains('?')) "&" else "?") + "k=" + Uri.encode(key)
    }

    /** Address of a dashboard (its first view without [view]), with the access key when SlimDash needs one. */
    fun dashboardUrl(base: String, name: String, key: String, view: String? = null): String {
        val query = listOfNotNull(
            view?.let { "view=" + Uri.encode(it) },
            if (key.isEmpty()) null else "k=" + URLEncoder.encode(key, "UTF-8"),
        )
        return "$base/${Uri.encode(name)}" + if (query.isEmpty()) "" else "?" + query.joinToString("&")
    }

    /**
     * The dashboards published by SlimDash: its JSON list when it has one (`/api/dashboards`),
     * otherwise its home page (a list of links, or a redirection when there is only one dashboard).
     */
    fun listDashboards(base: String, key: String): Result {
        val query = if (key.isEmpty()) "" else "?k=" + URLEncoder.encode(key, "UTF-8")
        try {
            val api = get("$base/api/dashboards$query")
            when {
                api.code == 403 -> return Result.Denied
                api.code == 200 && api.body.trimStart().startsWith("{") -> return Result.Ok(parseJson(api.body))
            }
            val home = get("$base/$query")
            return when (home.code) {
                403 -> Result.Denied
                in 300..399 -> {
                    // A single dashboard: SlimDash redirects to it ("/kitchen?k=...").
                    val name = Uri.parse(home.location ?: "").pathSegments.firstOrNull()
                    if (name.isNullOrEmpty()) Result.Failed("HTTP ${home.code}")
                    else Result.Ok(listOf(Dashboard(name, name, "")))
                }
                200 -> {
                    val list = parseHome(home.body)
                    if (list.isEmpty() && !home.body.contains("SlimDash")) Result.Failed("not SlimDash") else Result.Ok(list)
                }
                else -> Result.Failed("HTTP ${home.code}")
            }
        } catch (e: Certs.Untrusted) {
            return Result.Untrusted(e.server, e.certificate)
        } catch (e: Exception) {
            return Result.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun parseJson(body: String): List<Dashboard> {
        val array = JSONObject(body).optJSONArray("dashboards") ?: return emptyList()
        return (0 until array.length()).map { i ->
            val d = array.getJSONObject(i)
            val name = d.getString("name")
            Dashboard(name, d.optString("title", name), d.optString("label", ""))
        }
    }

    private val LINK = Regex("""<a class="card dl" href="/([^"?]+)[^"]*"><b>(.*?)</b><br><span class="sub">(.*?)</span>""")

    @Suppress("DEPRECATION")
    private fun parseHome(html: String): List<Dashboard> = LINK.findAll(html).map {
        fun text(s: String) = Html.fromHtml(s).toString()
        Dashboard(Uri.decode(it.groupValues[1]), text(it.groupValues[2]), text(it.groupValues[3]))
    }.toList()

    private val TAB = Regex("""<a class="tab[^"]*" href="[^"]*[?&;]view=(\d+)[^"]*" title="([^"]*)"""")
    private val TITLE = Regex("<title>(.*?)</title>")
    private val VIEWS = Regex("""/ (\d+(?:,\d+)+)$""")

    /**
     * The views of a dashboard, first one first; null when SlimDash does not answer. They are read in its tab bar or,
     * when the dashboard hides it, from the numbers of its label ("dashboard-slimdash / 2,3") and each view's title.
     */
    @Suppress("DEPRECATION")
    fun listViews(base: String, key: String, dashboard: Dashboard): List<View>? = try {
        fun text(s: String) = Html.fromHtml(s).toString().trim()
        fun page(view: String?): String {
            val r = get(dashboardUrl(base, dashboard.name, key, view))
            if (r.code != 200) throw IOException("HTTP ${r.code}")
            return r.body
        }
        val tabs = TAB.findAll(page(null)).map { View(it.groupValues[1], text(it.groupValues[2])) }.toList()
        if (tabs.isNotEmpty()) tabs
        else VIEWS.find(dashboard.label.trim())?.groupValues?.get(1)?.split(",").orEmpty().map { id ->
            View(id, text(TITLE.find(page(id))?.groupValues?.get(1) ?: id))
        }
    } catch (e: Exception) {
        null
    }

    private class Response(val code: Int, val body: String, val location: String?)

    private fun get(url: String): Response {
        val c = URL(url).openConnection() as HttpURLConnection
        val offer = if (c is HttpsURLConnection) Certs.prepare(c) else null
        try {
            c.connectTimeout = 4000
            c.readTimeout = 6000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "SlimDashSatellite")
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
            val body = stream?.use { it.readBytes().toString(Charsets.UTF_8).take(200_000) } ?: ""
            return Response(code, body, c.getHeaderField("Location"))
        } catch (e: IOException) {
            val certificate = offer?.refused ?: throw e // not about the certificate
            throw Certs.Untrusted(offer.server, certificate)
        } finally {
            c.disconnect()
        }
    }
}
