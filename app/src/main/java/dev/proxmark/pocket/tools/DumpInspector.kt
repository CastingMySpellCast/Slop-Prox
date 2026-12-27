package dev.proxmark.pocket.tools

import java.io.File

data class MifareSector(
    val index: Int,
    val startBlock: Int,
    val dataBlocks: List<Pair<Int, String>>,
    val trailerBlock: Int,
    val keyA: String,
    val accessBytes: String,
    val accessValid: Boolean,
    val accessSummary: String,
    val userByte: String,
    val keyB: String
)

data class MifareDumpSummary(
    val cardSizeLabel: String,
    val totalBytes: Int,
    val uidHex: String,
    val bccValid: Boolean?,
    val sakHex: String,
    val atqaHex: String,
    val sectors: List<MifareSector>
)

/**
 * Pure-Kotlin structural decoder for MIFARE Classic binary (`.bin`/`.mfd`) and ASCII hex (`.eml`)
 * dumps so the Vault can inspect manufacturer Block 0, sector data blocks, Keys A/B, and access bits.
 */
object DumpInspector {
    private val validSizes = mapOf(
        320 to "MIFARE Classic Mini (320 B · 5 sectors)",
        1024 to "MIFARE Classic 1K (1024 B · 16 sectors)",
        2048 to "MIFARE Classic 2K (2048 B · 32 sectors)",
        4096 to "MIFARE Classic 4K (4096 B · 40 sectors)"
    )

    fun inspectFile(file: File): MifareDumpSummary? {
        if (!file.isFile || file.length() > 65_536L) return null
        val ext = file.extension.lowercase()
        val bytes = when (ext) {
            "bin", "mfd" -> runCatching { file.readBytes() }.getOrNull()
            "eml" -> runCatching { parseEmlBytes(file.readText()) }.getOrNull()
            else -> null
        } ?: return null
        return inspectBytes(bytes)
    }

    fun parseEmlBytes(text: String): ByteArray? {
        val hex = text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .joinToString("")
            .replace(" ", "")
        if (hex.isEmpty() || hex.length % 2 != 0) return null
        if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun inspectBytes(bytes: ByteArray): MifareDumpSummary? {
        val label = validSizes[bytes.size] ?: return null
        val block0 = bytes.copyOfRange(0, 16)
        // Standard 4-byte UID: bytes 0..3, BCC = byte 4, SAK = byte 5, ATQA = bytes 6..7
        val bccExpected = (block0[0].toInt() xor block0[1].toInt() xor block0[2].toInt() xor block0[3].toInt()) and 0xFF
        val bccActual = block0[4].toInt() and 0xFF
        val is4ByteUid = bccExpected == bccActual
        val uidHex = if (is4ByteUid) {
            hexSpaced(block0, 0, 4)
        } else {
            // 7-byte UID in bytes 0..6
            hexSpaced(block0, 0, 7)
        }
        val sakHex = "%02X".format(block0[5].toInt() and 0xFF)
        val atqaHex = hexSpaced(block0, 6, 2)

        val sectorCount = when (bytes.size) {
            320 -> 5
            1024 -> 16
            2048 -> 32
            else -> 40
        }

        val sectors = ArrayList<MifareSector>(sectorCount)
        var blockCursor = 0
        for (sec in 0 until sectorCount) {
            val blocksInSector = if (sec < 32) 4 else 16
            val dataBlocks = ArrayList<Pair<Int, String>>(blocksInSector - 1)
            for (b in 0 until blocksInSector - 1) {
                val blkIdx = blockCursor + b
                val offset = blkIdx * 16
                dataBlocks += blkIdx to hexSpaced(bytes, offset, 16)
            }
            val trailerBlk = blockCursor + blocksInSector - 1
            val tOff = trailerBlk * 16
            val keyA = hexCompact(bytes, tOff, 6)
            val b6 = bytes[tOff + 6].toInt() and 0xFF
            val b7 = bytes[tOff + 7].toInt() and 0xFF
            val b8 = bytes[tOff + 8].toInt() and 0xFF
            val userByte = "%02X".format(bytes[tOff + 9].toInt() and 0xFF)
            val keyB = hexCompact(bytes, tOff + 10, 6)

            val accessValid = isAccessBitsValid(b6, b7, b8)
            val accessSummary = if (accessValid) {
                describeAccessBits(b6, b7, b8)
            } else {
                "Invalid access bits (sector locked/corrupt)"
            }

            sectors += MifareSector(
                index = sec,
                startBlock = blockCursor,
                dataBlocks = dataBlocks,
                trailerBlock = trailerBlk,
                keyA = keyA,
                accessBytes = "%02X %02X %02X".format(b6, b7, b8),
                accessValid = accessValid,
                accessSummary = accessSummary,
                userByte = userByte,
                keyB = keyB
            )
            blockCursor += blocksInSector
        }

        return MifareDumpSummary(
            cardSizeLabel = label,
            totalBytes = bytes.size,
            uidHex = uidHex,
            bccValid = if (is4ByteUid) true else null,
            sakHex = sakHex,
            atqaHex = atqaHex,
            sectors = sectors
        )
    }

    /** Validates MIFARE Classic inverted complement nibbles in bytes 6, 7, 8. */
    fun isAccessBitsValid(b6: Int, b7: Int, b8: Int): Boolean {
        val c1Inv = b6 and 0x0F
        val c2Inv = (b6 ushr 4) and 0x0F
        val c1 = (b7 ushr 4) and 0x0F
        val c3Inv = b7 and 0x0F
        val c2 = b8 and 0x0F
        val c3 = (b8 ushr 4) and 0x0F
        return ((c1 xor c1Inv) == 0x0F) && ((c2 xor c2Inv) == 0x0F) && ((c3 xor c3Inv) == 0x0F)
    }

    private fun describeAccessBits(b6: Int, b7: Int, b8: Int): String {
        if (b6 == 0xFF && b7 == 0x07 && b8 == 0x80) return "Factory transport (Key A/B R/W)"
        if (b6 == 0x78 && b7 == 0x77 && b8 == 0x88) return "Read-only Key A · Write Key B (MAD/NDEF)"
        if (b6 == 0x7F && b7 == 0x07 && b8 == 0x88) return "Read Key A/B · Write Key B"
        val c1 = (b7 ushr 4) and 0x0F
        val c2 = b8 and 0x0F
        val c3 = (b8 ushr 4) and 0x0F
        val bits = (0..3).joinToString(" ") { grp ->
            val a = (c1 ushr grp) and 1
            val b = (c2 ushr grp) and 1
            val c = (c3 ushr grp) and 1
            "$a$b$c"
        }
        return "Valid C1C2C3: $bits"
    }

    private fun hexCompact(bytes: ByteArray, offset: Int, len: Int): String =
        buildString(len * 2) {
            for (i in offset until offset + len) {
                append("%02X".format(bytes[i].toInt() and 0xFF))
            }
        }

    private fun hexSpaced(bytes: ByteArray, offset: Int, len: Int): String =
        buildString(len * 3) {
            for (i in offset until offset + len) {
                if (i > offset) append(' ')
                append("%02X".format(bytes[i].toInt() and 0xFF))
            }
        }
}
