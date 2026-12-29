package dev.proxmark.pocket.tools

import dev.proxmark.pocket.FileStaging
import dev.proxmark.pocket.FileViewerKind
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Hostile and damaged files: nothing may throw, hang or move card bytes to another place. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VaultFuzzTest {
    private val root: File = Files.createTempDirectory("pm3-fuzz-").toFile()
    private val vault = CardVault(root)

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun file(name: String, bytes: ByteArray) =
        File(root, name).apply { parentFile!!.mkdirs(); writeBytes(bytes) }

    private fun file(name: String, text: String) = file(name, text.toByteArray())

    private val row = "000102030405060708090A0B0C0D0E0F"

    private fun seeds(): List<ByteArray> {
        val classic = ByteArray(1024).also { bytes ->
            byteArrayOf(0x04, 0x11, 0x22, 0x33, 0x04, 0x08, 0x04, 0x00).copyInto(bytes)
            val trailer = DumpInspector.parseHexBytes("FFFFFFFFFFFFFF078069FFFFFFFFFFFF", 16)!!
            for (sector in 0 until 16) trailer.copyInto(bytes, (sector * 4 + 3) * 16)
        }
        return listOf(
            classic,
            DumpInterop.toIcemanJson(classic)!!.toByteArray(),
            DumpInterop.toFlipperNfc(classic)!!.toByteArray(),
            DumpInterop.toMctText(classic)!!.toByteArray(),
            DumpInspector.toEmlString(classic).toByteArray(),
            "Filetype: Flipper RFID key\nKey type: H10301\nData: 01 02 03\n".toByteArray(),
            "{\"FileType\":\"mfu\",\"Card\":{\"Version\":\"0004040201000F03\"},\"blocks\":{\"0\":\"04112233\",\"1\":\"44556677\",\"2\":\"00000000\",\"3\":\"E1101200\"}}".toByteArray(),
            "# keys\nFFFFFFFFFFFF\nA0A1A2A3A4A5\n".toByteArray()
        )
    }

    @Test
    fun damagedFilesNeverThrow() {
        val random = Random(1)
        val seeds = seeds()
        val names = listOf(
            "x.bin", "hf-mf-04112233-dump.bin", "hf-mfu-0411-dump.bin", "lf-t55xx-dump.bin", "hf-mf-04112233-key.bin",
            "x.mfd", "x.eml", "x.json", "x.nfc", "x.mct", "x.rfid", "x.dic", "x.txt", "x.xml", "x"
        )
        val awkward = listOf("{", "}", "[", "\"", ":", "\n", "?", "-", "Block 4095: ", "+Sector: 39\n", "999999999999", "\u0000")
        repeat(1500) { round ->
            var bytes = seeds[random.nextInt(seeds.size)].copyOf()
            when (random.nextInt(6)) {
                0 -> bytes = bytes.copyOf(random.nextInt(bytes.size + 1))
                1 -> repeat(1 + random.nextInt(20)) {
                    if (bytes.isNotEmpty()) bytes[random.nextInt(bytes.size)] = random.nextInt().toByte()
                }
                2 -> bytes = random.nextBytes(listOf(0, 1, 9, 55, 56, 57, 60, 320, 384, 1024, 2139, 4096)[random.nextInt(12)])
                3 -> repeat(1 + random.nextInt(5)) {
                    val at = random.nextInt(bytes.size + 1)
                    bytes = bytes.copyOf(at) + awkward[random.nextInt(awkward.size)].toByteArray() + bytes.copyOfRange(at, bytes.size)
                }
                4 -> bytes = bytes + bytes
            }
            val name = names[random.nextInt(names.size)]
            val target = file(name, bytes)
            try {
                val detail = vault.open(target)
                VaultActions.forFile(detail.vaultFile).forEach { action ->
                    VaultActions.warnings(detail.vaultFile, action)
                    action.build(action.defaults) { n, _ -> File(root, n) }
                }
                detail.document?.let { document ->
                    document.formats.forEach { format -> document.export(format) }
                }
                vault.compare(target, file("other.bin", seeds[0]))
                DumpIntelligence.analyzeFile(target)
                DumpInterop.extractKeysFromFile(target)
                FileViewerKind.prettyJson(String(bytes))
            } catch (t: Throwable) {
                throw AssertionError("round $round, $name, ${bytes.size} bytes", t)
            }
            target.delete()
        }
    }

    @Test(timeout = 20_000)
    fun aRangeRepeatedThousandsOfTimesDoesNotHang() {
        val ranges = "0-999999999,".repeat(30_000)
        val parsed = DumpInterop.parseIcemanJsonDetailed(
            "{\"${DumpInterop.UNREAD_FIELD}\":\"$ranges\",\"blocks\":{\"4095\":\"$row$row\"}}"
        )!!
        assertEquals(parsed.bytes.size, parsed.unknown.size)
    }

    @Test
    fun aDamagedMctLineDoesNotMoveTheBlocksAfterIt() {
        val parsed = DumpInterop.parseMctDetailed("+Sector: 0\n${"11".repeat(16)}\n22\n${"33".repeat(16)}\n${"44".repeat(16)}")!!
        assertEquals(0x33, parsed.bytes[32].toInt())
        assertEquals(0x44, parsed.bytes[48].toInt())
        assertTrue((16 until 32).all { it in parsed.unknown })
    }

    @Test
    fun aClassicDumpWithAPageCountAtByteElevenStaysClassic() {
        for (size in listOf(320, 1024)) {
            val bytes = ByteArray(size)
            byteArrayOf(0x04, 0x11, 0x22, 0x33, 0x04, 0x08, 0x04, 0x00).copyInto(bytes)
            bytes[11] = ((size - 56) / 4 - 1).toByte()
            DumpInspector.parseHexBytes("FF078069", 4)!!.copyInto(bytes, 54)
            assertEquals(0, DumpInterop.mfuHeaderLength(bytes))
            assertEquals(DumpKind.MIFARE_CLASSIC, DumpType.identify("x.bin", bytes).kind)
        }
    }

    @Test
    fun aHugeFlipperKeyIsRefused() {
        val text = "Filetype: Flipper RFID key\nKey type: EM4100\nData: " + "AB ".repeat(2_000_000)
        assertNull(DumpInterop.parseFlipperRfid(text))
        assertNull(vault.open(file("big.rfid", text)).structured)
    }

    @Test
    fun editingADictionaryKeepsItsOtherBytes() {
        // a BOM, and a comment in Latin-1
        val original = byteArrayOf(-17, -69, -65) + "A0A1A2A3A4A5\n# caf".toByteArray() + byteArrayOf(-23) + "\n".toByteArray()
        val dictionary = file("dictionaries/mine.dic", original)
        assertEquals(listOf("A0A1A2A3A4A5"), KeyDictionaryStore.read(dictionary).keys)
        KeyDictionaryStore.addKeys(dictionary, "FFFFFFFFFFFF")
        assertArrayEquals(original + "FFFFFFFFFFFF\n".toByteArray(), dictionary.readBytes())
        assertTrue(KeyDictionaryStore.removeKey(dictionary, "A0A1A2A3A4A5"))
        assertEquals(listOf("FFFFFFFFFFFF"), KeyDictionaryStore.read(dictionary).keys)
    }

    @Test
    fun aVeryLongNameIsShortenedAndKeepsItsExtension() {
        val long = "a".repeat(400) + ".nfc"
        val first = vault.import("", long, byteArrayOf(1))
        val second = vault.import("", long, byteArrayOf(2))
        assertEquals("nfc", first.extension)
        assertEquals("nfc", second.extension)
        assertArrayEquals(byteArrayOf(1), first.readBytes())
        assertEquals("nfc", FileStaging.sanitizeFileName(long, "x").substringAfterLast('.'))
        assertEquals("SCAN.lua", ScriptLibrary.sanitizedScriptName("SCAN.LUA", ScriptKind.LUA))
        assertTrue(ScriptLibrary.sanitizedScriptName("s".repeat(400) + ".lua", ScriptKind.LUA).length < 200)
    }

    @Test
    fun hostileNamesStayInsideTheVault() {
        for (name in listOf("../../x.bin", "..", ".", "", "/etc/passwd", "a\u0000b.bin", "con;reboot.bin", "\u202Egnp.bin")) {
            val saved = vault.import("", name, byteArrayOf(1))
            assertEquals(name, root.canonicalFile, saved.canonicalFile.parentFile)
            assertTrue(saved.name, saved.name.all { it.isLetterOrDigit() || it in "._-" })
        }
    }

    @Test
    fun deeplyNestedJsonIsShownAsItIs() {
        val nested = "[".repeat(30_000) + "]".repeat(30_000)
        assertEquals(nested, FileViewerKind.prettyJson(nested))
    }
}
