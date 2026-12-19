package com.slimdash.satellite

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.slimdash.satellite.esphome.EntityCategory
import com.slimdash.satellite.esphome.EspHomeServer
import com.slimdash.satellite.esphome.LogLevel
import com.slimdash.satellite.esphome.SelectEntity
import com.slimdash.satellite.esphome.SwitchEntity
import com.slimdash.satellite.esphome.UpdateEntity
import com.slimdash.satellite.esphome.UpdateState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest

/**
 * New versions of the app on GitHub: looked for once a day, announced in Home Assistant and in the local menu.
 * Nothing is fetched or installed by itself: the user asks for the download, then installs it on the device.
 */
@SuppressLint("StaticFieldLeak") // the application context
object Updates {
    const val APK_TYPE = "application/vnd.android.package-archive"
    private const val FIRST_CHECK_MS = 60_000L
    private const val CHECK_MS = 24 * 3600_000L
    private const val RETRY_MS = 3 * 3600_000L
    private const val STABLE = "Stable"
    private const val DEV = "Dev"
    private const val MAX_SIZE = 100L * 1024 * 1024

    /** A published version; [sha256] as GitHub gives it, empty if it does not. */
    class Release(val version: String, val notes: String, val page: String, val apk: String, val size: Long, val sha256: String)

    private lateinit var context: Context
    private lateinit var settings: Settings
    private lateinit var prefs: SharedPreferences
    private var log: (LogLevel, String) -> Unit = { _, _ -> }
    private var handler: Handler? = null
    private var current = "0"

    /** Newer than the installed version, or null. */
    @Volatile var available: Release? = null
        private set
    /** From 0 to 1 while downloading. */
    @Volatile var progress: Float? = null
        private set
    /** Called on the main thread when something changes (local menu). */
    @Volatile var onChange: (() -> Unit)? = null

    private val entity = UpdateEntity(
        entityMeta("app_update", R.string.ha_app_update, icon = "mdi:cellphone-arrow-down", category = EntityCategory.CONFIG),
        onInstall = { download(tell = true) },
        onCheck = { check() },
    )
    private val auto = SwitchEntity(
        entityMeta("check_updates", R.string.ha_check_updates, icon = "mdi:update", category = EntityCategory.CONFIG)
    ) { on -> setAuto(on) }
    private val channel = SelectEntity(
        entityMeta("update_channel", R.string.ha_update_channel, icon = "mdi:source-branch", category = EntityCategory.CONFIG),
        listOf(STABLE, DEV)
    ) { v -> setDev(v == DEV) }

    fun addTo(server: EspHomeServer) {
        server.addEntity(entity)
        server.addEntity(auto)
        server.addEntity(channel)
    }

    fun start(context: Context, settings: Settings, log: (LogLevel, String) -> Unit) {
        this.context = context.applicationContext
        this.settings = settings
        this.log = log
        prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
        current = BuildConfigCompat.versionName(context)
        available = load()
        handler = Handler(HandlerThread("updates").apply { start() }.looper)
        handler?.post {
            if (available == null) folder().listFiles()?.forEach { it.delete() } // installed since
            publish()
        }
        schedule(FIRST_CHECK_MS)
    }

    fun stop() {
        handler?.removeCallbacksAndMessages(null)
        handler?.looper?.quit()
        handler = null
        progress = null
    }

    fun setAuto(on: Boolean) {
        settings.checkUpdates = on
        schedule(if (on) 0 else CHECK_MS)
        handler?.post { publish() }
    }

    /** Chooses between the stable versions and the test ones, and looks at once. */
    fun setDev(on: Boolean) {
        settings.devUpdates = on
        handler?.post {
            if (!on && available?.version?.contains('-') == true) { // no longer proposed, even without network
                available = null
                save(null)
            }
            publish()
        }
        check()
    }

    // ---- Looking for a version ----

    private val periodic = Runnable { schedule(if (look() == null) CHECK_MS else RETRY_MS) }

    private fun schedule(delayMs: Long) {
        handler?.removeCallbacks(periodic)
        if (settings.checkUpdates) handler?.postDelayed(periodic, delayMs)
    }

    /** Looks now; [done] is called on the main thread with the error, or null. */
    fun check(done: (String?) -> Unit = {}) {
        handler?.post {
            val error = look()
            SatelliteBus.onMain { done(error) }
        }
    }

    private fun look(): String? = try {
        val dev = settings.devUpdates
        // "latest" leaves out the test versions, published as pre-releases.
        val path = if (dev) "releases?per_page=30" else "releases/latest"
        val found = GitHub(context).get("https://api.github.com/repos/${context.getString(R.string.update_repo)}/$path").use { r ->
            when (r.code) {
                200 -> r.body.readBytes().toString(Charsets.UTF_8).let { text ->
                    if (dev) newest(JSONArray(text)) else parse(JSONObject(text))
                }
                404 -> null // nothing published
                else -> throw IOException("HTTP ${r.code}")
            }
        }
        val newer = found?.takeIf { isNewer(it.version, current) }
        if (newer != null && newer.version != available?.version) log(LogLevel.INFO, "Version ${newer.version} is available")
        available = newer
        save(newer)
        publish()
        null
    } catch (e: Throwable) {
        log(LogLevel.WARN, "Cannot look for updates: $e")
        e.message ?: e.javaClass.simpleName
    }

    private fun parse(o: JSONObject): Release? {
        val assets = o.getJSONArray("assets")
        val apk = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.getString("name").endsWith(".apk") } ?: return null
        return Release(
            o.getString("tag_name").removePrefix("v"),
            if (o.isNull("body")) "" else o.optString("body"),
            o.optString("html_url"), apk.getString("browser_download_url"), apk.getLong("size"),
            (if (apk.isNull("digest")) "" else apk.optString("digest")).removePrefix("sha256:").takeIf { it.length == 64 } ?: "",
        )
    }

    private fun newest(list: JSONArray): Release? {
        var best: Release? = null
        for (i in 0 until list.length()) {
            val r = parse(list.getJSONObject(i)) ?: continue
            if (best == null || isNewer(r.version, best.version)) best = r
        }
        return best
    }

    /** 0.6.0 < 0.6.1-dev1 < 0.6.1-dev2 < 0.6.1 < 0.10.0 */
    fun isNewer(a: String, b: String): Boolean {
        // A version without suffix comes after all its test versions.
        fun numbers(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        fun test(v: String) = if ('-' in v) v.substringAfter('-').filter { it.isDigit() }.toIntOrNull() ?: 0 else Int.MAX_VALUE
        val x = numbers(a)
        val y = numbers(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d > 0
        }
        return test(a) > test(b)
    }

    // The last known version, so that a restart does not forget it.
    private fun save(r: Release?) {
        val text = r?.let {
            JSONObject().put("version", it.version).put("notes", it.notes).put("page", it.page)
                .put("apk", it.apk).put("size", it.size).put("sha256", it.sha256).toString()
        }
        prefs.edit().putString("release", text).apply()
    }

    private fun load(): Release? = try {
        prefs.getString("release", null)?.let { JSONObject(it) }?.let {
            Release(it.getString("version"), it.getString("notes"), it.getString("page"), it.getString("apk"), it.getLong("size"), it.getString("sha256"))
        }?.takeIf { isNewer(it.version, current) }
    } catch (e: Exception) { null }

    private fun publish() {
        val r = available
        auto.publish(settings.checkUpdates)
        channel.publish(if (settings.devUpdates) DEV else STABLE)
        entity.publish(UpdateState(
            current, r?.version ?: current, "SlimDash Satellite",
            // Shown by Home Assistant as the release notes.
            if (r == null) "" else Lang.wrap(context).getString(R.string.update_summary) + "\n\n" + r.notes.take(3000),
            r?.page ?: "", progress,
        ))
        SatelliteBus.onMain { onChange?.invoke() }
    }

    // ---- Download ----

    private fun folder() = File(context.getExternalFilesDir(null) ?: context.filesDir, "updates").apply { mkdirs() }

    private fun file(r: Release) = File(folder(), "SlimDashSatellite-${r.version.filter { it.isLetterOrDigit() || it in ".-" }}.apk")

    /** The downloaded version, ready to install, or null. */
    fun ready(): File? = available?.let { r -> file(r).takeIf { it.length() == r.size } }

    /** [tell]: asked from Home Assistant, the device then shows how to install. Errors are logged and given to [done]. */
    fun download(tell: Boolean = false, done: (String?) -> Unit = {}) {
        handler?.post {
            val error = try {
                val r = available ?: throw IOException("no new version")
                if (ready() == null) fetch(r)
                if (tell) {
                    val c = Lang.wrap(context)
                    SatelliteBus.onMain {
                        OnScreenMessage.show(c.getString(R.string.update_ready_title, r.version), c.getString(R.string.update_ready_text), 0)
                    }
                }
                null
            } catch (e: Throwable) {
                log(LogLevel.ERROR, "Update not downloaded: $e")
                e.message ?: e.javaClass.simpleName
            }
            progress = null
            publish()
            SatelliteBus.onMain { done(error) }
        }
    }

    private fun fetch(r: Release) {
        if (r.size !in 1..MAX_SIZE) throw IOException("unexpected size")
        progress = 0f
        publish()
        folder().listFiles()?.forEach { it.delete() }
        val part = File(folder(), "download.part")
        val sha = MessageDigest.getInstance("SHA-256")
        GitHub(context).get(r.apk).use { response ->
            if (response.code != 200) throw IOException("HTTP ${response.code}")
            part.outputStream().use { out ->
                val buffer = ByteArray(32 * 1024)
                var total = 0L
                while (total < r.size) {
                    val n = response.body.read(buffer, 0, minOf(buffer.size.toLong(), r.size - total).toInt())
                    if (n < 0) throw IOException("download cut")
                    out.write(buffer, 0, n)
                    sha.update(buffer, 0, n)
                    total += n
                    val p = (total * 20 / r.size) / 20f // by 5 %
                    if (p != progress) { progress = p; publish() }
                }
            }
        }
        val sum = sha.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val info = context.packageManager.getPackageArchiveInfo(part.path, 0)
        // Android itself also refuses an update that is not signed with the key of the installed app.
        if ((r.sha256.isNotEmpty() && sum != r.sha256) || info?.packageName != context.packageName) {
            part.delete()
            throw IOException("damaged file")
        }
        if (!part.renameTo(file(r))) throw IOException("cannot write the file")
        log(LogLevel.INFO, "Version ${r.version} downloaded: install it from the local menu")
    }

    // ---- Installation, by the user ----

    /** Opens Android's installer, or first the setting that allows it. */
    fun install(activity: Activity) {
        val apk = ready() ?: return
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            android.widget.Toast.makeText(activity, R.string.update_allow, android.widget.Toast.LENGTH_LONG).show()
            Ui.open(activity, Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + activity.packageName)))
            return
        }
        val uri = if (Build.VERSION.SDK_INT >= 24) Uri.parse("content://${activity.packageName}.updates/${apk.name}") else Uri.fromFile(apk)
        Ui.open(activity, Intent(Intent.ACTION_VIEW).setDataAndType(uri, APK_TYPE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    /** The downloaded APK, for Android's installer only (Android 7 and later refuse a file address). */
    class ApkProvider : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = APK_TYPE

        private fun apk(uri: Uri): File {
            val dir = File(context!!.getExternalFilesDir(null) ?: context!!.filesDir, "updates")
            return File(dir, uri.lastPathSegment ?: "").takeIf { it.parentFile == dir && it.name.endsWith(".apk") && it.isFile }
                ?: throw FileNotFoundException(uri.toString())
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(apk(uri), ParcelFileDescriptor.MODE_READ_ONLY)

        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor {
            val f = apk(uri)
            val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            return MatrixCursor(columns).apply {
                addRow(columns.map { when (it) { OpenableColumns.DISPLAY_NAME -> f.name; OpenableColumns.SIZE -> f.length(); else -> null } })
            }
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }
}
