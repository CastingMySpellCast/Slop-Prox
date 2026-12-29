package dev.proxmark.pocket.tools

/**
 * MIFARE Classic access conditions. A condition is `C1 C2 C3` as a 3-bit number for one block group
 * (groups 0..2 cover data blocks, group 3 is the sector trailer), as in upstream `mifare4.c`.
 */
object MifareAccess {

    /** [trailer] is the 16-byte sector trailer. */
    fun condition(trailer: ByteArray, group: Int): Int {
        val c1 = (trailer[7].toInt() ushr 4) and 0x0F
        val c2 = trailer[8].toInt() and 0x0F
        val c3 = (trailer[8].toInt() ushr 4) and 0x0F
        return (((c1 ushr group) and 1) shl 2) or (((c2 ushr group) and 1) shl 1) or ((c3 ushr group) and 1)
    }

    fun hasValidComplement(trailer: ByteArray): Boolean = DumpInspector.isAccessBitsValid(
        trailer[6].toInt() and 0xFF,
        trailer[7].toInt() and 0xFF,
        trailer[8].toInt() and 0xFF
    )

    /** Upstream `mfReadOnlyAccessConditions`: the combinations `hf mf restore` refuses without `--force`. */
    fun isStrictReadOnly(trailer: ByteArray): Boolean = (0..3).any { group ->
        val condition = condition(trailer, group)
        if (group == 3) condition == 0b010 || condition == 0b110 || condition == 0b111
        else condition == 0b010 || condition == 0b101
    }

    /** True when the access bytes can never be rewritten once this trailer is on a card. */
    fun freezesAccessBits(trailer: ByteArray): Boolean =
        condition(trailer, 3) in setOf(0b000, 0b010, 0b100, 0b110, 0b111)

    /** True when Key A and Key B can never be changed once this trailer is on a card. */
    fun freezesKeys(trailer: ByteArray): Boolean =
        condition(trailer, 3) in setOf(0b010, 0b101, 0b110, 0b111)

    /** Plain-language warnings for writing [trailer]; empty when nothing becomes irreversible. */
    fun writeWarnings(trailer: ByteArray): List<String> {
        if (!hasValidComplement(trailer)) {
            return listOf("The access bytes fail the complement check. Writing them bricks the sector for good.")
        }
        val warnings = ArrayList<String>()
        if (freezesKeys(trailer)) warnings += "Key A and Key B can never be changed again."
        if (freezesAccessBits(trailer)) warnings += "The access conditions can never be changed again."
        val locked = (0..2).filter {
            condition(trailer, it).let { c -> c == 0b001 || c == 0b010 || c == 0b101 || c == 0b111 }
        }
        if (locked.isNotEmpty()) {
            warnings += "Data block group ${locked.joinToString()} becomes read-only or unreadable."
        }
        return warnings
    }
}
