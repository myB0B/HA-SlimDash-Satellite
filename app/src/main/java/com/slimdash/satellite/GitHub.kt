package com.slimdash.satellite

import android.content.Context
import android.os.Build
import org.bouncycastle.tls.AlertDescription
import org.bouncycastle.tls.CertificateRequest
import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.DefaultTlsClient
import org.bouncycastle.tls.NameType
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.ServerName
import org.bouncycastle.tls.TlsAuthentication
import org.bouncycastle.tls.TlsClientProtocol
import org.bouncycastle.tls.TlsCredentials
import org.bouncycastle.tls.TlsFatalAlert
import org.bouncycastle.tls.TlsServerCertificate
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Vector
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * HTTPS requests to GitHub, for the updates of the app. Blocking: never on the main thread.
 *
 * Old devices lack the authorities GitHub uses: they come with the app, for these requests only. Android 4.4 also
 * lacks every cipher GitHub still accepts (AES-GCM came with Android 5): there, the connection is made by Bouncy
 * Castle, with the same checks of the certificate and of the host name.
 */
class GitHub(private val context: Context) {
    class Response(val code: Int, val length: Long, val location: String?, val body: InputStream, private val owner: Closeable) : Closeable {
        override fun close() = try { owner.close() } catch (_: Exception) {}
    }

    /** Follows the redirections, to GitHub's own servers only. */
    fun get(address: String): Response {
        var url = URL(address)
        repeat(5) {
            if (url.protocol != "https" || !isGitHub(url.host)) throw IOException("unexpected address: ${url.host}")
            val r = if (Build.VERSION.SDK_INT >= 21) request(url) else requestOld(url)
            if (r.code !in 300..399 || r.location == null) return r
            r.close()
            url = URL(url, r.location)
        }
        throw IOException("too many redirections")
    }

    private fun isGitHub(host: String) = host == "github.com" || host.endsWith(".github.com") || host.endsWith(".githubusercontent.com")

    private fun request(url: URL): Response {
        val c = url.openConnection() as HttpsURLConnection
        c.sslSocketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory
        c.connectTimeout = TIMEOUT_MS
        c.readTimeout = TIMEOUT_MS
        c.instanceFollowRedirects = false
        c.setRequestProperty("User-Agent", AGENT)
        c.setRequestProperty("Accept-Encoding", "identity")
        val code = c.responseCode
        val body = (if (code >= 400) c.errorStream else c.inputStream) ?: ByteArrayInputStream(ByteArray(0))
        return Response(code, c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1, c.getHeaderField("Location"), body, Closeable { c.disconnect() })
    }

    // ---- Android 4.4 ----

    private fun requestOld(url: URL): Response {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(url.host, 443), TIMEOUT_MS)
            socket.soTimeout = TIMEOUT_MS
            val tls = TlsClientProtocol(socket.getInputStream(), socket.getOutputStream())
            tls.connect(Client(url.host))
            // HTTP/1.0: the answer then comes whole, not in chunks.
            tls.outputStream.write(("GET ${url.file} HTTP/1.0\r\nHost: ${url.host}\r\nUser-Agent: $AGENT\r\n" +
                "Accept: */*\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
            tls.outputStream.flush()
            val input = tls.inputStream.buffered(16 * 1024)
            val code = line(input).split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("no HTTP answer")
            val headers = HashMap<String, String>()
            while (true) {
                val l = line(input)
                if (l.isEmpty()) break
                headers[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim()
            }
            if (headers["transfer-encoding"]?.lowercase() == "chunked") throw IOException("chunked answer")
            return Response(code, headers["content-length"]?.toLongOrNull() ?: -1, headers["location"], input, socket)
        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) {}
            throw e
        }
    }

    private fun line(s: InputStream): String {
        val b = StringBuilder()
        while (true) {
            val c = s.read()
            if (c < 0 || c == '\n'.code) return b.toString().trimEnd('\r')
            b.append(c.toChar())
            if (b.length > 16 * 1024) throw IOException("header too long")
        }
    }

    private inner class Client(private val host: String) : DefaultTlsClient(BcTlsCrypto(SecureRandom())) {
        override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv12.only()
        override fun getSupportedCipherSuites() = intArrayOf(
            CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256, CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
            CipherSuite.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256, CipherSuite.TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256,
        )
        override fun getSNIServerNames(): Vector<*> =
            Vector<ServerName>().apply { add(ServerName(NameType.host_name, host.toByteArray(Charsets.US_ASCII))) }

        override fun getAuthentication() = object : TlsAuthentication {
            override fun notifyServerCertificate(server: TlsServerCertificate) {
                try {
                    val factory = CertificateFactory.getInstance("X.509")
                    val chain = server.certificate.certificateList.map {
                        factory.generateCertificate(ByteArrayInputStream(it.encoded)) as X509Certificate
                    }.toTypedArray()
                    if (chain.isEmpty()) throw CertificateException("no certificate")
                    trust.checkServerTrusted(chain, "ECDHE_" + chain[0].publicKey.algorithm.replace(Regex("^EC$"), "ECDSA"))
                    if (!names(chain[0]).any { matches(host, it) }) throw CertificateException("certificate of another server")
                } catch (e: Exception) {
                    throw TlsFatalAlert(AlertDescription.bad_certificate, e)
                }
            }
            override fun getClientCredentials(request: CertificateRequest?): TlsCredentials? = null
        }
    }

    private fun names(c: X509Certificate): List<String> =
        c.subjectAlternativeNames.orEmpty().filter { it[0] == 2 }.map { (it[1] as String).lowercase() }

    /** "*.github.com" stands for one label only. */
    private fun matches(host: String, name: String) = host.lowercase() == name ||
        (name.startsWith("*.") && host.contains('.') && host.lowercase().substringAfter('.') == name.substring(2))

    // ---- Trust ----

    /** Android's authorities, then the ones of GitHub that come with the app. */
    private val trust = object : X509TrustManager {
        private val system = manager(null)
        private val bundled = manager(KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            val roots = context.resources.openRawResource(R.raw.github_roots)
                .use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
            roots.forEachIndexed { i, c -> setCertificateEntry("root$i", c) }
        })

        private fun manager(store: KeyStore?) = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(store) }.trustManagers.filterIsInstance<X509TrustManager>().first()

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) =
            try { system.checkServerTrusted(chain, authType) } catch (e: CertificateException) { bundled.checkServerTrusted(chain, authType) }
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException("not a server")
        override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers + bundled.acceptedIssuers
    }

    private companion object {
        const val TIMEOUT_MS = 20_000
        const val AGENT = "SlimDashSatellite" // GitHub wants one; it says nothing about the device
    }
}
