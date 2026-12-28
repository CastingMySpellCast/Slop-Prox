package dev.proxmark.pocket.nfc

import android.nfc.Tag
import android.os.Bundle
import dev.proxmark.pocket.HostPm3Launcher
import dev.proxmark.pocket.PhoneNfcScanner
import dev.proxmark.pocket.nfc.FakeClassicCard.Companion.TRANSPORT
import dev.proxmark.pocket.nfc.FakeClassicCard.Companion.hex
import dev.proxmark.pocket.tools.DumpDocument
import dev.proxmark.pocket.tools.DumpInterop
import dev.proxmark.pocket.tools.DumpKind
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** Robolectric only provides org.json here. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneCardOpsTest {
    private val root: File = Files.createTempDirectory("phone-card-test-").toFile()

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private val factory = listOf(hex("FFFFFFFFFFFF"), hex("A0A1A2A3A4A5"))

    /** A 1K dump with its own data, keys `11../22..` in sector 1 and transport bits everywhere. */
    private fun dump(): ByteArray {
        val bytes = FakeClassicCard.blank(16)
        hex("CAFEBABE" + "%02X".format(0xCA xor 0xFE xor 0xBA xor 0xBE) + "0804006263646566676869").copyInto(bytes)
        for (block in 1 until 64) {
            if (block % 4 != 3) ByteArray(16) { block.toByte() }.copyInto(bytes, block * 16)
        }
        hex("111111111111" + TRANSPORT + "222222222222").copyInto(bytes, 7 * 16)
        return bytes
    }

    private fun plan(
        dump: ByteArray,
        unknown: Set<Int> = emptySet(),
        block0: Boolean = false,
        trailers: Boolean = false,
        irreversible: Boolean = false,
        uidLength: Int = 4
    ) = ClassicWritePlan(dump, unknown, block0, trailers, irreversible, uidLength, factory)

    @Test
    fun aPlainWriteTouchesOnlyDataBlocks() {
        val card = FakeClassicCard()
        val report = ClassicWriter.write(card, plan(dump()))
        assertTrue(report.failed.toString(), report.ok)
        assertTrue(card.writes.none { it == 0 || it % 4 == 3 })
        assertEquals(47, card.writes.size)
        assertArrayEquals(ByteArray(16) { 5 }, card.block(5))
        assertArrayEquals(FakeClassicCard.blank(16).copyOf(16), card.block(0))
        assertEquals("not requested", report.block0)
    }

    @Test
    fun blockZeroIsWrittenLastAndTheTrailersWithIt() {
        val card = FakeClassicCard(magic = true)
        val report = ClassicWriter.write(card, plan(dump(), block0 = true, trailers = true))
        assertTrue(report.failed.toString(), report.ok)
        assertEquals("written", report.block0)
        // Sector 0 comes last because the phone cannot authenticate the card once its UID has changed.
        assertEquals(listOf(1, 2, 0, 3), card.writes.takeLast(4))
        assertArrayEquals(dump().copyOf(16), card.block(0))
        assertArrayEquals(hex("111111111111" + TRANSPORT + "222222222222"), card.block(7))
    }

    @Test
    fun aBlockZeroThatWouldBrickTheCardIsNotWritten() {
        val wrongCheck = dump().also { it[4] = 0 }
        for ((bytes, uidLength) in listOf(dump() to 7, wrongCheck to 4)) {
            val card = FakeClassicCard(magic = true)
            val report = ClassicWriter.write(card, plan(bytes, block0 = true, uidLength = uidLength))
            assertFalse(0 in card.writes)
            assertTrue(report.block0, report.block0.startsWith("skipped"))
            assertTrue(1 in card.writes)
        }
        // SAK with the cascade bit, and the cascade tag as first UID byte.
        assertNotNull(ClassicWriter.block0Problem(dump().also { it[5] = 0x0C }, emptySet(), 4))
        val cascade = dump().also {
            it[0] = 0x88.toByte()
            it[4] = (0x88 xor 0xFE xor 0xBA xor 0xBE).toByte()
        }
        assertNotNull(ClassicWriter.block0Problem(cascade, emptySet(), 4))
        assertNotNull(ClassicWriter.block0Problem(dump(), setOf(12), 4))
        assertNull(ClassicWriter.block0Problem(dump(), emptySet(), 4))
    }

    @Test
    fun aCardThatIsNotMagicReportsThatBlockZeroFailed() {
        val card = FakeClassicCard(magic = false)
        val report = ClassicWriter.write(card, plan(dump(), block0 = true))
        assertFalse(report.ok)
        assertEquals(listOf(0), report.failed.map { it.block })
        assertTrue(report.block0, "Gen2" in report.block0)
        assertTrue(2 in card.writes)
    }

    @Test
    fun aBlockZeroTheCardDidNotTakeIsAFailure() {
        val card = FakeClassicCard(magic = true).also { it.keepsBlock0 = true }
        val report = ClassicWriter.write(card, plan(dump(), block0 = true))
        assertFalse(report.ok)
        assertEquals(listOf(0), report.failed.map { it.block })
        assertFalse(0 in report.written)
        assertTrue(report.block0, report.block0.startsWith("failed"))
    }

    @Test
    fun whatADumpWithoutMarkersNeverReadIsNotWrittenAsZeros() {
        assertNotNull(ClassicWriter.block0Problem(ByteArray(1024), emptySet(), 4))
        // A file with nothing to say which bytes are missing: sectors 0 and 5 are all zero.
        val gaps = dump().also {
            it.fill(0, 0, 4 * 16)
            it.fill(0, 20 * 16, 24 * 16)
        }
        val card = FakeClassicCard(magic = true)
        card.setBlock(1, ByteArray(16) { 0x11 })
        card.setBlock(20, ByteArray(16) { 0x7E })
        val report = ClassicWriter.write(card, plan(gaps, block0 = true, trailers = true))
        assertArrayEquals(FakeClassicCard.blank(16).copyOf(16), card.block(0))
        assertArrayEquals(ByteArray(16) { 0x11 }, card.block(1))
        assertArrayEquals(ByteArray(16) { 0x7E }, card.block(20))
        assertTrue(report.skipped.map { it.block }.containsAll(listOf(0, 1, 2, 3, 20, 21, 22, 23)))
        assertTrue(report.block0, report.block0.startsWith("skipped"))

        // Only the trailer is missing: the data that was read is still written.
        val other = FakeClassicCard()
        ClassicWriter.write(other, plan(dump().also { it.fill(0, 23 * 16, 24 * 16) }))
        assertTrue(other.writes.containsAll(listOf(20, 21, 22)))
    }

    @Test
    fun applyingATrailerDoesNotMakeAnUnreadKeyReal() {
        val trailer = 7 * 16
        val keyB = (trailer + 10 until trailer + 16).toSet()
        val source = dump().also { it.fill(0, trailer + 10, trailer + 16) }
        val document = DumpDocument("card.bin", DumpKind.MIFARE_CLASSIC, source, unknown = keyB)
        // Only Key A was changed, and the editor applies the trailer as a whole.
        val keyA = source.copyOf().also { hex("333333333333").copyInto(it, trailer) }
        val edited = document.edited(keyA, trailer until trailer + 16)
        assertEquals(keyB, edited.unknown)
        val card = FakeClassicCard()
        ClassicWriter.write(card, plan(edited.bytes, edited.unknown, trailers = true))
        assertFalse(7 in card.writes)

        val both = keyA.copyOf().also { hex("444444444444").copyInto(it, trailer + 10) }
        assertTrue(edited.edited(both, trailer until trailer + 16).unknown.isEmpty())
    }

    @Test
    fun aMissingKeyIsNotSearchedAgainForEveryRefusedBlock() {
        val card = FakeClassicCard()
        // Sector 1 can be read but not written, and its Key B is not in the list.
        card.setTrailer(1, "FFFFFFFFFFFF", "0F078F69", "0123456789AB")
        val many = factory + List(200) { i -> ByteArray(6) { if (it == 5) i.toByte() else 0x5A } }
        val report = ClassicWriter.write(
            card, ClassicWritePlan(dump(), writeBlock0 = false, writeTrailers = false, targetUidLength = 4, keys = many)
        )
        assertEquals(listOf(4, 5, 6), report.failed.map { it.block })
        assertTrue("${card.authentications}", card.authentications < 300)
    }

    @Test
    fun unreadBytesAreNeverWrittenAsZeros() {
        val card = FakeClassicCard()
        card.setBlock(5, ByteArray(16) { 0x7E })
        val unknown = (5 * 16 until 5 * 16 + 1).toSet() + (7 * 16 + 10 until 8 * 16)
        val report = ClassicWriter.write(card, plan(dump(), unknown, trailers = true))
        assertArrayEquals(ByteArray(16) { 0x7E }, card.block(5))
        assertArrayEquals(hex("FFFFFFFFFFFF" + TRANSPORT + "FFFFFFFFFFFF"), card.block(7))
        assertEquals(setOf(5, 7), report.skipped.map { it.block }.toSet())
    }

    @Test
    fun trailersThatLockOrBrickNeedPermission() {
        // Trailer condition 111: neither the keys nor the access bits can be changed afterwards.
        val locking = dump().also { hex("77878869").copyInto(it, 7 * 16 + 6) }
        assertNotNull(ClassicWriter.trailerProblem(locking.copyOfRange(7 * 16, 8 * 16), false))
        val card = FakeClassicCard()
        val refused = ClassicWriter.write(card, plan(locking, trailers = true))
        assertFalse(7 in card.writes)
        assertEquals(listOf(7), refused.skipped.map { it.block })

        val broken = dump().also { hex("FFFFFF69").copyInto(it, 7 * 16 + 6) }
        val other = FakeClassicCard()
        ClassicWriter.write(other, plan(broken, trailers = true, irreversible = true))
        assertFalse("invalid complements are never written", 7 in other.writes)
    }

    @Test
    fun aBlockThatOnlyKeyBMayWriteIsWrittenWithKeyB() {
        val card = FakeClassicCard()
        // Data blocks 110 (write with B only), trailer 011.
        card.setTrailer(2, "FFFFFFFFFFFF", "08778F69", "B0B1B2B3B4B5")
        val report = ClassicWriter.write(
            card, ClassicWritePlan(dump(), writeBlock0 = false, writeTrailers = false, targetUidLength = 4,
                keys = factory + listOf(hex("B0B1B2B3B4B5")))
        )
        assertTrue(report.failed.toString(), report.ok)
        assertTrue(card.writes.containsAll(listOf(8, 9, 10)))
    }

    @Test
    fun sizesMustMatchAndARemovedCardStopsTheWrite() {
        val small = FakeClassicCard(sectorCount = 5)
        val refused = ClassicWriter.write(small, plan(dump()))
        assertNotNull(refused.refusal)
        assertTrue(small.writes.isEmpty())
        assertNull(ClassicWriter.sizeProblem(1024, 1152))

        val card = FakeClassicCard().also { it.leaveAfter = 30 }
        val report = ClassicWriter.write(card, plan(dump()))
        assertTrue(report.cardGone)
        assertFalse(report.ok)
    }

    @Test
    fun aFullReadRecoversBothKeys() {
        val card = FakeClassicCard(image = dump())
        val result = ClassicDumper.dump(card, factory + listOf(hex("111111111111")), exhaustiveKeyB = false)
        assertTrue(result.unknown.toString(), result.unknown.isEmpty())
        // Key B is readable under the transport bits, so it is copied from the trailer.
        assertArrayEquals(dump(), result.bytes)
        assertEquals(16, result.sectorsRead)
        assertArrayEquals(hex("222222222222"), result.keyFile().copyOfRange(16 * 6 + 6, 16 * 6 + 12))
    }

    @Test
    fun whatCannotBeReadIsMarkedAndMissingKeysAreFf() {
        val card = FakeClassicCard(image = dump())
        // Sector 3: keys not in the dictionary.
        card.setTrailer(3, "0123456789AB", TRANSPORT, "BA9876543210")
        // Sector 4: access 011 trailer, Key B unreadable and unknown.
        card.setTrailer(4, "FFFFFFFFFFFF", "7F078869", "C0C1C2C3C4C5")
        val result = ClassicDumper.dump(card, factory + listOf(hex("111111111111")), exhaustiveKeyB = false)
        val sector3 = (12 * 16 until 16 * 16).toSet()
        val keyB4 = (19 * 16 + 10 until 20 * 16).toSet()
        assertEquals(sector3 + keyB4, result.unknown)
        assertFalse(result.completed[3])
        assertTrue(result.completed[4])
        val keys = result.keyFile()
        assertArrayEquals(hex("FFFFFFFFFFFF"), keys.copyOfRange(3 * 6, 4 * 6))
        assertArrayEquals(hex("FFFFFFFFFFFF"), keys.copyOfRange(16 * 6 + 4 * 6, 16 * 6 + 5 * 6))
    }

    @Test
    fun blocksOnlyKeyBMayReadAreReadWithKeyB() {
        val card = FakeClassicCard(image = dump())
        // Data blocks 011 (B only), trailer 011.
        card.setTrailer(2, "FFFFFFFFFFFF", "0F00FF69", "B0B1B2B3B4B5")
        val result = ClassicDumper.dump(
            card, factory + listOf(hex("111111111111"), hex("B0B1B2B3B4B5")), exhaustiveKeyB = true
        )
        assertTrue(result.unknown.toString(), result.unknown.none { it in 8 * 16 until 12 * 16 })
        assertArrayEquals(ByteArray(16) { 9 }, result.bytes.copyOfRange(9 * 16, 10 * 16))
    }

    @Test
    fun fastModeStillFindsAKeyThatTheBlocksNeed() {
        val dictionary = factory + hex("112233445566")
        // A custom Key A, and the factory Key B that the card lets nobody use.
        val customA = FakeClassicCard()
        for (sector in 0 until 16) customA.setTrailer(sector, "112233445566", TRANSPORT, "FFFFFFFFFFFF")
        // Data that only Key B may read, with a custom Key B.
        val onlyB = FakeClassicCard()
        for (sector in 0 until 16) onlyB.setTrailer(sector, "FFFFFFFFFFFF", "7870F869", "112233445566")
        for (card in listOf(customA, onlyB)) {
            val result = ClassicDumper.dump(card, dictionary, exhaustiveKeyB = false)
            assertEquals(16, result.sectorsRead)
            assertTrue(result.unknown.toString(), result.unknown.isEmpty())
        }
    }

    @Test
    fun aReadResumesWhereTheCardLeftAndSavesNeverOverwrite() {
        val card = FakeClassicCard(image = dump()).also { it.leaveAfter = 40 }
        val dictionary = factory + listOf(hex("111111111111"))
        val first = ClassicDumper.dump(card, dictionary, exhaustiveKeyB = false)
        assertNotNull(first.goneAt)
        assertTrue(first.anythingRead)

        val saved = PhoneDumpFiles.saveClassic(root, "DEADBEEF", "08", "0400", first)
        assertEquals("hf-mf-DEADBEEF-phone-partial.json", saved.dump!!.name)
        val parsed = DumpInterop.parseIcemanJsonDetailed(saved.dump!!.readText())!!
        assertEquals(first.unknown, parsed.unknown)
        assertArrayEquals(first.bytes, parsed.bytes)
        assertTrue(saved.dump!!.readText().contains("??"))

        card.leaveAfter = -1
        val second = ClassicDumper.dump(card, dictionary, false, first.resumeState("DEADBEEF"))
        assertTrue(second.unknown.toString(), second.unknown.isEmpty())
        assertArrayEquals(dump(), second.bytes)

        val full = PhoneDumpFiles.saveClassic(root, "DEADBEEF", "08", "0400", second)
        assertEquals("hf-mf-DEADBEEF-phone-dump.bin", full.dump!!.name)
        val again = PhoneDumpFiles.saveClassic(root, "DEADBEEF", "08", "0400", second)
        assertEquals("hf-mf-DEADBEEF-phone-dump-001.bin", again.dump!!.name)
    }

    @Test
    fun theClientStopsLoadingAPartialDumpAtTheFirstUnreadBlock() {
        val card = FakeClassicCard(image = dump())
        card.setTrailer(3, "0123456789AB", TRANSPORT, "BA9876543210")
        val result = ClassicDumper.dump(card, factory + listOf(hex("111111111111")), false)
        val file = PhoneDumpFiles.saveClassic(root, "DEADBEEF", "08", "0400", result).dump!!
        val output = client("hf mf view -f ${file.absolutePath}")
        // Sector 2 is shown; sector 3 was never read, so the client gets nothing from there on.
        assertTrue(output, output.contains("0A 0A 0A 0A"))
        assertFalse(output, output.contains("0C 0C 0C 0C"))
    }

    private fun client(command: String): String {
        val launcher = HostPm3Launcher(root)
        assumeTrue(launcher.unavailableReason ?: "", launcher.unavailableReason == null)
        val process = launcher.startTool("proxmark3", listOf("-c", command), 160, emptyMap())
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor(30, TimeUnit.SECONDS)
        return output.replace(Regex("\u001B\\[[0-9;]*m"), "")
    }

    // Type 2

    private fun ntagDump(auth0: Int = 0xFF, access: Int = 0, password: String = "00000000"): ByteArray {
        val bytes = ByteArray(45 * 4)
        FakeType2Card().memory.copyInto(bytes, 0, 0, 12)
        for (page in 3 until 45) ByteArray(4) { page.toByte() }.copyInto(bytes, page * 4)
        hex("04000000").copyInto(bytes, 41 * 4)
        bytes[41 * 4 + 3] = auth0.toByte()
        byteArrayOf(access.toByte(), 0, 0, 0).copyInto(bytes, 42 * 4)
        hex(password).copyInto(bytes, 43 * 4)
        hex("80800000").copyInto(bytes, 44 * 4)
        return bytes
    }

    @Test
    fun partsAreIdentifiedWithAndWithoutGetVersion() {
        assertEquals("NTAG213", Type2Ops.identify(FakeType2Card()).name)
        assertEquals(48, Type2Ops.identify(FakeType2Card(48, null, ultralightC = true)).layout?.pages)
        assertEquals(16, Type2Ops.identify(FakeType2Card(16, null)).layout?.pages)
        assertEquals(42, Type2Ops.identify(FakeType2Card(42, null)).layout?.pages)
        assertEquals(35, Type2Ops.identify(FakeType2Card(41, null)).layout?.userLast)
        assertEquals("NTAG212", PhoneNfcProtocol.parseGetVersion(hex("0004040101000E03"))!!.chipName)
        assertEquals(0, PhoneNfcProtocol.parseGetVersion(hex("0099040201000F03"))!!.totalPages)
    }

    @Test
    fun aCopyWritesUserPagesOnly() {
        val card = FakeType2Card()
        val report = Type2Ops.write(card, Type2WritePlan(ntagDump()))
        assertTrue(report.failed.toString(), report.ok)
        assertEquals((4..39).toList(), card.writes)
        assertTrue(report.notes.any { "Page 3" in it })

        val small = FakeType2Card(16, null)
        val cut = Type2Ops.write(small, Type2WritePlan(ntagDump()))
        assertEquals((4..15).toList(), small.writes)
        assertTrue(cut.notes.toString(), cut.notes.any { "16..39" in it })

        val unread = FakeType2Card()
        Type2Ops.write(unread, Type2WritePlan(ntagDump(), unknown = setOf(10 * 4)))
        assertFalse(10 in unread.writes)
    }

    @Test
    fun aCopyThatDoesNotFitOrIsNotWholeIsNotReportedAsAFullOne() {
        // User pages 16..39 have nowhere to go on a 16-page tag.
        val cut = Type2Ops.write(FakeType2Card(16, null), Type2WritePlan(ntagDump()))
        assertEquals((16..39).toList(), cut.leftOut)
        assertFalse(cut.ok)

        // The same 45 pages under an NTAG215 header are the start of a longer tag, user memory throughout.
        val longer = Type2Ops.write(FakeType2Card(), Type2WritePlan(ntagDump(), version = hex("0004040201001103")))
        assertEquals((40..44).toList(), longer.leftOut)
        assertFalse(longer.ok)

        // A read that stopped at a protected page: all of it is written, and the rest is listed as not read.
        val card = FakeType2Card()
        val partial = Type2Ops.write(card, Type2WritePlan(ntagDump().copyOf(18 * 4), version = hex("0004040201000F03")))
        assertEquals((4..17).toList(), card.writes)
        assertEquals((18..39).toList(), partial.skipped.map { it.page })
        assertTrue(partial.ok)
    }

    @Test
    fun anUltralightCDumpMadeWithoutItsKeyIsCopiedUpToTheLastUserPage() {
        val source = FakeType2Card(48, null, ultralightC = true)
        for (page in 4 until 40) ByteArray(4) { page.toByte() }.copyInto(source.memory, page * 4)
        val dump = Type2Ops.dump(source, null)
        assertEquals(44, dump.pages.size / 4)
        val target = FakeType2Card(48, null, ultralightC = true)
        val report = Type2Ops.write(target, Type2WritePlan(dump.pages, version = dump.header.copyOf(8)))
        assertTrue(report.failed.toString(), report.ok)
        assertEquals((4..39).toList(), target.writes)
        assertArrayEquals(source.page(39), target.page(39))
    }

    @Test
    fun aReadCutShortOnATagWithoutAVersionIsCopiedWholeAndTheRestIsListed() {
        // A phone read of a read-protected Ultralight C: its header names no chip, only the length is left.
        for (pages in listOf(16, 20, 28, 41)) {
            val source = FakeType2Card(48, null, ultralightC = true).also { it.auth0 = pages; it.protectReads = true }
            for (page in 4 until 40) ByteArray(4) { page.toByte() }.copyInto(source.memory, page * 4)
            val dump = Type2Ops.dump(source, null)
            assertEquals(pages, dump.pages.size / 4)
            val target = FakeType2Card(48, null, ultralightC = true)
            val report = Type2Ops.write(target, Type2WritePlan(dump.pages, version = dump.header.copyOf(8)))
            assertEquals("$pages pages read", (4..minOf(39, pages - 1)).toList(), target.writes)
            if (pages == 16) {
                // As long as a whole Ultralight, so it is only noted.
                assertTrue(report.notes.toString(), report.notes.any { "16..39" in it })
                assertTrue(report.skipped.isEmpty())
            } else {
                assertEquals("$pages pages read", (pages..39).toList(), report.skipped.map { it.page })
            }
        }
        // On a tag that cannot take what was read, the pages are missed, not taken for configuration.
        val small = Type2Ops.write(FakeType2Card(16, null), Type2WritePlan(ByteArray(20 * 4), version = ByteArray(8)))
        assertEquals((16..19).toList(), small.leftOut)
        // A whole Ultralight copied to another has nothing to report.
        val whole = Type2Ops.write(FakeType2Card(16, null), Type2WritePlan(ByteArray(16 * 4), version = ByteArray(8)))
        assertTrue(whole.notes.toString(), whole.ok && whole.notes.isEmpty() && whole.skipped.isEmpty())
    }

    @Test
    fun figureSizedFilesFitAnNtag215AndATagsOwnLastPagesAreNotMissed() {
        // 532 bytes: an NTAG215 without PWD and PACK. 572: all of it with a signature after.
        for (size in listOf(532, 572)) {
            val target = FakeType2Card(135, "0004040201001103")
            val report = Type2Ops.write(target, Type2WritePlan(ByteArray(size) { it.toByte() }))
            assertTrue("$size bytes: ${report.leftOut}", report.ok)
            assertEquals((4..129).toList(), target.writes)
        }
        // 43 pages with no header, on an Ultralight C: past page 39 are its own lock and counter pages.
        val ulc = Type2Ops.write(FakeType2Card(48, null, ultralightC = true), Type2WritePlan(ByteArray(43 * 4)))
        assertTrue("${ulc.leftOut}", ulc.ok)
        // A tag with less user memory than the file holds still misses the rest.
        val small = Type2Ops.write(FakeType2Card(), Type2WritePlan(ByteArray(572)))
        assertEquals((40..129).toList(), small.leftOut)
    }

    @Test
    fun aTagThatCouldNotBeIdentifiedIsNotCalledTooSmall() {
        // An NTAG213 that loses both version replies, and a 45-page tag that has none.
        val genuine = FakeType2Card()
        var unanswered = 2
        val flaky = object : RawCard by genuine {
            override fun transceive(command: ByteArray): ByteArray? =
                if (command[0] == 0x60.toByte() && command.size == 1 && unanswered-- > 0) null else genuine.transceive(command)
        }
        for (card in listOf(flaky, FakeType2Card(45, null))) {
            val report = Type2Ops.write(card, Type2WritePlan(ntagDump()))
            assertEquals((4..15).toList(), report.written)
            assertFalse(report.ok)
            val headline = PhoneNfcOperations.type2Headline(report)
            assertTrue(headline, "could not be identified" in headline && "too small" !in headline)
            assertTrue(report.notes.toString(), report.notes.none { "holds user pages" in it })
        }
        // A tag known to be small still is one.
        val small = PhoneNfcOperations.type2Headline(Type2Ops.write(FakeType2Card(16, null), Type2WritePlan(ntagDump())))
        assertTrue(small, "too small for pages 16..39" in small)
    }

    @Test
    fun aPasswordIsNotSavedWhereACopyWouldTakeItForUserData() {
        // An NTAG212 that loses both version replies reads like any 41-page tag without a version.
        val tag = FakeType2Card(41, "0004040101000E03").also { it.password = hex("A1B2C3D4") }
        var unanswered = 2
        val flaky = object : RawCard by tag {
            override fun transceive(command: ByteArray): ByteArray? =
                if (command[0] == 0x60.toByte() && command.size == 1 && unanswered-- > 0) null else tag.transceive(command)
        }
        val dump = Type2Ops.dump(flaky, hex("A1B2C3D4"))
        assertTrue(dump.complete)
        val target = FakeType2Card()
        Type2Ops.write(target, Type2WritePlan(dump.pages, version = dump.header.copyOf(8)))
        assertArrayEquals(ByteArray(4), target.page(39))
    }

    @Test
    fun aLostVersionReplyDoesNotPutUserDataOnAConfigurationPage() {
        for (lost in 1..2) {
            // An NTAG212: user pages end at 35, and configuration starts right after.
            val card = FakeType2Card(41, "0004040101000E03")
            var unanswered = lost
            val phone = object : RawCard by card {
                override fun transceive(command: ByteArray): ByteArray? =
                    if (command[0] == 0x60.toByte() && command.size == 1 && unanswered-- > 0) null else card.transceive(command)
            }
            Type2Ops.write(phone, Type2WritePlan(ntagDump()))
            assertEquals("replies lost: $lost", (4..35).toList(), card.writes)
        }
    }

    @Test
    fun configurationPagesAreWrittenOnlyWhenTheyCannotLockTheTag() {
        val card = FakeType2Card()
        val report = Type2Ops.write(card, Type2WritePlan(ntagDump(auth0 = 4, password = "A1B2C3D4"), includeConfigPages = true))
        assertTrue(report.failed.toString(), report.ok)
        // PWD, PACK, CFG1, CFG0: protection is switched on last.
        assertEquals(listOf(43, 44, 42, 41), card.writes.takeLast(4))
        assertFalse(card.writes.any { it < 4 || it == 40 })

        val noPassword = FakeType2Card()
        val withheld = Type2Ops.write(noPassword, Type2WritePlan(ntagDump(auth0 = 4), includeConfigPages = true))
        assertFalse(noPassword.writes.any { it == 41 || it == 43 || it == 44 })
        assertEquals(setOf(41, 43, 44), withheld.skipped.map { it.page }.toSet())

        for (access in listOf(0x40, 0x03)) {
            val locking = FakeType2Card()
            Type2Ops.write(locking, Type2WritePlan(ntagDump(access = access), includeConfigPages = true))
            assertFalse(42 in locking.writes)
        }

        val other = FakeType2Card(135, "0004040201001103")
        val mismatch = Type2Ops.write(other, Type2WritePlan(ntagDump(), includeConfigPages = true))
        assertEquals((4..39).toList(), other.writes)
        assertTrue(mismatch.notes.any { "Configuration pages" in it })
    }

    @Test
    fun aWrongPasswordWritesNothingAndIsTriedOnce() {
        val card = FakeType2Card().also { it.password = hex("12345678"); it.auth0 = 4 }
        val report = Type2Ops.write(card, Type2WritePlan(ntagDump(), password = hex("00000000")))
        assertNotNull(report.refusal)
        assertTrue(card.writes.isEmpty())
        assertEquals(1, card.failedPasswords)
    }

    @Test
    fun aProtectedReadStopsAtTheBoundaryWithoutMixingPagesUp() {
        val card = FakeType2Card().also {
            ntagDump().copyInto(it.memory, 12, 12)
            it.password = hex("A1B2C3D4")
            it.auth0 = 18
            it.protectReads = true
        }
        val partial = Type2Ops.dump(card, null)
        assertFalse(partial.complete)
        assertEquals(18, partial.pages.size / 4)
        assertArrayEquals(card.memory.copyOf(18 * 4), partial.pages)
        val partialFile = PhoneDumpFiles.saveType2(root, "04112233445566", partial)!!
        assertEquals("hf-mfu-04112233445566-phone-partial.bin", partialFile.name)

        val full = Type2Ops.dump(card, hex("A1B2C3D4"))
        assertTrue(full.complete)
        assertEquals(45, full.pages.size / 4)
        assertArrayEquals(hex("A1B2C3D4"), full.pages.copyOfRange(43 * 4, 44 * 4))
        val file = full.file()
        assertEquals(56, DumpInterop.mfuHeaderLength(file))
        assertEquals(44, file[11].toInt())
        assertArrayEquals(hex("0004040201000F03"), file.copyOf(8))
        assertArrayEquals(ByteArray(32) { 0x5A }, file.copyOfRange(12, 44))
    }

    @Test
    fun rolloverInTheLastPagesAndAProtectedFirstPageAreNotMistaken() {
        val old = FakeType2Card(16, null).also { it.auth0 = 14; it.protectReads = true }
        val result = Type2Ops.dump(old, null)
        assertEquals(14, result.pages.size / 4)
        assertFalse(result.complete)

        val closed = FakeType2Card().also { it.auth0 = 0; it.protectReads = true }
        val nothing = Type2Ops.dump(closed, null)
        assertFalse("the tag is still there", nothing.cardGone)
        assertEquals(0, nothing.pages.size)
        assertNull(PhoneDumpFiles.saveType2(root, "04", nothing))

        val leaving = FakeType2Card().also { it.leaveAfter = 6 }
        val cut = Type2Ops.dump(leaving, null)
        assertTrue(cut.cardGone)
        assertArrayEquals(leaving.memory.copyOf(cut.pages.size), cut.pages)
    }

    // ISO 15693

    @Test
    fun iso15693DumpsLoadInTheClientAndGapsStayOutOfTheImage() {
        val tag = FakeVicinityTag()
        val whole = Iso15693Ops.dump(tag, tag.uid)
        assertTrue(whole.complete)
        assertEquals(28, whole.leading)
        val file = PhoneDumpFiles.saveIso15693(root, "E004334455667788", whole)!!
        assertEquals("hf-15-E004334455667788-phone-dump.json", file.name)
        val parsed = DumpInterop.parseIcemanJsonDetailed(file.readText())!!
        assertEquals(28 * 4, parsed.bytes.size)

        val gap = FakeVicinityTag().also { it.refused += 5 }
        val partial = Iso15693Ops.dump(gap, gap.uid)
        assertFalse(partial.complete)
        assertEquals(5, partial.leading)
        assertEquals(27, partial.blocks.size)
        assertTrue(PhoneDumpFiles.saveIso15693(root, "E0", partial)!!.name.contains("partial"))

        val silent = FakeVicinityTag(blockCount = 8, reportsSize = false)
        val probed = Iso15693Ops.dump(silent, silent.uid)
        assertEquals(8, probed.leading)
        assertTrue(probed.complete)

        val unreadable = FakeVicinityTag().also { it.refused += 0 }
        assertNull(PhoneDumpFiles.saveIso15693(root, "E0", Iso15693Ops.dump(unreadable, unreadable.uid)))

        val output = client("hf 15 view -f ${file.absolutePath}")
        assertTrue(output, output.contains("E0 04 33 44 55 66 77 88"))
        assertTrue(output, output.contains("1B 01 02 03"))
    }

    @Test
    fun withoutAReportedSizeOnlyTheEndOfMemoryMakesADumpComplete() {
        // "Block locked" is not the end of memory, and neither is silence.
        val refusing = FakeVicinityTag(reportsSize = false).also { it.refused += 5; it.refusal = 0x11 }
        val silent = FakeVicinityTag(reportsSize = false).also { it.unanswered += 5 }
        for (tag in listOf(refusing, silent)) {
            val result = Iso15693Ops.dump(tag, tag.uid)
            assertEquals(5, result.leading)
            assertFalse(result.complete)
            assertTrue(PhoneDumpFiles.saveIso15693(root, "E0", result)!!.name.contains("partial"))
        }
        val whole = FakeVicinityTag(reportsSize = false)
        assertTrue(Iso15693Ops.dump(whole, whole.uid).complete)
    }

    @Test
    fun anIso15693UidFromThePhoneIsShownTheWayTheClientWritesIt() {
        val wire = FakeVicinityTag().uid
        val tag = ReflectionHelpers.callStaticMethod<Tag>(
            Tag::class.java, "createMockTag",
            ReflectionHelpers.ClassParameter.from(ByteArray::class.java, wire),
            // TagTechnology.NFC_V
            ReflectionHelpers.ClassParameter.from(IntArray::class.java, intArrayOf(5)),
            ReflectionHelpers.ClassParameter.from(Array<Bundle>::class.java, arrayOf(Bundle())),
            ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, 0L)
        )
        val scan = PhoneNfcScanner.parseTag(tag)
        assertEquals("E004334455667788", scan.uidCompact)
        assertEquals("E0 04 33 44 55 66 77 88", scan.uidHex)
    }
}
