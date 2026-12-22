package dev.rupom.lanremote.host

import android.annotation.SuppressLint
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/**
 * The small part of the ADB protocol needed to run one shell command on this phone itself
 * (packages/modules/adb/protocol.txt). It only ever connects to 127.0.0.1.
 */
internal class Adb private constructor(private var socket: Socket) : Closeable {
    private var input = DataInputStream(socket.getInputStream())
    private class Packet(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    private fun send(command: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)) {
        val packet = ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        packet.putInt(command).putInt(arg0).putInt(arg1).putInt(data.size)
            .putInt(data.sumOf { it.toInt() and 255 }).putInt(command.inv()).put(data)
        socket.getOutputStream().apply { write(packet.array()); flush() }
    }
    private fun receive(): Packet {
        val head = ByteArray(24).also(input::readFully)
        val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        val command = b.getInt()
        val arg0 = b.getInt()
        val arg1 = b.getInt()
        val size = b.getInt()
        if (size !in 0..MAX_DATA) throw IOException("Bad ADB packet")
        return Packet(command, arg0, arg1, ByteArray(size).also(input::readFully))
    }

    /** With [tls], as on the port of Wireless debugging, the key is only ever used inside TLS. Signing a token there
     *  would let another app on this phone pass one on from the real service and sign in as LanRemote. */
    private fun handshake(patience: Int, tls: Boolean) {
        send(CNXN, 0x01000001, MAX_DATA, "host::\u0000".toByteArray())
        var signed = false
        while (true) {
            val packet = receive()
            when (packet.command) {
                CNXN -> return
                STLS -> {
                    send(STLS, 0x01000000, 0)
                    val secure = Key.context().socketFactory.createSocket(socket, "127.0.0.1", socket.port, true) as SSLSocket
                    secure.enabledProtocols = arrayOf("TLSv1.3")
                    secure.useClientMode = true
                    secure.startHandshake()
                    socket = secure
                    input = DataInputStream(secure.inputStream)
                }
                AUTH -> if (tls || packet.data.size != 20) throw IOException("Unexpected ADB packet") else if (!signed) {
                    signed = true
                    send(AUTH, 2, 0, Key.sign(packet.data))
                } else {
                    // Android now asks the person holding the phone. The answer can take a while.
                    socket.soTimeout = patience
                    send(AUTH, 3, 0, Key.announcement())
                }
                else -> throw IOException("Unexpected ADB packet")
            }
        }
    }

    fun shell(command: String): String {
        // "exec" has no terminal, so nothing is hung up when the stream closes.
        send(OPEN, 1, 0, "exec:$command\u0000".toByteArray())
        val output = StringBuilder()
        while (true) {
            val packet = receive()
            when (packet.command) {
                OKAY -> Unit
                WRTE -> { output.append(String(packet.data)); send(OKAY, 1, packet.arg0) }
                CLSE -> { send(CLSE, 1, packet.arg0); return output.toString() }
            }
        }
    }
    override fun close() = socket.close()

    companion object {
        private const val CNXN = 0x4e584e43
        private const val AUTH = 0x48545541
        private const val STLS = 0x534c5453
        private const val OPEN = 0x4e45504f
        private const val OKAY = 0x59414b4f
        private const val WRTE = 0x45545257
        private const val CLSE = 0x45534c43
        private const val MAX_DATA = 256 * 1024

        /** What Android shows in "Allow USB debugging?" for this app's key. */
        fun fingerprint(): String = java.security.MessageDigest.getInstance("MD5").digest(Base64.getDecoder().decode(Key.encoded()))
            .joinToString(":") { "%02X".format(it) }

        fun connect(port: Int, patience: Int, tls: Boolean): Adb {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress("127.0.0.1", port), 1500)
                socket.soTimeout = 8000
                socket.tcpNoDelay = true
                return Adb(socket).apply { handshake(patience, tls) }
            } catch (e: Exception) {
                socket.close()
                throw e
            }
        }
    }

    /** This app's ADB identity. The private key cannot leave the Android Keystore. */
    private object Key {
        private const val ALIAS = "lanremote_adb_key"
        private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        private val entry: KeyStore.PrivateKeyEntry by lazy {
            (store.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry) ?: run {
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
                    initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT).setKeySize(2048)
                        .setCertificateSubject(X500Principal("CN=LanRemote"))
                        .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                        .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                        // For TLS 1.3 Android pads the signature itself and needs the bare RSA operation.
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE, KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
                        .setRandomizedEncryptionRequired(false).build())
                }.generateKeyPair()
                store.getEntry(ALIAS, null) as KeyStore.PrivateKeyEntry
            }
        }
        /** ADB signs the 20-byte token as if it were a SHA-1 digest. */
        fun sign(token: ByteArray): ByteArray {
            val prefix = byteArrayOf(0x30, 0x21, 0x30, 9, 6, 5, 0x2b, 0x0e, 3, 2, 0x1a, 5, 0, 4, 0x14)
            return Signature.getInstance("NONEwithRSA").run { initSign(entry.privateKey); update(prefix + token); sign() }
        }
        fun encoded() = encode(entry.certificate.publicKey as RSAPublicKey)
        fun announcement() = (encoded() + " LanRemote\u0000").toByteArray()

        fun context(): SSLContext = SSLContext.getInstance("TLSv1.3").apply { init(arrayOf(Identity(entry)), arrayOf(AnyServer), null) }
    }
    private class Identity(private val entry: KeyStore.PrivateKeyEntry) : X509ExtendedKeyManager() {
        override fun chooseClientAlias(t: Array<String>?, i: Array<Principal>?, s: Socket?) = "adb"
        override fun getCertificateChain(a: String?) = arrayOf(entry.certificate as X509Certificate)
        override fun getPrivateKey(a: String?): PrivateKey = entry.privateKey
        override fun getClientAliases(t: String?, i: Array<Principal>?) = arrayOf("adb")
        override fun getServerAliases(t: String?, i: Array<Principal>?): Array<String>? = null
        override fun chooseServerAlias(t: String?, i: Array<Principal>?, s: Socket?): String? = null
    }
    /** The phone's ADB service has a throwaway certificate. The connection never leaves the phone. */
    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private object AnyServer : X509TrustManager {
        override fun checkClientTrusted(c: Array<X509Certificate>?, t: String?) = Unit
        override fun checkServerTrusted(c: Array<X509Certificate>?, t: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}

/** Android's own RSA public key layout: word count, -1/n mod 2^32, n, 2^4096 mod n and e, little endian. */
internal fun encode(key: RSAPublicKey): String {
    val word = BigInteger.ONE.shiftLeft(32)
    val n = key.modulus
    fun ByteBuffer.number(v: BigInteger) = apply {
        val big = v.toByteArray()
        for (i in 0 until 256) put(if (i < big.size) big[big.size - 1 - i] else 0)
    }
    val out = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
    out.putInt(64).putInt(word.subtract(n.mod(word).modInverse(word)).toInt())
    out.number(n).number(BigInteger.ONE.shiftLeft(4096).mod(n)).putInt(key.publicExponent.toInt())
    return Base64.getEncoder().encodeToString(out.array())
}
