package dev.rupom.lanremote.host

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Builds the two X.509 certificates that HTTPS needs (RFC 5280). Android has no public API for this.
 *
 * The authority is what a computer trusts once. It may only vouch for private and Mesh addresses, never for
 * a website, so trusting it cannot weaken anything else. The phone signs a new server certificate with it
 * whenever its address changes.
 */
internal object Certificates {
    private const val DAY = 86_400_000L
    private val PRIVATE = listOf("10.0.0.0" to "255.0.0.0", "172.16.0.0" to "255.240.0.0", "192.168.0.0" to "255.255.0.0",
        "169.254.0.0" to "255.255.0.0", "100.96.0.0" to "255.240.0.0")

    fun authority(name: String, key: PublicKey, now: Long, sign: (ByteArray) -> ByteArray): X509Certificate =
        certificate(name, name, key, now - DAY, now + 3650 * DAY, listOf(
            extension("2.5.29.19", true, seq(bool(true), int(BigInteger.ZERO))), // a CA that signs no further CAs
            extension("2.5.29.15", true, bits(0x06, 1)), // sign certificates and revocation lists
            extension("2.5.29.14", false, tlv(4, keyId(key))),
            extension("2.5.29.30", true, seq(tlv(0xa0,
                *PRIVATE.map { (net, mask) -> seq(tlv(0x87, address(net), address(mask))) }.toTypedArray(),
                // Naming one unusable domain rules out all others.
                seq(tlv(0x82, "lanremote.invalid".toByteArray())))))), sign)

    fun server(name: String, addresses: Collection<String>, key: PublicKey, issuer: X509Certificate, now: Long,
               sign: (ByteArray) -> ByteArray): X509Certificate =
        certificate(name, issuer.subjectX500Principal.encoded, key, now - DAY, now + LIFETIME, listOf(
            extension("2.5.29.19", true, seq()),
            extension("2.5.29.15", true, bits(0x80, 7)), // digital signature
            extension("2.5.29.37", false, seq(oid("1.3.6.1.5.5.7.3.1"))), // server authentication
            extension("2.5.29.17", false, seq(*addresses.map { tlv(0x87, address(it)) }.toTypedArray())),
            extension("2.5.29.35", false, seq(tlv(0x80, keyId(issuer.publicKey)))),
            extension("2.5.29.14", false, tlv(4, keyId(key)))), sign)

    const val LIFETIME = 90 * DAY

    /** SHA-256 of the certificate, the way browsers and Windows show it. */
    fun fingerprint(certificate: X509Certificate) =
        MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString(":") { "%02X".format(it) }
    fun read(der: ByteArray) = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    private fun certificate(subject: String, issuer: Any, key: PublicKey, from: Long, to: Long, extensions: List<ByteArray>,
                            sign: (ByteArray) -> ByteArray): X509Certificate {
        val algorithm = seq(oid("1.2.840.10045.4.3.2")) // ECDSA with SHA-256
        val serial = BigInteger(1, ByteArray(16).also(SecureRandom()::nextBytes)).setBit(120)
        val body = seq(tlv(0xa0, int(BigInteger.valueOf(2))), int(serial), algorithm, if (issuer is ByteArray) issuer else name(issuer as String),
            seq(time(from), time(to)), name(subject), key.encoded, tlv(0xa3, seq(*extensions.toTypedArray())))
        return read(seq(body, algorithm, tlv(3, byteArrayOf(0), sign(body))))
    }

    private fun keyId(key: PublicKey): ByteArray {
        // The bit string at the end of a P-256 key structure is the 65-byte point.
        val point = key.encoded.let { it.copyOfRange(it.size - 65, it.size) }
        return MessageDigest.getInstance("SHA-1").digest(point)
    }
    private fun address(ip: String) = ip.split('.').map { it.toInt().toByte() }.toByteArray().also { require(it.size == 4) }
    private fun name(common: String) = seq(tlv(0x31, seq(oid("2.5.4.3"), tlv(0x0c, common.toByteArray()))))
    private fun extension(id: String, critical: Boolean, value: ByteArray) =
        if (critical) seq(oid(id), bool(true), tlv(4, value)) else seq(oid(id), tlv(4, value))

    // DER, the encoding of all of the above.
    private fun tlv(tag: Int, vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val size = parts.sumOf { it.size }
        out.write(tag)
        if (size < 128) out.write(size) else {
            val length = BigInteger.valueOf(size.toLong()).toByteArray().dropWhile { it.toInt() == 0 }.toByteArray()
            out.write(0x80 or length.size)
            out.write(length)
        }
        parts.forEach(out::write)
        return out.toByteArray()
    }
    private fun seq(vararg parts: ByteArray) = tlv(0x30, *parts)
    private fun int(v: BigInteger) = tlv(2, v.toByteArray())
    private fun bool(v: Boolean) = tlv(1, byteArrayOf(if (v) -1 else 0))
    private fun bits(value: Int, unused: Int) = tlv(3, byteArrayOf(unused.toByte(), value.toByte()))
    private fun oid(id: String): ByteArray {
        val n = id.split('.').map(String::toInt)
        val out = ByteArrayOutputStream()
        out.write(n[0] * 40 + n[1])
        for (v in n.drop(2)) {
            val groups = generateSequence(v) { if (it < 128) null else it shr 7 }.toList().reversed()
            groups.forEachIndexed { i, g -> out.write((g and 127) or if (i < groups.lastIndex) 128 else 0) }
        }
        return tlv(6, out.toByteArray())
    }
    private fun time(ms: Long): ByteArray {
        val late = ms >= 2_524_608_000_000 // from 2050 on, years have four digits
        val text = SimpleDateFormat(if (late) "yyyyMMddHHmmss'Z'" else "yyMMddHHmmss'Z'", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))
        return tlv(if (late) 0x18 else 0x17, text.toByteArray())
    }
}
