package dev.proxmark.pocket.nfc

import dev.proxmark.pocket.nfc.FakeClassicCard.Companion.TRANSPORT
import dev.proxmark.pocket.nfc.FakeClassicCard.Companion.hex
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Review findings for the phone's own NFC: keys, cards, tags and what is said about them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneNfcFindingsTest {
    private val root: File = Files.createTempDirectory("phone-findings-").toFile()

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun dictionary(name: String, lines: List<String>) =
        File(root, name).writeText(lines.joinToString("\n", postfix = "\n"))

    @Test
    fun keysOfOtherLengthsDoNotCrowdOutMifareKeys() {
        dictionary("custom_keys.dic", List(3000) { "%032X".format(it + 1) })
        dictionary("mine.dic", listOf("123456789ABC"))
        val keys = PhoneNfcProtocol.loadPrioritizedMfcKeys(root, "mine.dic").map(PhoneNfcProtocol::bytesToCompactHex)
        assertTrue("123456789ABC" in keys)
    }

    @Test
    fun everyKeyOfTheBundledSizeIsTried() {
        // The client's mfc_default_keys.dic holds a little over 2500 keys.
        dictionary("mfc_default_keys.dic", List(2600) { "%012X".format(0x100000 + it) })
        val keys = PhoneNfcProtocol.loadPrioritizedMfcKeys(root).map(PhoneNfcProtocol::bytesToCompactHex)
        assertTrue("%012X".format(0x100000 + 2599) in keys)
    }

    @Test
    fun desfireApplicationIdsReadAsTheClientShowsThem() {
        assertEquals(listOf("123456"), PhoneNfcProtocol.parseDesfireAids(hex("563412")))
    }

    private fun uri(typed: String): String {
        val payload = PhoneNfcProtocol.buildUriNdefPayload(typed)
        val prefix = listOf("", "http://www.", "https://www.", "http://", "https://", "tel:", "mailto:")[payload[0].toInt()]
        return prefix + String(payload, 1, payload.size - 1)
    }

    @Test
    fun aTypedAddressOpens() {
        assertEquals("https://example.com/a", uri("example.com/a"))
        assertEquals("https://www.example.com", uri("www.example.com"))
        assertEquals("https://example.com:8080/x", uri("example.com:8080/x"))
        assertEquals("https://localhost:8080", uri("localhost:8080"))
        // The field starts with "https://", and a whole address is often pasted behind it.
        assertEquals("https://example.com", uri("https://https://example.com"))
        assertEquals("http://example.com", uri("https://http://example.com"))
        for (kept in listOf("tel:123", "mailto:a@b.c", "geo:1,2", "sms:555", "spotify:track:abc", "HTTPS://X.org")) {
            assertEquals(kept.replace("HTTPS://", "https://"), uri(kept))
        }
        assertEquals("Finish the address.", PhoneNfcProtocol.draftProblem(NdefDraftKind.URL, "https://https://"))
        assertEquals("Finish the address.", PhoneNfcProtocol.draftProblem(NdefDraftKind.URL, "https://"))
        assertEquals("An address has no spaces.", PhoneNfcProtocol.draftProblem(NdefDraftKind.URL, "my home page"))
    }

    private fun chip(type: Int, major: Int): String {
        val part = byteArrayOf(4, type.toByte(), 1, major.toByte(), 0, 0x11, 5)
        return PhoneNfcProtocol.parseDesfireVersion(part, part, ByteArray(14))!!.chipName
    }

    @Test
    fun theChipNameFollowsTheTypeByte() {
        assertTrue(chip(0x04, 0x30), chip(0x04, 0x30).startsWith("NTAG 424 DNA"))
        assertTrue(chip(0x08, 0x30), chip(0x08, 0x30).startsWith("MIFARE DESFire Light"))
        assertTrue(chip(0x02, 0x11), chip(0x02, 0x11).startsWith("MIFARE Plus EV1"))
        assertTrue(chip(0x01, 0x12), chip(0x01, 0x12).startsWith("MIFARE DESFire EV2"))
        assertTrue(chip(0x81, 0x43), chip(0x81, 0x43).startsWith("MIFARE DESFire EV3"))
    }

    private fun dump(): ByteArray {
        val bytes = FakeClassicCard.blank(16)
        hex("CAFEBABE" + "%02X".format(0xCA xor 0xFE xor 0xBA xor 0xBE) + "0804006263646566676869").copyInto(bytes)
        hex("111111111111" + TRANSPORT + "222222222222").copyInto(bytes, 7 * 16)
        return bytes
    }

    private fun plan(dump: ByteArray, block0: Boolean, trailers: Boolean, unknown: Set<Int> = emptySet()) =
        ClassicWritePlan(dump, unknown, block0, trailers, false, 4, listOf(hex("FFFFFFFFFFFF")))

    @Test
    fun aUidThatWasAskedForAndSkippedIsNotASuccess() {
        val report = ClassicWriter.write(FakeClassicCard(magic = true), plan(dump().also { it[4] = 0 }, true, false))
        assertTrue(report.block0, report.block0.startsWith("skipped"))
        assertFalse(report.ok)
    }

    @Test
    fun keysThatWereAskedForAndLeftOutAreNotASuccess() {
        val unread = (7 * 16 until 8 * 16).toSet()
        val report = ClassicWriter.write(FakeClassicCard(), plan(dump(), false, true, unread))
        assertTrue(report.failed.isEmpty())
        assertFalse(report.ok)
    }

    @Test
    fun aCardLiftedBeforeBlock0IsCheckedSaysItWasWritten() {
        val data = dump()
        // Count the commands of a whole write, then take the card away just before the last read-back.
        var commands = 0
        fun run(leaveAfter: Int): Pair<ClassicWriteReport, FakeClassicCard> {
            val card = FakeClassicCard(magic = true).also { it.leaveAfter = leaveAfter }
            return ClassicWriter.write(card, plan(data, true, false)) to card
        }
        while (run(commands).first.cardGone) commands++
        val (report, card) = generateSequence(commands - 1) { it - 1 }.map(::run).first { 0 in it.second.writes }
        assertTrue(report.cardGone)
        assertTrue(card.writes.toString(), 0 in card.writes)
        assertTrue(report.block0, report.block0.startsWith("written"))
        assertTrue(report.written.toString(), 0 in report.written)
    }

    @Test
    fun aTagThatMayHoldMoreThan256BlocksIsNotCalledWhole() {
        val tag = FakeVicinityTag(blockCount = 300, reportsSize = false)
        val result = Iso15693Ops.dump(tag, tag.uid)
        assertEquals(256, result.leading)
        assertFalse(result.complete)
    }

    @Test
    fun aPartialDumpCarriesAtqaTheWayTheClientWritesIt() {
        val card = FakeClassicCard()
        card.setTrailer(3, "0123456789AB", TRANSPORT, "BA9876543210")
        val result = ClassicDumper.dump(card, listOf(hex("FFFFFFFFFFFF")), false)
        // As the phone's scan shows it: most significant byte first.
        val file = PhoneDumpFiles.saveClassic(root, "DEADBEEF", "08", "00 04", result).dump!!
        assertEquals("0400", JSONObject(file.readText()).getJSONObject("Card").getString("ATQA"))
    }
}
