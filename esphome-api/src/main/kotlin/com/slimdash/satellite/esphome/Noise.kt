package com.slimdash.satellite.esphome

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.math.ec.rfc7748.X25519
import java.security.SecureRandom

/**
 * Responder side of Noise_NNpsk0_25519_ChaChaPoly_SHA256, the handshake used by the ESPHome API.
 * Written from the Noise specification (revision 34): -> psk, e  /  <- e, ee.
 */
class NoiseResponder(psk: ByteArray, private val random: SecureRandom = SecureRandom()) {
    private var ck: ByteArray
    private var h: ByteArray
    private var k: ByteArray? = null
    private var n = 0L

    init {
        require(psk.size == 32) { "The encryption key must be 32 bytes" }
        val name = "Noise_NNpsk0_25519_ChaChaPoly_SHA256".toByteArray(Charsets.US_ASCII)
        h = sha256(name) // the name is longer than 32 bytes
        ck = h.copyOf()
        mixHash("NoiseAPIInit\u0000\u0000".toByteArray(Charsets.US_ASCII)) // prologue
        mixKeyAndHash(psk) // token psk (both sides, before the first message)
    }

    /** Reads the initiator message (e + encrypted empty payload). Throws on a wrong key. */
    private lateinit var remoteEphemeral: ByteArray

    fun readMessage1(message: ByteArray) {
        if (message.size < 32 + 16) throw HandshakeException("Handshake message too short")
        remoteEphemeral = message.copyOfRange(0, 32)
        mixHash(remoteEphemeral)
        mixKey(remoteEphemeral) // psk mode: e also mixes the key
        decryptAndHash(message.copyOfRange(32, message.size))
    }

    /** Writes the responder message (e, ee + encrypted empty payload) and returns the transport ciphers. */
    fun writeMessage2(): Pair<ByteArray, TransportCiphers> {
        val priv = ByteArray(X25519.SCALAR_SIZE).also { random.nextBytes(it) }
        val pub = ByteArray(X25519.POINT_SIZE)
        X25519.scalarMultBase(priv, 0, pub, 0)
        mixHash(pub)
        mixKey(pub)
        val shared = ByteArray(X25519.POINT_SIZE)
        if (!X25519.calculateAgreement(priv, 0, remoteEphemeral, 0, shared, 0)) {
            throw HandshakeException("Invalid ephemeral key")
        }
        mixKey(shared)
        val tag = encryptAndHash(ByteArray(0))
        val (k1, k2) = hkdf(ck, ByteArray(0), 2)
        // k1: initiator -> responder (we decrypt), k2: responder -> initiator (we encrypt)
        return Pair(pub + tag, TransportCiphers(CipherState(k1), CipherState(k2)))
    }

    private fun mixHash(data: ByteArray) { h = sha256(h + data) }

    private fun mixKey(ikm: ByteArray) {
        val out = hkdf(ck, ikm, 2)
        ck = out[0]; k = out[1]; n = 0
    }

    private fun mixKeyAndHash(ikm: ByteArray) {
        val out = hkdf(ck, ikm, 3)
        ck = out[0]; mixHash(out[1]); k = out[2]; n = 0
    }

    private fun encryptAndHash(plain: ByteArray): ByteArray {
        val ct = aead(true, k!!, n++, h, plain)
        mixHash(ct)
        return ct
    }

    private fun decryptAndHash(cipher: ByteArray): ByteArray {
        val pt = try {
            aead(false, k!!, n++, h, cipher)
        } catch (e: Exception) {
            throw HandshakeException("Handshake MAC failure")
        }
        mixHash(cipher)
        return pt
    }

    companion object {
        fun sha256(data: ByteArray): ByteArray {
            val d = SHA256Digest(); d.update(data, 0, data.size)
            return ByteArray(32).also { d.doFinal(it, 0) }
        }

        private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
            val m = HMac(SHA256Digest()); m.init(KeyParameter(key)); m.update(data, 0, data.size)
            return ByteArray(32).also { m.doFinal(it, 0) }
        }

        fun hkdf(chainingKey: ByteArray, ikm: ByteArray, outputs: Int): List<ByteArray> {
            val temp = hmac(chainingKey, ikm)
            val result = ArrayList<ByteArray>()
            var prev = ByteArray(0)
            for (i in 1..outputs) {
                prev = hmac(temp, prev + byteArrayOf(i.toByte()))
                result.add(prev)
            }
            return result
        }

        fun aead(encrypt: Boolean, key: ByteArray, nonce: Long, ad: ByteArray, input: ByteArray): ByteArray {
            val iv = ByteArray(12)
            for (i in 0 until 8) iv[4 + i] = ((nonce ushr (8 * i)) and 0xFF).toByte() // 32 zero bits + 64-bit LE
            val c = ChaCha20Poly1305()
            c.init(encrypt, AEADParameters(KeyParameter(key), 128, iv, ad))
            val out = ByteArray(c.getOutputSize(input.size))
            var len = c.processBytes(input, 0, input.size, out, 0)
            len += c.doFinal(out, len)
            return if (len == out.size) out else out.copyOf(len)
        }
    }
}

class CipherState(private val key: ByteArray) {
    private var nonce = 0L
    fun encrypt(plain: ByteArray): ByteArray = NoiseResponder.aead(true, key, nonce++, ByteArray(0), plain)
    fun decrypt(cipher: ByteArray): ByteArray = NoiseResponder.aead(false, key, nonce++, ByteArray(0), cipher)
}

class TransportCiphers(val decrypt: CipherState, val encrypt: CipherState)

class HandshakeException(message: String) : Exception(message)
