package com.slimdash.satellite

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
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.Principal
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Vector
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSessionContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * HTTPS of Android 4.4, made by Bouncy Castle: Android's own knows neither AES-GCM nor TLS 1.3, and strict servers
 * accept nothing else. Servers with TLS 1.0 to 1.2 and older ciphers go on working. [trust] checks the certificate;
 * the host name is checked by the connection that uses the socket, as with Android's own.
 */
class ModernTls(private val trust: X509TrustManager) : SSLSocketFactory() {
    /** Why the first try failed: Android 4.4 then tries again with SSL 3 only, which is refused here. */
    @Volatile private var failure: IOException? = null

    override fun getDefaultCipherSuites() = emptyArray<String>()
    override fun getSupportedCipherSuites() = emptyArray<String>()
    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket = Tls(s, host, autoClose)
    override fun createSocket(host: String, port: Int): Socket = Tls(Socket(host, port), host, true)
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        Tls(Socket(host, port, local, localPort), host, true)
    override fun createSocket(host: InetAddress, port: Int): Socket = Tls(Socket(host, port), host.hostAddress ?: "", true)
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        Tls(Socket(host, port, local, localPort), host.hostAddress ?: "", true)

    private inner class Tls(private val raw: Socket, private val host: String, private val autoClose: Boolean) : SSLSocket() {
        private var protocol: TlsClientProtocol? = null
        private var chain = emptyArray<X509Certificate>()
        private var onlySsl3 = false
        private val session = Session()

        @Synchronized override fun startHandshake() {
            if (protocol != null) return
            if (onlySsl3) throw failure ?: SSLException("SSL 3 is not supported")
            val p = TlsClientProtocol(raw.getInputStream(), raw.getOutputStream())
            try {
                p.connect(Client())
                protocol = p
            } catch (e: IOException) {
                val refused = generateSequence<Throwable>(e) { it.cause }.firstOrNull { it is CertificateException }
                throw (if (refused != null) SSLHandshakeException(refused.toString()).apply { initCause(refused) } else e)
                    .also { failure = it }
            }
        }

        private fun tls(): TlsClientProtocol { startHandshake(); return protocol!! }

        override fun getInputStream(): InputStream = tls().inputStream
        override fun getOutputStream(): OutputStream = tls().outputStream
        override fun getSession(): SSLSession {
            try { startHandshake() } catch (_: IOException) {} // as Android does: a session without certificate
            return session
        }

        override fun close() {
            try { protocol?.close() } catch (_: IOException) {} finally { if (autoClose) raw.close() }
        }

        override fun setEnabledProtocols(protocols: Array<String>) { onlySsl3 = protocols.all { it == "SSLv3" } }
        override fun getEnabledProtocols() = supportedProtocols
        override fun getSupportedProtocols() = arrayOf("TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3")
        override fun getSupportedCipherSuites() = emptyArray<String>()
        override fun getEnabledCipherSuites() = emptyArray<String>()
        override fun setEnabledCipherSuites(suites: Array<String>) {}
        override fun addHandshakeCompletedListener(l: HandshakeCompletedListener) {}
        override fun removeHandshakeCompletedListener(l: HandshakeCompletedListener) {}
        override fun setUseClientMode(mode: Boolean) {}
        override fun getUseClientMode() = true
        override fun setNeedClientAuth(need: Boolean) {}
        override fun getNeedClientAuth() = false
        override fun setWantClientAuth(want: Boolean) {}
        override fun getWantClientAuth() = false
        override fun setEnableSessionCreation(flag: Boolean) {}
        override fun getEnableSessionCreation() = true

        // The connection itself is the one of the socket below.
        override fun setSoTimeout(timeout: Int) { raw.soTimeout = timeout }
        override fun getSoTimeout() = raw.soTimeout
        override fun setTcpNoDelay(on: Boolean) { raw.tcpNoDelay = on }
        override fun getTcpNoDelay() = raw.tcpNoDelay
        override fun getInetAddress(): InetAddress? = raw.inetAddress
        override fun getLocalAddress(): InetAddress = raw.localAddress
        override fun getPort() = raw.port
        override fun getLocalPort() = raw.localPort
        override fun isConnected() = raw.isConnected
        override fun isBound() = raw.isBound
        override fun isClosed() = raw.isClosed
        override fun isInputShutdown() = raw.isInputShutdown
        override fun isOutputShutdown() = raw.isOutputShutdown
        override fun shutdownInput() = throw UnsupportedOperationException()
        override fun shutdownOutput() = throw UnsupportedOperationException()

        private inner class Client : DefaultTlsClient(BcTlsCrypto(SecureRandom())) {
            override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv13.downTo(ProtocolVersion.TLSv10)
            override fun getSupportedCipherSuites() = SUITES
            override fun getSNIServerNames(): Vector<*>? = // names only: an IP address is not allowed there
                if (host.contains(':') || host.matches(Regex("[0-9.]+"))) null
                else Vector<ServerName>().apply { add(ServerName(NameType.host_name, host.toByteArray(Charsets.US_ASCII))) }

            override fun getAuthentication() = object : TlsAuthentication {
                override fun notifyServerCertificate(server: TlsServerCertificate) {
                    try {
                        val factory = CertificateFactory.getInstance("X.509")
                        val received = server.certificate.certificateList.map {
                            factory.generateCertificate(ByteArrayInputStream(it.encoded)) as X509Certificate
                        }.toTypedArray()
                        if (received.isEmpty()) throw CertificateException("no certificate")
                        val key = received[0].publicKey.algorithm
                        trust.checkServerTrusted(received, "ECDHE_" + if (key == "EC") "ECDSA" else key)
                        chain = received
                    } catch (e: Exception) {
                        throw TlsFatalAlert(AlertDescription.bad_certificate, e)
                    }
                }
                override fun getClientCredentials(request: CertificateRequest?): TlsCredentials? = null
            }
        }

        /** What the check of the host name needs: the certificates of the server. */
        private inner class Session : SSLSession {
            private val created = System.currentTimeMillis()
            override fun getPeerCertificates(): Array<Certificate> =
                if (chain.isEmpty()) throw SSLPeerUnverifiedException("no certificate") else Array(chain.size) { chain[it] }
            override fun getPeerPrincipal(): Principal = (peerCertificates[0] as X509Certificate).subjectX500Principal
            @Deprecated("Deprecated in Java")
            override fun getPeerCertificateChain() = throw SSLPeerUnverifiedException("not supported")
            override fun getLocalCertificates(): Array<Certificate>? = null
            override fun getLocalPrincipal(): Principal? = null
            override fun getPeerHost() = host
            override fun getPeerPort() = raw.port
            override fun getCipherSuite() = "TLS"
            override fun getProtocol() = "TLS"
            override fun getId() = ByteArray(0)
            override fun getSessionContext(): SSLSessionContext? = null
            override fun getCreationTime() = created
            override fun getLastAccessedTime() = created
            override fun invalidate() {}
            override fun isValid() = chain.isNotEmpty()
            override fun putValue(name: String, value: Any) {}
            override fun getValue(name: String): Any? = null
            override fun removeValue(name: String) {}
            override fun getValueNames() = emptyArray<String>()
            override fun getPacketBufferSize() = 18 * 1024
            override fun getApplicationBufferSize() = 16 * 1024
        }
    }

    private companion object {
        /** The recent ones first, then the ones Android 4.4 already used, for old servers. */
        val SUITES = intArrayOf(
            CipherSuite.TLS_AES_128_GCM_SHA256, CipherSuite.TLS_CHACHA20_POLY1305_SHA256, CipherSuite.TLS_AES_256_GCM_SHA384,
            CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256, CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
            CipherSuite.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256, CipherSuite.TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256,
            CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384, CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
            CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256, CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256,
            CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA384, CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA384,
            CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA, CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA,
            CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA, CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA,
            CipherSuite.TLS_DHE_RSA_WITH_AES_128_GCM_SHA256, CipherSuite.TLS_DHE_RSA_WITH_AES_128_CBC_SHA,
            CipherSuite.TLS_DHE_RSA_WITH_AES_256_CBC_SHA,
            CipherSuite.TLS_RSA_WITH_AES_128_GCM_SHA256, CipherSuite.TLS_RSA_WITH_AES_128_CBC_SHA,
            CipherSuite.TLS_RSA_WITH_AES_256_CBC_SHA,
        )
    }
}
