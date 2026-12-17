package dev.rupom.lanremote.net

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

private fun ByteArray.hex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

internal class DeviceIdentity private constructor(val key: String, private val privateKey: PrivateKey) {
    val code get() = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        .hex().take(12).uppercase().chunked(4).joinToString(" ")

    fun sign(pair: Boolean, nonce: String, mesh: Boolean): String {
        require(nonce.matches(Regex("[0-9a-f]{32}")))
        val purpose = if (pair && mesh) "mesh-pair" else if (pair) "pair" else if (mesh) "mesh" else "login"
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update("LanRemote-v1|$purpose|$nonce|$key".toByteArray())
            sign()
        }
        // Keystore emits two signed DER integers. CNG expects fixed-width r || s.
        require(der[0].toInt() == 48 && der[1].toInt() == der.size - 2)
        var offset = 2
        fun integer(): String {
            require(der[offset++].toInt() == 2)
            val length = der[offset++].toInt()
            require(length in 1..33 && (length != 33 || der[offset].toInt() == 0))
            offset += length
            return der.copyOfRange(offset - minOf(32, length), offset).hex().padStart(64, '0')
        }
        return integer() + integer()
    }

    companion object {
        private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        private fun alias(id: String) = "lanremote.pair.$id"

        fun forget(id: String) = runCatching { store().deleteEntry(alias(id)) }

        fun get(id: String, create: Boolean): DeviceIdentity? {
            val name = alias(id)
            val keys = store()
            if (!keys.containsAlias(name)) {
                if (!create) return null
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                    initialize(KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256).build())
                    generateKeyPair()
                }
            }
            val point = (keys.getCertificate(name).publicKey as ECPublicKey).w
            val key = listOf(point.affineX, point.affineY).joinToString("") { it.toString(16).padStart(64, '0') }
            return DeviceIdentity(key, keys.getKey(name, null) as PrivateKey)
        }
    }
}
