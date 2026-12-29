package dev.proxmark.pocket.passport

import java.math.BigInteger

/**
 * What EF_DG14, EF_CardAccess and EF_CardSecurity advertise, with the names of
 * tools/ePassport/epassport/emrtd/securityinfos.py.
 */
internal object SecurityInfos {
    private const val BSI = "0.4.0.127.0.7.2.2"
    private val CIPHERS = listOf("3DES-CBC-CBC", "AES-CMAC-128", "AES-CMAC-192", "AES-CMAC-256")

    private val FAMILIES = linkedMapOf(
        "$BSI.1" to "Chip Authentication public key",
        "$BSI.2" to "Terminal Authentication",
        "$BSI.3" to "Chip Authentication",
        "$BSI.4" to "PACE",
        "$BSI.5" to "Restricted Identification"
    )

    private val DOMAIN = Regex("${Regex.escape(BSI)}\\.[34]\\.\\d+")

    private val PROTOCOLS: Map<String, String> = buildMap {
        put("$BSI.1.1", "Chip Authentication public key (DH)")
        put("$BSI.1.2", "Chip Authentication public key (ECDH)")
        val mappings = mapOf(
            1 to "DH, Generic Mapping", 2 to "ECDH, Generic Mapping", 3 to "DH, Integrated Mapping",
            4 to "ECDH, Integrated Mapping", 6 to "ECDH, CA Mapping"
        )
        for ((mapping, name) in mappings) {
            CIPHERS.forEachIndexed { n, cipher -> put("$BSI.4.$mapping.${n + 1}", "PACE $name, $cipher") }
        }
        for ((arc, agreement) in listOf(1 to "DH", 2 to "ECDH")) {
            CIPHERS.forEachIndexed { n, cipher -> put("$BSI.3.$arc.${n + 1}", "Chip Authentication $agreement, $cipher") }
        }
        put("2.23.136.1.1.1", "LDS Security Object")
        put("2.23.136.1.1.5", "Active Authentication")
    }

    private val PARAMETERS = mapOf(
        0 to "1024-bit MODP Group with 160-bit Prime Order Subgroup",
        1 to "2048-bit MODP Group with 224-bit Prime Order Subgroup",
        2 to "2048-bit MODP Group with 256-bit Prime Order Subgroup",
        8 to "NIST P-192 (secp192r1)", 9 to "BrainpoolP192r1", 10 to "NIST P-224 (secp224r1)",
        11 to "BrainpoolP224r1", 12 to "NIST P-256 (secp256r1)", 13 to "BrainpoolP256r1",
        14 to "BrainpoolP320r1", 15 to "NIST P-384 (secp384r1)", 16 to "BrainpoolP384r1",
        17 to "BrainpoolP512r1", 18 to "NIST P-521 (secp521r1)"
    )

    fun oid(value: ByteArray): String {
        if (value.isEmpty()) return ""
        val first = value[0].toInt() and 0xFF
        val parts = arrayListOf((first / 40).toString(), (first % 40).toString())
        var number = 0L
        for (i in 1 until value.size) {
            val byte = value[i].toInt() and 0xFF
            number = (number shl 7) or (byte and 0x7F).toLong()
            if (byte and 0x80 == 0) {
                parts.add(number.toString())
                number = 0
            }
        }
        return parts.joinToString(".")
    }

    private fun name(oid: String): String = PROTOCOLS[oid]
        ?: FAMILIES.entries.firstOrNull { oid == it.key || oid.startsWith(it.key + ".") }?.value ?: oid

    /** Field size of an uncompressed EC point in a public key below [nodes]. */
    fun pointBits(nodes: List<Tlv>): Int? = nodes.asSequence().flatMap { it.walk() }
        .filter { it.tag == 0x03 && it.value.size >= 4 && it.value[1].toInt() == 0x04 && it.value.size % 2 == 0 }
        .map { (it.value.size - 2) / 2 * 8 }.firstOrNull()

    /** One line per SecurityInfo. */
    fun describe(data: ByteArray): List<String> {
        val nodes = Tlv.parse(data)
        // EF_CardAccess is the bare SET, DG14 wraps it in its data group tag
        val set = nodes.asSequence().flatMap { it.walk() }.firstOrNull { it.tag == 0x31 }
        val members = set?.children ?: nodes
        return members.filter { m -> m.tag == 0x30 && m.children.any { it.tag == 0x06 } }.map { member ->
            val id = oid(member.children.first { it.tag == 0x06 }.value)
            val integers = member.children.filter { it.tag == 0x02 }.map { BigInteger(1, it.value).toInt() }
            val pace = id.startsWith("$BSI.4.")
            // one arc short of a protocol: PACEDomainParameterInfo and ChipAuthenticationDomainParameterInfo
            val domain = DOMAIN.matches(id)
            buildString {
                append(name(id))
                if (domain) {
                    append(" domain parameters")
                    // PACE's number names a curve or group, the other's the key it belongs to
                    integers.firstOrNull()?.let {
                        append(if (pace) " · " + (PARAMETERS[it] ?: "parameters $it") else " · key $it")
                    }
                    return@buildString
                }
                val parameter = integers.getOrNull(1)
                if (pace && parameter != null) {
                    append(" · ").append(PARAMETERS[parameter] ?: "parameters $parameter")
                } else if (parameter != null) {
                    append(" · key ").append(parameter)
                }
                pointBits(listOf(member))?.let { append(" · ").append(it).append(" bit") }
                // a public key entry has no version, its one number is the key's id
                integers.firstOrNull()?.let { append(if (id.startsWith("$BSI.1.")) " · key " else " · v").append(it) }
            }
        }
    }
}
