package com.slimdash.satellite

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Build
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Certificates that Android does not recognise (self-signed, private authority, old Android) and that the user
 * accepted on the device. Each server ("host:port") has one accepted certificate, known by its SHA-256
 * fingerprint: another certificate on the same server is refused until the user accepts it too.
 */
object Certs {
    @Volatile private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) prefs = context.applicationContext.getSharedPreferences("certificates", Context.MODE_PRIVATE)
    }

    /** "host:port" of an https address; null for anything else. */
    fun server(address: String): String? {
        val u = Uri.parse(address)
        val host = u.host
        if (u.scheme?.lowercase() != "https" || host.isNullOrEmpty()) return null
        return "${host.lowercase()}:${if (u.port > 0) u.port else 443}"
    }

    fun accepted(server: String): String? = prefs?.getString(server, null)

    fun accept(server: String, certificate: X509Certificate) {
        prefs?.edit()?.putString(server, fingerprint(certificate))?.apply()
        refused.remove(server)
    }

    fun forget(server: String) { prefs?.edit()?.remove(server)?.apply() }

    private fun isAccepted(server: String, certificate: X509Certificate) = accepted(server) == fingerprint(certificate)

    fun fingerprint(certificate: X509Certificate): String = MessageDigest.getInstance("SHA-256")
        .digest(certificate.encoded).joinToString(":") { "%02X".format(it.toInt() and 0xFF) }

    // ---- WebView ----

    /** True when the page may load although the WebView refuses its certificate. */
    fun isAccepted(error: SslError): Boolean {
        val server = server(error.url ?: return false) ?: return false
        val certificate = x509(error.certificate ?: return false) ?: return false
        if (isAccepted(server, certificate)) return true
        refused[server] = certificate
        return false
    }

    /**
     * Certificates the WebView refused since the last load, kept for the menu: on Android 4.4 the WebView can talk
     * to servers that HttpsURLConnection cannot (it lacks their ciphers), so the certificate is not read again.
     */
    private val refused = java.util.concurrent.ConcurrentHashMap<String, X509Certificate>()

    fun refused(server: String): X509Certificate? = refused[server]
    fun clearRefused() = refused.clear()

    private fun x509(c: SslCertificate): X509Certificate? {
        if (Build.VERSION.SDK_INT >= 29) return c.x509Certificate
        // Older versions only give the certificate through its saved state.
        val der = SslCertificate.saveState(c)?.getByteArray("x509-certificate") ?: return null
        return try {
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        } catch (e: CertificateException) { null }
    }

    // ---- HttpsURLConnection ----

    /** Android refuses this certificate, and the user did not accept it. */
    class Untrusted(val server: String, val certificate: X509Certificate) : Exception("untrusted certificate")

    /**
     * The certificate refused during a connection, for [Untrusted]. The exception does not tell: after a refusal,
     * Android 4.4 tries again with SSL 3, and reports that second failure ("connection closed by peer").
     */
    class Offer(val server: String) {
        @Volatile var refused: X509Certificate? = null
    }

    /** Makes [c] accept what Android accepts, plus the certificate accepted for this server. */
    @SuppressLint("CustomX509TrustManager") // checks with Android's own first, then one exact certificate
    fun prepare(c: HttpsURLConnection): Offer {
        val offer = Offer(server(c.url.toString()) ?: "")
        val trust = object : X509TrustManager {
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (isAccepted(offer.server, chain[0])) return
                try {
                    system.checkServerTrusted(chain, authType)
                } catch (e: CertificateException) {
                    offer.refused = chain[0]
                    throw e
                }
            }

            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                system.checkClientTrusted(chain, authType)

            override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        c.sslSocketFactory = if (Build.VERSION.SDK_INT < 21) Tls12(ssl.socketFactory) else ssl.socketFactory
        // The accepted certificate may carry another name (an IP address, for example).
        c.setHostnameVerifier { host, session ->
            val certificate = session.peerCertificates.firstOrNull() as? X509Certificate
            val ok = HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session) ||
                (certificate != null && isAccepted(offer.server, certificate))
            if (!ok) offer.refused = certificate
            ok
        }
        return offer
    }

    private val system: X509TrustManager by lazy {
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(null as KeyStore?) }.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    /** Android 4.4 knows TLS 1.2 but does not offer it by default, and many servers want nothing older. */
    private class Tls12(private val f: SSLSocketFactory) : SSLSocketFactory() {
        private fun on(s: Socket) = s.apply {
            (this as? SSLSocket)?.let { it.enabledProtocols = arrayOf("TLSv1", "TLSv1.1", "TLSv1.2") }
        }
        override fun getDefaultCipherSuites(): Array<String> = f.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = f.supportedCipherSuites
        override fun createSocket() = on(f.createSocket())
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean) = on(f.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String, port: Int) = on(f.createSocket(host, port))
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) =
            on(f.createSocket(host, port, local, localPort))
        override fun createSocket(host: InetAddress, port: Int) = on(f.createSocket(host, port))
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) =
            on(f.createSocket(host, port, local, localPort))
    }

    // ---- Dialog ----

    /** Shows the certificate and its fingerprint; [onAccepted] after the user accepts it. */
    fun ask(activity: Activity, server: String, certificate: X509Certificate, onAccepted: () -> Unit) {
        val date = android.text.format.DateFormat.getMediumDateFormat(activity)
        val known = accepted(server)
        val text = activity.getString(R.string.cert_details, server, certificate.subjectDN.name,
            certificate.issuerDN.name, date.format(certificate.notAfter), fingerprint(certificate))
        AlertDialog.Builder(activity)
            .setTitle(if (known != null && known != fingerprint(certificate)) R.string.cert_changed_title else R.string.cert_title)
            .setMessage(text)
            .setPositiveButton(R.string.cert_accept) { _, _ ->
                accept(server, certificate)
                onAccepted()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
