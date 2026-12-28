package dev.proxmark.pocket.firmware

import java.io.File
import java.io.IOException

/**
 * What an image file would do to a reader, read with the rules of the client's flasher
 * (flash.c flash_load), which rejects anything else before it touches the reader.
 */
data class ElfImage(val chip: Chip?, val writesBootloader: Boolean) {
    enum class Chip(val label: String) {
        /** AT91SAM7S, the Proxmark3. */
        AT91("Proxmark3"),

        /** AT32F435, the Proxmark5. */
        AT32("Proxmark5")
    }

    companion object {
        // flash.c: where each chip's flash and its bootloader sit
        private const val AT91_START = 0x0010_0000L
        private const val AT91_BOOT_END = AT91_START + 0x2000
        private const val AT91_END = 0x0020_0000L
        private const val AT32_START = 0x0800_0000L
        private const val AT32_BOOT_END = AT32_START + 0x4000
        private const val HEADER = 52
        private const val PROGRAM_HEADER = 32
        private const val PT_LOAD = 1L
        private const val MAX_BYTES = 16L * 1024 * 1024

        /** Null when [file] is not a whole 32 bit ARM executable. */
        fun inspect(file: File): ElfImage? = try {
            if (file.length() in HEADER.toLong()..MAX_BYTES) parse(file.readBytes()) else null
        } catch (_: IOException) {
            null
        }

        private fun parse(data: ByteArray): ElfImage? {
            fun u16(at: Int) = (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8)
            fun u32(at: Int) = u16(at).toLong() or (u16(at + 2).toLong() shl 16)
            val magic = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 1, 1, 1)
            if (data.size < HEADER || magic.indices.any { data[it] != magic[it] }) return null
            // ET_EXEC for EM_ARM, version 1, program headers of the usual size
            if (u16(16) != 2 || u16(18) != 40 || u32(20) != 1L || u16(42) != PROGRAM_HEADER) return null
            val offset = u32(28)
            val count = u16(44)
            if (offset == 0L || count == 0 || offset + count.toLong() * PROGRAM_HEADER > data.size) return null
            var chip: Chip? = null
            var bootloader = false
            repeat(count) { index ->
                val at = offset.toInt() + index * PROGRAM_HEADER
                val fileSize = u32(at + 16)
                if (u32(at) != PT_LOAD || fileSize == 0L) return@repeat
                if (u32(at + 4) + fileSize > data.size) return null
                val address = u32(at + 12)
                when {
                    address >= AT32_START -> {
                        chip = Chip.AT32
                        if (address < AT32_BOOT_END) bootloader = true
                    }
                    address >= AT91_START && address < AT91_END -> {
                        chip = Chip.AT91
                        if (address < AT91_BOOT_END) bootloader = true
                    }
                }
            }
            return ElfImage(chip, bootloader)
        }
    }
}
