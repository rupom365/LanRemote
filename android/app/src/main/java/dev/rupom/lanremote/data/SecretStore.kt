package dev.rupom.lanremote.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores remembered host passwords encrypted with an AES-256-GCM key that lives in the
 * Android Keystore (the key material never leaves the keystore / secure hardware).
 *
 * Only `Base64(iv || ciphertext)` is written to SharedPreferences. All methods may block
 * briefly on keystore operations and should be called off the main thread.
 */
class SecretStore private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("secrets", Context.MODE_PRIVATE)

    fun hasPassword(computerId: String): Boolean = prefs.contains(computerId)

    @Synchronized
    fun getPassword(computerId: String): String? {
        val encoded = prefs.getString(computerId, null) ?: return null
        return try {
            val blob = Base64.decode(encoded, Base64.NO_WRAP)
            if (blob.size <= IV_LENGTH) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                getOrCreateKey(),
                GCMParameterSpec(TAG_LENGTH_BITS, blob, 0, IV_LENGTH),
            )
            String(cipher.doFinal(blob, IV_LENGTH, blob.size - IV_LENGTH), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            // Key was invalidated or data is corrupt: forget the unreadable entry.
            Log.w(TAG, "Stored password could not be decrypted; discarding it", e)
            prefs.edit().remove(computerId).apply()
            null
        } catch (e: IllegalArgumentException) {
            prefs.edit().remove(computerId).apply()
            null
        }
    }

    /** Encrypts and stores [password]. Returns false if the keystore is unavailable. */
    @Synchronized
    fun setPassword(computerId: String, password: String): Boolean {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val ciphertext = cipher.doFinal(password.toByteArray(Charsets.UTF_8))
            val blob = cipher.iv + ciphertext
            prefs.edit().putString(computerId, Base64.encodeToString(blob, Base64.NO_WRAP)).apply()
            true
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "Password could not be encrypted; not storing it", e)
            false
        }
    }

    @Synchronized
    fun removePassword(computerId: String) {
        prefs.edit().remove(computerId).apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        private const val TAG = "SecretStore"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "lanremote_password_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val TAG_LENGTH_BITS = 128

        @Volatile
        private var instance: SecretStore? = null

        fun get(context: Context): SecretStore =
            instance ?: synchronized(this) {
                instance ?: SecretStore(context.applicationContext).also { instance = it }
            }
    }
}
