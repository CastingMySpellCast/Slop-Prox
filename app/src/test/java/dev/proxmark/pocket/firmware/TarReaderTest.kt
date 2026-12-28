package dev.proxmark.pocket.firmware

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TarReaderTest {
    @get:Rule val temp = TemporaryFolder()

    private val data = ByteArray(1500) { it.toByte() }

    @Test
    fun findsAnEntryAmongOthers() {
        val archive = entry("other.elf", ByteArray(513)) + entry("./wanted.elf", data) + END
        assertArrayEquals(data, extract(archive, "wanted.elf"))
    }

    @Test
    fun readsGnuLongNamesAndUstarPrefixes() {
        val long = "d/".repeat(60) + "wanted.elf"
        val gnu = entry("././@LongLink", (long + "\u0000").toByteArray(), 'L') + entry("cut", data) + END
        assertArrayEquals(data, extract(gnu, long))
        val prefixed = entry("wanted.elf", data, prefix = "modes") + END
        assertArrayEquals(data, extract(prefixed, "modes/wanted.elf"))
    }

    @Test
    fun readsBinarySizes() {
        val header = header("wanted.elf", 0)
        // GNU's base-256 form: the top bit of the first byte, then the number
        header.fill(0, 124, 136)
        header[124] = 0x80.toByte()
        header[134] = (data.size shr 8).toByte()
        header[135] = data.size.toByte()
        val archive = sealed(header) + data + ByteArray(512 - data.size % 512) + END
        assertArrayEquals(data, extract(archive, "wanted.elf"))
    }

    @Test
    fun aMissingEntryIsReportedAsSuch() {
        val target = File(temp.root, "out")
        assertFalse(TarReader.extract(ByteArrayInputStream(entry("a", data) + END), "b", target, 1 shl 20))
        assertFalse(TarReader.extract(ByteArrayInputStream(ByteArray(0)), "b", target, 1 shl 20))
        assertFalse(target.exists())
    }

    @Test(expected = IOException::class)
    fun aWrongChecksumIsDamage() {
        val archive = entry("wanted.elf", data) + END
        archive[0] = 'x'.code.toByte()
        extract(archive, "wanted.elf")
    }

    @Test(expected = IOException::class)
    fun aTruncatedEntryIsDamage() {
        extract(entry("wanted.elf", data).copyOf(1024), "wanted.elf")
    }

    @Test(expected = IOException::class)
    fun anOversizedEntryIsRefused() {
        TarReader.extract(ByteArrayInputStream(entry("big", data) + END), "big", File(temp.root, "out"), 100)
    }

    private fun extract(archive: ByteArray, name: String): ByteArray {
        val target = File(temp.root, "out")
        assertTrue(TarReader.extract(ByteArrayInputStream(archive), name, target, 1 shl 20))
        return target.readBytes()
    }

    private fun entry(name: String, data: ByteArray, type: Char = '0', prefix: String = ""): ByteArray {
        val header = header(name, data.size.toLong(), type)
        prefix.toByteArray().copyInto(header, 345)
        return sealed(header) + data + ByteArray((512 - data.size % 512) % 512)
    }

    private fun header(name: String, size: Long, type: Char = '0'): ByteArray {
        val header = ByteArray(512)
        name.toByteArray().copyInto(header, 0, 0, minOf(name.length, 100))
        "%011o".format(size).toByteArray().copyInto(header, 124)
        header[156] = type.code.toByte()
        "ustar\u000000".toByteArray().copyInto(header, 257)
        return header
    }

    private fun sealed(header: ByteArray): ByteArray {
        header.fill(' '.code.toByte(), 148, 156)
        val sum = header.sumOf { it.toInt() and 0xFF }
        "%06o\u0000 ".format(sum).toByteArray().copyInto(header, 148)
        return header
    }

    private companion object {
        val END = ByteArray(1024)
    }
}
