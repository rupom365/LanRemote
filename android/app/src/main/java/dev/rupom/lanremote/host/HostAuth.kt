package dev.rupom.lanremote.host

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Password sign-in for a page that may be served over plain HTTP, following SCRAM (RFC 5802).
 *
 * The password never crosses the network and the phone cannot recover it. The viewer's proof covers
 * the hash of its WebRTC offer and the phone's proof covers the answer, so nobody in between can
 * swap the encryption keys of the video and input without knowing the password.
 */
internal object HostAuth {
    const val ITERATIONS = 120_000
    private const val PURPOSE = "LanRemote-phone-v1"
    private val random = SecureRandom()

    /** What the phone stores. Neither value can be used to sign in. */
    class Verifier(val salt: String, val iterations: Int, val stored: String, val server: String)

    fun random(bytes: Int) = ByteArray(bytes).also(random::nextBytes).hex()

    fun forPassword(password: String, iterations: Int = ITERATIONS): Verifier {
        val salt = random(16)
        val spec = PBEKeySpec(password.toCharArray(), salt.bytes(), iterations, 256)
        return derive(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, salt, iterations)
    }
    /** A remembered computer has its own random key and needs no stretching. */
    fun forSecret(secret: String) = derive(secret.bytes(), "", 0)

    private fun derive(root: ByteArray, salt: String, iterations: Int): Verifier =
        Verifier(salt, iterations, sha(hmac(root, "Client Key")).hex(), hmac(root, "Server Key").hex())

    fun message(viewerNonce: String, phoneNonce: String, offer: String) =
        "$PURPOSE\n$viewerNonce\n$phoneNonce\n${sha(offer.toByteArray()).hex()}"

    fun accepts(v: Verifier, message: String, proof: String): Boolean {
        val given = proof.takeIf { it.length == 64 }?.bytesOrNull() ?: return false
        val mask = hmac(v.stored.bytes(), message)
        val key = ByteArray(32) { (given[it].toInt() xor mask[it].toInt()).toByte() }
        return MessageDigest.isEqual(sha(key), v.stored.bytes())
    }
    fun answerProof(v: Verifier, message: String, answer: String) =
        hmac(v.server.bytes(), "$message\n${sha(answer.toByteArray()).hex()}").hex()

    private fun hmac(key: ByteArray, text: String) =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, algorithm)); doFinal(text.toByteArray()) }
    private fun sha(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private fun String.bytes() = checkNotNull(bytesOrNull())
    private fun String.bytesOrNull(): ByteArray? {
        if (length % 2 != 0 || any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        return chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    /** Challenges and failure limits. The limits match the Windows host: 5 a minute per address, 40 in total. */
    class Gate(private val now: () -> Long) {
        class Challenge(val viewerNonce: String, val device: String?, val peer: String, val expires: Long)
        private val open = LinkedHashMap<String, Challenge>()
        private val failures = ArrayDeque<Pair<Long, String>>()

        @Synchronized fun limited(peer: String): Boolean {
            while (failures.isNotEmpty() && now() - failures.first().first > 60_000) failures.removeFirst()
            return failures.size >= 40 || failures.count { it.second == peer } >= 5
        }
        @Synchronized fun failed(peer: String) { failures.addLast(now() to peer) }
        @Synchronized fun succeeded(peer: String) { failures.removeAll { it.second == peer } }

        @Synchronized fun challenge(viewerNonce: String, device: String?, peer: String): String? {
            open.values.removeAll { it.expires < now() }
            // One address cannot push out everybody else's challenges.
            if (open.size >= 64 || open.values.count { it.peer == peer } >= 8) return null
            return random(16).also { open[it] = Challenge(viewerNonce, device, peer, now() + 60_000) }
        }
        /** Each challenge works once. */
        @Synchronized fun take(nonce: String, peer: String): Challenge? =
            open.remove(nonce)?.takeIf { it.expires >= now() && it.peer == peer }
    }
}
