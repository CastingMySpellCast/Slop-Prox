package dev.proxmark.pocket.tools

import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A damaged dump the editor opens must save to a file that reads back as the same card, gaps included. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DumpRoundTripFuzzTest {
    private val root: File = Files.createTempDirectory("pm3-roundtrip-").toFile()
    private val vault = CardVault(root)

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun classic() = ByteArray(1024).also { bytes ->
        byteArrayOf(0x04, 0x11, 0x22, 0x33, 0x04, 0x08, 0x04, 0x00).copyInto(bytes)
        val trailer = DumpInspector.parseHexBytes("FFFFFFFFFFFFFF078069FFFFFFFFFFFF", 16)!!
        for (sector in 0 until 16) trailer.copyInto(bytes, (sector * 4 + 3) * 16)
    }

    private fun seeds(): List<Pair<String, ByteArray>> {
        val card = classic()
        val gaps = (64 until 96).toSet() + (112 + 48 until 112 + 54).toSet()
        val ntag = ByteArray(180) { it.toByte() }.also {
            byteArrayOf(0x04, 0x11, 0x22, (0x88 xor 0x04 xor 0x11 xor 0x22).toByte(), 1, 2, 3, 4, 4).copyInto(it)
        }
        val header = ByteArray(56) { (it + 1).toByte() }.also { it[11] = 44 }
        fun text(value: String?) = value!!.toByteArray()
        return listOf(
            "hf-mf-04112233-dump.bin" to card,
            "a.json" to text(DumpInterop.toIcemanJson(card, unknown = gaps)),
            "a.nfc" to text(DumpInterop.toFlipperNfc(card, gaps)),
            "a.mct" to text(DumpInterop.toMctText(card, gaps)),
            "hf-mf-04112233-dump.eml" to text(DumpInspector.toEmlString(card)),
            "hf-mfu-0411-dump.bin" to header + ntag,
            "u.json" to text(DumpInterop.toIcemanJson(ntag, header, setOf(100, 101), kind = DumpKind.MIFARE_ULTRALIGHT)),
            "u.nfc" to text(DumpInterop.toFlipperNfc(ntag, setOf(100), header, DumpKind.MIFARE_ULTRALIGHT)),
            "lf-t55xx-dump.bin" to ByteArray(48) { it.toByte() }
        )
    }

    /** A file that went through another computer's editor: a byte order mark, other line ends. */
    @Test
    fun aByteOrderMarkAndOtherLineEndsChangeNothing() {
        for ((name, seed) in seeds()) {
            if (name.endsWith(".bin")) continue
            val plain = DumpDocument.load(File(root, name).apply { writeBytes(seed) })!!
            val text = String(seed)
            for ((label, variant) in listOf(
                "BOM" to "\uFEFF$text",
                "CRLF" to "\uFEFF" + text.replace("\n", "\r\n"),
                "CR" to text.replace("\n", "\r"),
                "trailing blank" to text.replace("\n", " \t\n") + "\n\n"
            )) {
                val file = File(root, name).apply { writeText(variant) }
                val read = DumpDocument.load(file) ?: throw AssertionError("$name with $label did not open")
                assertEquals("$name $label", plain.kind, read.kind)
                assertArrayEquals("$name $label", plain.bytes, read.bytes)
                assertEquals("$name $label", plain.unknown, read.unknown)
            }
        }
    }

    private fun mutate(random: Random, seed: ByteArray): ByteArray {
        var bytes = seed.copyOf()
        val pieces = listOf("?", "-", "0", "F", " ", "\n", "\r\n", "Block 7: ", "Page 3: ", "+Sector: 2\n", "\"", "#", "\uFEFF")
        repeat(1 + random.nextInt(4)) {
            val at = if (bytes.isEmpty()) 0 else random.nextInt(bytes.size)
            bytes = when (random.nextInt(5)) {
                0 -> bytes.copyOf(at)
                1 -> bytes.also { if (it.isNotEmpty()) it[at] = pieces.random(random).toByteArray()[0] }
                2 -> bytes.copyOf(at) + pieces.random(random).toByteArray() + bytes.copyOfRange(at, bytes.size)
                3 -> bytes.copyOf(at) + bytes.copyOfRange(minOf(bytes.size, at + random.nextInt(1, 70)), bytes.size)
                else -> bytes.copyOf(at) + bytes.copyOfRange(maxOf(0, at - random.nextInt(1, 70)), bytes.size)
            }
        }
        return bytes
    }

    @Test
    fun aSavedDumpReadsBackAsTheSameCard() {
        val random = Random(21)
        val seeds = seeds()
        var opened = 0
        repeat(2500) { round ->
            val (name, seed) = seeds[round % seeds.size]
            val source = File(root, name).apply { writeBytes(if (round < seeds.size) seed else mutate(random, seed)) }
            val document = DumpDocument.load(source) ?: return@repeat
            val data = document.export(document.sourceFormat) ?: return@repeat
            opened++
            val label = "round $round, $name"
            val saved = File(root, "saved").apply { mkdirs() }.resolve(name).apply { writeBytes(data) }
            val again = DumpDocument.load(saved, DumpIdentity(document.kind, IdentitySource.FILE_NAME))
                ?: throw AssertionError("$label cannot be read back")
            if (document.hidesUnknown(document.sourceFormat)) return@repeat
            // bytes the source never read are filled in on the way out and stay unread
            val known = { d: DumpDocument -> d.bytes.indices.filter { it !in document.unknown }.map { d.bytes[it] }.toByteArray() }
            assertEquals(label, document.bytes.size, again.bytes.size)
            assertArrayEquals(label, known(document), known(again))
            assertEquals(label, document.unknown, again.unknown)
            // byte 11 counts the pages, and the save corrects it
            fun header(d: DumpDocument) = d.mfuHeader?.copyOf()?.also { it[11] = 0 }
            assertArrayEquals(label, header(document), header(again))
        }
        check(opened > 500) { "only $opened of the files opened" }
        vault.list()
    }
}
