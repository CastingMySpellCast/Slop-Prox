package dev.proxmark.pocket.firmware

import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A minimal 32 bit ARM executable with one PT_LOAD segment per (address, size). */
internal fun testElf(vararg loads: Pair<Long, Int>, machine: Int = 40, type: Int = 2): ByteArray {
    val headers = 52 + 32 * loads.size
    val elf = ByteBuffer.allocate(headers + loads.sumOf { it.second }).order(ByteOrder.LITTLE_ENDIAN)
    elf.put(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 1, 1, 1))
    elf.putShort(16, type.toShort())
    elf.putShort(18, machine.toShort())
    elf.putInt(20, 1)
    elf.putInt(28, 52)
    elf.putShort(42, 32)
    elf.putShort(44, loads.size.toShort())
    var data = headers
    loads.forEachIndexed { index, (address, size) ->
        val at = 52 + 32 * index
        elf.putInt(at, 1)
        elf.putInt(at + 4, data)
        elf.putInt(at + 8, address.toInt())
        elf.putInt(at + 12, address.toInt())
        elf.putInt(at + 16, size)
        elf.putInt(at + 20, size)
        data += size
    }
    return elf.array()
}

internal val BOOTROM_ELF = testElf(0x0010_0000L to 64)
internal val FULLIMAGE_ELF = testElf(0x0010_2000L to 64)

/** A bundle whose assets are [files]. */
internal fun testBundle(manifest: FirmwareManifest, files: Map<String, ByteArray>) =
    FirmwareBundle(manifest) { path ->
        val data = files[path] ?: throw FileNotFoundException(path)
        ByteArrayInputStream(data) as InputStream
    }
