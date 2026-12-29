package dev.proxmark.pocket.passport

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.security.auth.x500.X500Principal

/** One row of the data group hash table of EF_SOD. */
internal class SodHash(val dg: Int, val expected: String, val status: String) {
    companion object {
        const val MATCH = "match"
        const val MISMATCH = "MISMATCH"
        const val NOT_CHECKED = "not checked"
    }
}

internal class SodInfo(
    val available: Boolean,
    val message: String = "",
    val hashAlgorithm: String = "",
    val signatureAlgorithm: String = "",
    val ldsVersion: String = "",
    val signerSubject: String = "",
    val signerIssuer: String = "",
    val signerSerial: String = "",
    val validFrom: String = "",
    val validTo: String = "",
    val hashes: List<SodHash> = emptyList()
)

/**
 * EF_SOD, a CMS SignedData: the signer and whether each dumped data group has the
 * hash the document was signed with. As in tools/ePassport, neither the
 * signature nor the certificate chain is verified.
 */
internal object Sod {
    private val DIGESTS = mapOf(
        "1.3.14.3.2.26" to "SHA-1",
        "2.16.840.1.101.3.4.2.1" to "SHA-256",
        "2.16.840.1.101.3.4.2.2" to "SHA-384",
        "2.16.840.1.101.3.4.2.3" to "SHA-512",
        "2.16.840.1.101.3.4.2.4" to "SHA-224"
    )
    private val SIGNATURES = mapOf(
        "1.2.840.113549.1.1.1" to "rsassa_pkcs1v15",
        "1.2.840.113549.1.1.5" to "sha1_rsa",
        "1.2.840.113549.1.1.10" to "rsassa_pss",
        "1.2.840.113549.1.1.11" to "sha256_rsa",
        "1.2.840.113549.1.1.12" to "sha384_rsa",
        "1.2.840.113549.1.1.13" to "sha512_rsa",
        "1.2.840.10045.4.1" to "sha1_ecdsa",
        "1.2.840.10045.4.3.1" to "sha224_ecdsa",
        "1.2.840.10045.4.3.2" to "sha256_ecdsa",
        "1.2.840.10045.4.3.3" to "sha384_ecdsa",
        "1.2.840.10045.4.3.4" to "sha512_ecdsa"
    )

    fun parse(data: ByteArray?, files: Map<String, ByteArray>): SodInfo {
        if (data == null || data.isEmpty()) return SodInfo(false, "EF_SOD was not dumped.")
        val signed = runCatching {
            val nodes = Tlv.parse(data)
            val payload = nodes.firstOrNull()?.takeIf { it.tag == 0x77 }?.value ?: data
            val content = Tlv.parse(payload).single()
            check(SecurityInfos.oid(content.children[0].value) == "1.2.840.113549.1.7.2")
            content.children[1].children.single().also { check(it.children.size >= 4) }
        }.getOrNull() ?: return SodInfo(false, "EF_SOD is not decodable CMS SignedData.")

        var message = ""
        var hashAlgorithm = signed.children[1].children.firstOrNull()?.children?.firstOrNull()
            ?.let { digestName(SecurityInfos.oid(it.value)) }.orEmpty()

        // signer: the last SET holds the signer infos, [0] the certificates
        val signatureAlgorithm = runCatching {
            val signer = signed.children.last { it.tag == 0x31 }.children.first()
            // version, sid, digestAlgorithm, [0] signed attributes, signatureAlgorithm, signature
            val algorithm = signer.children.filter { it.tag == 0x30 }.last()
            val id = SecurityInfos.oid(algorithm.children[0].value)
            SIGNATURES[id] ?: id
        }.getOrDefault("")
        var certificate: X509Certificate? = null
        val certificates = signed.children.drop(3).firstOrNull { it.tag == 0xA0 }
        if (certificates != null) {
            certificate = runCatching {
                CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(certificates.children.first().encoded)) as X509Certificate
            }.onFailure { message = "signer details unavailable" }.getOrNull()
        }

        var ldsVersion = ""
        var hashes = emptyList<SodHash>()
        runCatching {
            val content = signed.children[2].children[1].children.single()
            // an OCTET STRING, possibly in BER pieces
            val bytes = if (content.constructed) joined(content.children) else content.value
            val security = Tlv.parse(bytes).single()
            ldsVersion = BigInteger(security.children[0].value).toString()
            val oid = SecurityInfos.oid(security.children[1].children[0].value)
            hashAlgorithm = digestName(oid)
            val digest = DIGESTS[oid]
            hashes = security.children[2].children.map { entry ->
                val number = BigInteger(entry.children[0].value).toInt()
                val expected = entry.children[1].value
                val file = files["EF_DG$number"]
                val status = when {
                    file == null || digest == null -> SodHash.NOT_CHECKED
                    MessageDigest.getInstance(digest).digest(file).contentEquals(expected) -> SodHash.MATCH
                    else -> SodHash.MISMATCH
                }
                SodHash(number, expected.joinToString("") { "%02X".format(it) }, status)
            }.sortedBy { it.dg }
        }.onFailure { message = listOf(message, "DG hash table unreadable").filter { it.isNotEmpty() }.joinToString("; ") }

        return SodInfo(
            true, message, hashAlgorithm, signatureAlgorithm, ldsVersion,
            signerSubject = certificate?.let { name(it.subjectX500Principal) }
                ?: if (certificates == null) "(no document signer certificate in EF_SOD)" else "",
            signerIssuer = certificate?.let { name(it.issuerX500Principal) }.orEmpty(),
            signerSerial = certificate?.serialNumber?.toString(16)?.uppercase().orEmpty(),
            validFrom = certificate?.let { date(it.notBefore) }.orEmpty(),
            validTo = certificate?.let { date(it.notAfter) }.orEmpty(),
            hashes = hashes
        )
    }

    private fun joined(pieces: List<Tlv>): ByteArray {
        val out = ByteArrayOutputStream()
        pieces.forEach { out.write(it.value) }
        return out.toByteArray()
    }

    private fun digestName(oid: String) = DIGESTS[oid] ?: oid
    private fun name(principal: X500Principal) = principal.getName(X500Principal.RFC1779)
    private fun date(value: java.util.Date) =
        SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(value)
}
