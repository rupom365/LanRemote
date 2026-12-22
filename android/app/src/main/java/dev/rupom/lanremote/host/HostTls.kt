package dev.rupom.lanremote.host

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Base64
import android.util.Log
import java.io.File
import java.io.FileDescriptor
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Collections
import java.util.WeakHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

/**
 * HTTPS for the phone's page. The signing key stays in the Android Keystore and cannot be copied. The server
 * key exists only in memory and is replaced with every start, address change and month.
 */
internal class HostTls private constructor(private val context: Context) {
    private class Server(val context: SSLContext, val addresses: Set<String>, val since: Long)
    private val config = HostConfig.get(context)
    private var server: Server? = null

    /** The certificate a computer has to trust once. Creating it takes a moment, so not for the main thread. */
    @Synchronized fun authority(): X509Certificate {
        val saved = config.authority?.let { runCatching { Certificates.read(Base64.decode(it, Base64.NO_WRAP)) }.getOrNull() }
        if (saved != null && signingKey() != null) return saved
        config.authority = null
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE)
        generator.initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1")).setDigests(KeyProperties.DIGEST_SHA256).build())
        val key = generator.generateKeyPair().public
        val name = "LanRemote " + config.name.filter { it.code in 32..126 }.take(40).ifBlank { "phone" }
        val made = Certificates.authority(name, key, System.currentTimeMillis(), ::sign)
        config.authority = Base64.encodeToString(made.encoded, Base64.NO_WRAP)
        server = null
        file(made)
        return made
    }
    /** For phone-setup.ps1, which fetches it over the USB cable. */
    private fun file(certificate: X509Certificate) {
        runCatching { File(context.getExternalFilesDir(null), "lanremote-ca.crt").writeBytes(certificate.encoded) }
            .onFailure { Log.w(TAG, "Could not save the public certificate", it) }
    }
    /** Computers that trusted the old certificate have to trust the new one. */
    @Synchronized fun replace(): X509Certificate {
        runCatching { KeyStore.getInstance(STORE).apply { load(null) }.deleteEntry(ALIAS) }
        config.authority = null
        server = null
        return authority()
    }

    /** Null only when there is no key. A Keystore that fails for a moment must not cost the owner the certificate. */
    private fun signingKey() = KeyStore.getInstance(STORE).apply { load(null) }.getKey(ALIAS, null) as PrivateKey?
    private fun sign(data: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run { initSign(checkNotNull(signingKey())); update(data); sign() }

    /** Ready to serve [local]. Issues a new server certificate when the current one does not cover it. */
    @Synchronized fun serve(local: String, all: Collection<String>): SSLContext {
        val now = System.currentTimeMillis()
        server?.let { if (local in it.addresses && now - it.since in 0..Certificates.LIFETIME / 3) return it.context }
        val authority = authority()
        val addresses = (all + local).toSet()
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val leaf = Certificates.server("LanRemote", addresses, pair.public, authority, now, ::sign)
        val ready = context(pair, arrayOf(leaf, authority))
        server = Server(ready, addresses, now)
        return ready
    }

    companion object {
        private const val TAG = "PhoneHost"
        private const val STORE = "AndroidKeyStore"
        private const val ALIAS = "lanremote_host_ca"
        @Volatile private var instance: HostTls? = null
        fun get(context: Context) = instance ?: synchronized(this) { instance ?: HostTls(context.applicationContext).also { instance = it } }

        fun context(pair: KeyPair, chain: Array<X509Certificate>): SSLContext =
            SSLContext.getInstance("TLS").apply { init(arrayOf(Identity(pair.private, chain)), null, null) }

        /** True when the first byte is a TLS handshake. It stays unread, so both protocols can share one port. */
        fun greeting(socket: Socket, patience: Int): Boolean {
            val file = ParcelFileDescriptor.fromSocket(socket)
            if (Build.VERSION.SDK_INT >= 29) return file.use { peek(it.fileDescriptor, patience) }
            // Before Android 10 this is not a copy. Closing it, also by its finalizer, would close the socket.
            borrowed[socket] = file
            return peek(file.fileDescriptor, patience)
        }
        private val borrowed = Collections.synchronizedMap(WeakHashMap<Socket, ParcelFileDescriptor>())
        private fun peek(file: FileDescriptor, patience: Int): Boolean {
            val wait = StructPollfd().apply { fd = file; events = OsConstants.POLLIN.toShort() }
            if (Os.poll(arrayOf(wait), patience) <= 0) throw java.net.SocketTimeoutException()
            val first = ByteArray(1)
            return Os.recvfrom(file, first, 0, 1, OsConstants.MSG_PEEK, null) == 1 && first[0].toInt() == 0x16
        }
    }
    private class Identity(private val key: PrivateKey, private val chain: Array<X509Certificate>) : X509ExtendedKeyManager() {
        override fun chooseServerAlias(type: String?, issuers: Array<Principal>?, socket: Socket?) = "phone"
        override fun chooseEngineServerAlias(type: String?, issuers: Array<Principal>?, engine: SSLEngine?) = "phone"
        override fun getServerAliases(type: String?, issuers: Array<Principal>?) = arrayOf("phone")
        override fun getCertificateChain(alias: String?) = chain
        override fun getPrivateKey(alias: String?) = key
        override fun getClientAliases(type: String?, issuers: Array<Principal>?): Array<String>? = null
        override fun chooseClientAlias(types: Array<String>?, issuers: Array<Principal>?, socket: Socket?): String? = null
    }
}
