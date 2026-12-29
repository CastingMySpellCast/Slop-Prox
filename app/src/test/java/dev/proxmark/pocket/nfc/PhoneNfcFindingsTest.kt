package dev.proxmark.pocket.nfc

import dev.proxmark.pocket.PhoneNfcScanResult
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

    private val scan = PhoneNfcScanResult(
        "04 11 22 33 44 55 66", "04112233445566", "00 44", "00", listOf("NfcA"), "NTAG / MIFARE Ultralight", null
    )

    @Test
    fun aCloseThatThrowsKeepsTheResult() {
        val gone = java.io.Closeable { throw SecurityException("Tag is out of date") }
        assertEquals("done", gone.closingQuietly { "done" })
    }

    @Test
    fun anNtag215DumpIsFiledAsOne() {
        val result = Type2Ops.dump(FakeType2Card(pageCount = 135, version = "0004040201001103"), null)
        val outcome = PhoneNfcOperations.type2DumpOutcome(scan, result, File(root, "x.bin"), withPassword = false)
        assertEquals("NTAG215", outcome.scan!!.cardTypeHint)
    }

    @Test
    fun aTagOfUnknownSizeIsNotBlamedOnAPassword() {
        val result = Type2Ops.dump(FakeType2Card(pageCount = 64, version = "0004099999009903"), null)
        val outcome = PhoneNfcOperations.type2DumpOutcome(scan, result, File(root, "x.bin"), withPassword = false)
        assertFalse(outcome.ok)
        assertFalse(outcome.logText, outcome.logText.contains("need the tag's password"))
        assertTrue(outcome.nextStep.orEmpty(), outcome.nextStep.orEmpty().contains("size"))
    }

    @Test
    fun aRejectedPasswordIsMarkedSoThatItIsNotSentAgain() {
        val card = FakeType2Card().also { it.password = hex("01020304") }
        val result = Type2Ops.dump(card, hex("FFFFFFFF"))
        assertTrue(PhoneNfcOperations.type2DumpOutcome(scan, result, File(root, "x.bin"), true).passwordRejected)
    }

    private fun desfire(vararg listing: String): PhoneNfcOpResult {
        val version = listOf("04010101001A0591AF", "04010101041A0591AF", "04112233445566AABBCCDDEE20209100")
        val answers = ArrayDeque(listOf("9100") + version + listing)
        return PhoneNfcOperations.probeDesfireEmv(scan, {}) { hex(if (answers.isEmpty()) "6A82" else answers.removeFirst()) }
    }

    @Test
    fun aRefusedApplicationListIsNotZeroApplications() {
        val refused = desfire("91AE").logText
        assertFalse(refused, refused.contains("Applications (0)"))
        assertTrue(refused, refused.contains("did not list its applications"))
    }

    @Test
    fun aLongApplicationListIsReadToItsEnd() {
        val log = desfire("56341291AF", "BC9A789100").logText
        assertTrue(log, log.contains("Applications (2): 123456, 789ABC"))
    }

    @Test
    fun keyBIsFoundOnRequestAfterAFastReadSkippedIt() {
        val card = FakeClassicCard()
        // Data readable with Key A, and a custom Key B that cannot be read back.
        for (sector in 0 until 16) card.setTrailer(sector, "FFFFFFFFFFFF", "7F078869", "112233445566")
        val keys = listOf(hex("FFFFFFFFFFFF"), hex("112233445566"))
        val fast = ClassicDumper.dump(card, keys, exhaustiveKeyB = false)
        assertEquals(16, fast.sectorsRead)
        assertFalse(fast.unknown.isEmpty())
        val state = PhoneNfcOperations.resumeAfter(null, "DEADBEEF", fast)!!
        assertTrue(state.canResumeFor("DEADBEEF", 16, 1024))
        val outcome = PhoneNfcOperations.classicDumpOutcome(scan, null, fast, PhoneDumpFiles.Saved(File("d"), null, false), 0)
        assertFalse(outcome.logText, outcome.logText.contains("autopwn"))
        assertTrue(outcome.nextStep.orEmpty(), outcome.nextStep.orEmpty().contains("Find the missing keys"))

        val again = ClassicDumper.dump(card, keys, true, state)
        assertTrue(again.unknown.toString(), again.unknown.isEmpty())
    }

    @Test
    fun aDumpThatOpenedNothingSaysWhatToDoNext() {
        val card = FakeClassicCard()
        for (sector in 0 until 16) card.setTrailer(sector, "0123456789AB", TRANSPORT, "BA9876543210")
        val result = ClassicDumper.dump(card, listOf(hex("FFFFFFFFFFFF")), false)
        val outcome = PhoneNfcOperations.classicDumpOutcome(scan, null, result, PhoneDumpFiles.Saved(null, null, false), 0)
        assertTrue(outcome.nextStep.orEmpty(), outcome.nextStep.orEmpty().contains("Proxmark"))
    }

    @Test
    fun aLongKeySearchShowsThatItIsMoving() {
        val card = FakeClassicCard()
        card.setTrailer(0, "0123456789AB", TRANSPORT, "BA9876543210")
        val many = List(300) { hex("%012X".format(it + 1)) }
        val messages = ArrayList<String>()
        ClassicDumper.dump(card, many, false) { messages += it }
        assertTrue(messages.count { it.startsWith("Sector 1/16") } > 3)
        messages.clear()
        ClassicWriter.write(card, ClassicWritePlan(dump(), writeBlock0 = false, writeTrailers = false,
            targetUidLength = 4, keys = many)) { messages += it }
        assertTrue(messages.toString(), messages.count { it.contains("key ") } > 3)
    }

    @Test
    fun theWriteResultSaysWhenKeysWereNotCopied() {
        fun outcome(trailers: Boolean, unknown: Set<Int>): PhoneNfcOpResult {
            val report = ClassicWriter.write(FakeClassicCard(), plan(dump(), false, trailers, unknown))
            val task = PhoneNfcTask.WriteMifareClassic("card.bin", dump(), false, trailers, null)
            return PhoneNfcOperations.classicWriteOutcome(scan, task, report)
        }
        val left = outcome(false, emptySet())
        assertTrue(left.headline, left.headline.contains("Keys were not copied"))
        val unread = outcome(true, (7 * 16 until 8 * 16).toSet())
        assertFalse(unread.ok)
        assertTrue(unread.headline, unread.headline.contains("Keys of 1 sector were not copied"))
    }

    @Test
    fun aMessageThatDoesNotFitABlankTagSaysHowBigItMayBe() {
        val failed = PhoneNfcOperations.ndefWriteFailed(scan, java.io.IOException(), true, formatting = 600)
        assertTrue(failed.nextStep.orEmpty(), failed.nextStep.orEmpty().let { "600 bytes" in it && "NTAG216" in it })
    }

    @Test
    fun theOriginalCardIsNotSilentlyWrittenOver() {
        val data = dump()
        assertTrue(PhoneNfcOperations.sameCard(PhoneNfcOperations.classicSourceUid(data, emptySet()), hex("CAFEBABE")))
        assertFalse(PhoneNfcOperations.sameCard(PhoneNfcOperations.classicSourceUid(data, emptySet()), hex("DEADBEEF")))
        assertFalse(PhoneNfcOperations.sameCard(PhoneNfcOperations.classicSourceUid(data, setOf(0)), hex("CAFEBABE")))
        val pages = FakeType2Card().memory
        val uid = PhoneNfcOperations.type2SourceUid(pages, emptySet())
        assertTrue(PhoneNfcOperations.sameCard(uid, hex("04112233445566")))
        val outcome = PhoneNfcOperations.sameCardOutcome(scan)
        assertFalse(outcome.ok)
        assertTrue(outcome.sameCard)
    }

    @Test
    fun anUnexpectedErrorSaysWhatToDo() {
        val result = PhoneNfcOperations.failed(java.io.IOException("Transceive failed"))
        assertFalse(result.headline, result.headline.contains("NFC Error"))
        assertTrue(result.nextStep.orEmpty(), result.nextStep.orEmpty().contains("NFC off and on"))
    }

    @Test
    fun oldUltralightsKeepANameTheCardPageKnows() {
        for ((card, name) in listOf(
            FakeType2Card(pageCount = 16, version = null) to "MIFARE Ultralight",
            FakeType2Card(pageCount = 48, version = null, ultralightC = true) to "MIFARE Ultralight C"
        )) {
            assertEquals(name, Type2Ops.identify(card).name)
        }
    }

    @Test
    fun theRetryOfAPartialCloneIsNotRefusedAsTheOriginal() {
        val task = PhoneNfcTask.WriteMifareClassic("a.bin", dump(), true, true, null)
        val partial = ClassicWriteReport(listOf(0, 1), listOf(BlockIssue(7, "refused")), emptyList(), "written")
        assertTrue(PhoneNfcOperations.classicWriteOutcome(scan, task, partial).tookSourceUid)
        val nothing = ClassicWriteReport(listOf(1), emptyList(), emptyList(), "skipped: x")
        assertFalse(PhoneNfcOperations.classicWriteOutcome(scan, task, nothing).tookSourceUid)
    }

    @Test
    fun theSearchForTheOtherKeyReportsHowFarItIs() {
        val card = FakeClassicCard().also { it.setTrailer(1, "FFFFFFFFFFFF", "78778869", "B0B1B2B3B4B5") }
        val junk = (1..100).map { hex("%012X".format(it)) }
        val data = FakeClassicCard.blank(16)
        val progress = ArrayList<String>()
        ClassicWriter.write(
            card, ClassicWritePlan(data, emptySet(), false, false, false, 4, listOf(hex("FFFFFFFFFFFF")) + junk)
        ) { progress += it }
        assertTrue(progress.toString(), progress.any { "trying key 64" in it })
    }

    @Test
    fun aCompleteDumpDoesNotWarnAboutAPasswordItDidNotNeed() {
        val card = FakeType2Card().also { it.password = hex("01020304") }
        val result = Type2Ops.dump(card, hex("FFFFFFFF")).let {
            Type2DumpResult(it.identity, it.pages, it.header, true, it.notes, false, passwordRejected = true)
        }
        val outcome = PhoneNfcOperations.type2DumpOutcome(scan, result, File(root, "x.bin"), true)
        assertFalse(outcome.nextStep.orEmpty(), outcome.nextStep.orEmpty().contains("lock"))
    }

    @Test
    fun anIsoDepNtagIsNotSentToTheStickerBackup() {
        val dna = scan.copy(sakHex = "20", techNames = listOf("NfcA", "IsoDep"), cardTypeHint = "NTAG 413 DNA 1K")
        val next = PhoneNfcOperations.identifyNextStep(dna)
        assertTrue(next, next.startsWith("Check a bank or transit card"))
        val sticker = PhoneNfcOperations.identifyNextStep(scan.copy(cardTypeHint = "NTAG223 DNA"))
        assertTrue(sticker, sticker.contains("Back up a sticker"))
    }

    @Test
    fun aKeySearchCutShortNamesTheButtonThatIsThere() {
        val card = FakeClassicCard()
        card.setTrailer(9, "FFFFFFFFFFFF", "78778869", "BA9876543210")
        val keys = listOf(hex("FFFFFFFFFFFF"))
        val state = PhoneNfcOperations.resumeAfter(null, "DEADBEEF", ClassicDumper.dump(card, keys, false))!!
        card.leaveAfter = 1
        val cut = ClassicDumper.dump(card, keys, true, state)
        assertEquals(16, cut.sectorsRead)
        val outcome = PhoneNfcOperations.classicDumpOutcome(scan, null, cut, PhoneDumpFiles.Saved(File("d"), null, false), 0)
        assertTrue(outcome.headline, outcome.headline.contains("Find the missing keys"))
        assertFalse(outcome.logText, outcome.logText.contains("Resume"))
    }

    @Test
    fun emulationSaysItEndsWithTheApp() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        HceNotice.show(app)
        val posted = org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
            .getNotification(HceNotice.ID)
        val text = posted.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
        assertTrue(text, text.contains("Closing Pocket ends it"))
        HceNotice.cancel(app)
    }

    @Test
    fun swipingTheAppAwayEndsEmulationAndItsNotice() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        PocketHceEngine.configureAndStart(NdefDraftKind.TEXT, "badge", "")
        HceNotice.show(app)
        val shadow = org.robolectric.Shadows.shadowOf(app)
        assertEquals(HceTaskService::class.java.name, shadow.nextStartedService.component!!.className)
        org.robolectric.Robolectric.buildService(HceTaskService::class.java).create().get().onTaskRemoved(null)
        assertFalse(PocketHceEngine.active)
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        assertEquals(null, org.robolectric.Shadows.shadowOf(manager).getNotification(HceNotice.ID))
    }

    @Test
    fun aDeepProbeKeepsTheCardsName() {
        val named = desfire("9100")
        assertTrue(named.scan!!.cardTypeHint, "DESFire" in named.scan!!.cardTypeHint)
    }

    @Test
    fun aTypeBCardIsCalledTypeB() {
        assertEquals("ISO 14443-B", dev.proxmark.pocket.PhoneNfcScanner.inferCardType(null, listOf("NfcB", "IsoDep"), null, null))
    }

    @Test
    fun aCardThatKeptItsUidIsNotToldToHoldStillAndWriteAgain() {
        val task = PhoneNfcTask.WriteMifareClassic("a.bin", dump(), true, true, null)
        val report = ClassicWriter.write(FakeClassicCard(), plan(dump(), true, false))
        assertEquals(listOf(0), report.failed.map { it.block })
        val outcome = PhoneNfcOperations.classicWriteOutcome(scan, task, report)
        assertTrue(outcome.headline, outcome.headline.contains("UID"))
        assertTrue(outcome.nextStep.orEmpty(), outcome.nextStep.orEmpty().contains("Gen2 / CUID"))
        assertFalse(outcome.nextStep.orEmpty(), outcome.nextStep.orEmpty().contains("held still"))
    }

    @Test
    fun aStickerCopySaysTheTagKeepsItsOwnUid() {
        val report = Type2WriteReport("NTAG213", listOf(4, 5), emptyList(), emptyList(), emptyList())
        val outcome = PhoneNfcOperations.type2WriteOutcome(
            scan, PhoneNfcTask.WriteNtagUltralight("a.bin", ByteArray(180), null, false), report
        )
        assertTrue(outcome.nextStep.orEmpty(), outcome.nextStep.orEmpty().contains("own UID"))
    }

    @Test
    fun aStickerReadAsClassicIsSentToTheRightReader() {
        val outcome = PhoneNfcOperations.classicUnsupported(scan)
        assertTrue(outcome.headline, outcome.headline.contains("NTAG"))
        assertTrue(outcome.nextStep.orEmpty(), outcome.nextStep.orEmpty().contains("Read NTAG"))
        val other = PhoneNfcOperations.classicUnsupported(scan.copy(sakHex = "08"))
        assertTrue(other.nextStep.orEmpty(), other.nextStep.orEmpty().contains("Proxmark"))
    }
}
