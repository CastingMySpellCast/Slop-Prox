package dev.proxmark.pocket

import android.nfc.NfcAdapter
import dev.proxmark.pocket.nfc.ClassicDumper
import dev.proxmark.pocket.nfc.FakeClassicCard
import dev.proxmark.pocket.nfc.NdefDraftKind
import dev.proxmark.pocket.nfc.PhoneNfcOperations
import dev.proxmark.pocket.nfc.PhoneNfcProtocol
import dev.proxmark.pocket.nfc.PhoneNfcTask
import dev.proxmark.pocket.nfc.PocketHceEngine
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class PhoneNfcAndTelemetryTest {

    @Test
    fun ntagGetVersionDecodesAllCommonChipsAndSafePageRanges() {
        // NTAG213: 00 04 04 02 01 00 0F 03
        val n213 = PhoneNfcProtocol.parseGetVersion(PhoneNfcProtocol.hexToBytes("0004040201000F03")!!)!!
        assertEquals("NTAG213", n213.chipName)
        assertEquals(45, n213.totalPages)
        assertEquals(4, n213.firstUserPage)
        assertEquals(39, n213.lastUserPage)

        // NTAG215: storage 0x11 -> 135 pages
        val n215 = PhoneNfcProtocol.parseGetVersion(PhoneNfcProtocol.hexToBytes("0004040201001103")!!)!!
        assertEquals("NTAG215", n215.chipName)
        assertEquals(135, n215.totalPages)
        assertEquals(129, n215.lastUserPage)

        // NTAG216: storage 0x13 -> 231 pages
        val n216 = PhoneNfcProtocol.parseGetVersion(PhoneNfcProtocol.hexToBytes("0004040201001303")!!)!!
        assertEquals("NTAG216", n216.chipName)
        assertEquals(231, n216.totalPages)

        // Ultralight EV1 MF0UL11: type 0x03, storage 0x0B -> 20 pages
        val ul11 = PhoneNfcProtocol.parseGetVersion(PhoneNfcProtocol.hexToBytes("0004030101000B03")!!)!!
        assertTrue(ul11.chipName.contains("MF0UL11"))
        assertEquals(20, ul11.totalPages)

        assertNull(PhoneNfcProtocol.parseGetVersion(byteArrayOf(0x00, 0x04)))
    }

    @Test
    fun ndefIsLookedForWhereItIsReadOrWritten() {
        fun skips(task: PhoneNfcTask) =
            PhoneNfcOperations.readerFlags(task) and NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK != 0
        assertFalse(skips(PhoneNfcTask.Identify))
        assertFalse(skips(PhoneNfcTask.WriteNdef(NdefDraftKind.TEXT, "note")))
        assertTrue(skips(PhoneNfcTask.DumpMifareClassic(null)))
    }

    @Test
    fun aBadLineSendsNoApduAndAFailedOneKeepsTheEarlierReplies() {
        val scan = PhoneNfcScanResult("01", "01", null, null, listOf("IsoDep"), "card", null)
        var sent = 0
        val refused = PhoneNfcOperations.runApdus(listOf("00A4040000", "00 B0 0", "", "9060"), scan, {}) {
            sent++
            byteArrayOf(0x90.toByte(), 0x00)
        }
        assertEquals(0, sent)
        assertFalse(refused.ok)
        assertTrue(refused.headline, "line 2" in refused.headline)

        val cut = PhoneNfcOperations.runApdus(listOf("00A4040000", "", "00B0000000"), scan, {}) {
            if (++sent > 1) throw IOException("Tag was lost.")
            byteArrayOf(0x6F, 0x00, 0x90.toByte(), 0x00)
        }
        assertFalse(cut.ok)
        assertTrue(cut.tagLost)
        assertTrue(cut.logText, "<== 6F 00" in cut.logText && "Tag was lost." in cut.logText)
    }

    @Test
    fun aCardThatGaveNothingDoesNotReplaceTheProgressOnAnother() {
        val factory = listOf(FakeClassicCard.hex("FFFFFFFFFFFF"))
        val earlier = ClassicDumper.dump(FakeClassicCard().also { it.leaveAfter = 20 }, factory, false)
            .resumeState("AAAAAAAA")
        val locked = FakeClassicCard().also {
            for (sector in 0 until 16) it.setTrailer(sector, "123456123456", FakeClassicCard.TRANSPORT, "654321654321")
        }
        val nothing = ClassicDumper.dump(locked, factory, false)
        assertSame(earlier, PhoneNfcOperations.resumeAfter(earlier, "BBBBBBBB", nothing))
        assertEquals("BBBBBBBB", PhoneNfcOperations.resumeAfter(null, "BBBBBBBB", nothing)!!.uidCompact)
    }

    @Test
    fun ndefBuildersEncodeUriTextWifiWscAndType2TlvCleanly() {
        // URI prefix 0x04 = https://
        val uriPayload = PhoneNfcProtocol.buildUriNdefPayload("https://proxmark.org/docs")
        assertEquals(0x04.toByte(), uriPayload[0])
        assertEquals("proxmark.org/docs", String(uriPayload, 1, uriPayload.size - 1, Charsets.UTF_8))

        // Text payload
        val txtPayload = PhoneNfcProtocol.buildTextNdefPayload("Lab Badge", "en")
        assertEquals(2.toByte(), txtPayload[0])
        assertEquals("enLab Badge", String(txtPayload, 1, txtPayload.size - 1, Charsets.UTF_8))

        // Wi-Fi WSC TLV contains Credential (100E), SSID (1045), Network Key (1027)
        val wsc = PhoneNfcProtocol.buildWifiWscPayload("RF-Lab", "hunter2")
        val wscHex = PhoneNfcProtocol.bytesToCompactHex(wsc)
        assertTrue(wscHex.startsWith("100E"))
        assertTrue(wscHex.contains("1045"))
        assertTrue(wscHex.contains("1027"))
        assertTrue(String(wsc, Charsets.UTF_8).contains("RF-Lab"))
        assertTrue(String(wsc, Charsets.UTF_8).contains("hunter2"))

        // Type 2 Tag TLV wrap: 03 <len> <ndef> FE
        val msg = PhoneNfcProtocol.buildNdefMessageBytes(NdefDraftKind.URL, "https://proxmark.org")
        val tlv = PhoneNfcProtocol.wrapType2NdefTlv(msg)
        assertEquals(0x03.toByte(), tlv[0])
        assertEquals(msg.size.toByte(), tlv[1])
        assertEquals(0xFE.toByte(), tlv.last())
    }

    @Test
    fun desfireVersionAidsEmvTlvAndIso15693ParsersDecodeRealFrames() {
        // DESFire EV2 4K (HW major 0x12, storage 0x18 -> 4096 B)
        val p1 = PhoneNfcProtocol.hexToBytes("04010112001805")!!
        val p2 = PhoneNfcProtocol.hexToBytes("04010102001805")!!
        val p3 = PhoneNfcProtocol.hexToBytes("04112233445566AABBCCDD122425")!!
        val df = PhoneNfcProtocol.parseDesfireVersion(p1, p2, p3)!!
        assertEquals("MIFARE DESFire EV2 4K", df.chipName)
        assertEquals(4096, df.storageBytes)
        assertEquals("04 11 22 33 44 55 66", df.uidHex)
        assertEquals(listOf("0011F5", "030201"), PhoneNfcProtocol.parseDesfireAids(PhoneNfcProtocol.hexToBytes("F51100010203")!!))

        // EMV BER-TLV: Application Template (61, 15 B) with AID (4F = Visa) + Label (50 = "VISA"), plus Track2 (57, 12 B)
        val emvTlv = PhoneNfcProtocol.hexToBytes(
            "610F" +
                "4F07A0000000031010" +
                "500456495341" +
                "570C4111111111111111D2912101"
        )!!
        val emv = PhoneNfcProtocol.extractEmvSummary(listOf(emvTlv))
        assertEquals(1, emv.apps.size)
        assertEquals("A0000000031010", emv.apps[0].aidHex)
        assertEquals("VISA", emv.apps[0].label)
        assertEquals("411111 •••• 1111", emv.panMasked)
        assertEquals("12/29", emv.expiry)

        // ISO 15693 GET_SYSTEM_INFO reply (flags=00, info=0F, UID LSB-first, DSFID=00, AFI=00, 31->32 blks, 3->4B)
        val sys = PhoneNfcProtocol.parseIso15693SystemInfo(
            PhoneNfcProtocol.hexToBytes("000F01020304050607E000001F03")!!
        )!!
        assertEquals("E0 07 06 05 04 03 02 01", sys.uidHex)
        assertEquals(32, sys.blockCount)
        assertEquals(4, sys.blockSize)
    }

    @Test
    fun pocketHceEngineServesFullNfcForumType4TagApduSequence() {
        PocketHceEngine.configureAndStart(NdefDraftKind.URL, "https://proxmark.org")
        assertTrue(PocketHceEngine.active)
        assertEquals(0, PocketHceEngine.apduHits)

        // 1. SELECT NDEF Type 4 Tag Application (D2760000850101)
        val selApp = PocketHceEngine.processCommandApdu(
            PhoneNfcProtocol.hexToBytes("00A4040007D276000085010100")!!
        )
        assertEquals("9000", PhoneNfcProtocol.bytesToCompactHex(selApp))

        // 2. SELECT Capability Container (E103) + READ BINARY
        val selCc = PocketHceEngine.processCommandApdu(PhoneNfcProtocol.hexToBytes("00A4000C02E103")!!)
        assertEquals("9000", PhoneNfcProtocol.bytesToCompactHex(selCc))
        val readCc = PocketHceEngine.processCommandApdu(PhoneNfcProtocol.hexToBytes("00B000000F")!!)
        assertEquals(17, readCc.size) // 15 bytes CC + 90 00
        assertEquals("9000", PhoneNfcProtocol.bytesToCompactHex(readCc.takeLast(2).toByteArray()))

        // 3. SELECT NDEF File (E104) + READ BINARY NLEN & payload
        val selNdef = PocketHceEngine.processCommandApdu(PhoneNfcProtocol.hexToBytes("00A4000C02E104")!!)
        assertEquals("9000", PhoneNfcProtocol.bytesToCompactHex(selNdef))
        val readNdef = PocketHceEngine.processCommandApdu(PhoneNfcProtocol.hexToBytes("00B0000040")!!)
        assertTrue(readNdef.size > 10)
        assertEquals("9000", PhoneNfcProtocol.bytesToCompactHex(readNdef.takeLast(2).toByteArray()))
        assertTrue(String(readNdef, Charsets.UTF_8).contains("proxmark.org"))
        assertEquals(5, PocketHceEngine.apduHits)

        PocketHceEngine.stop()
        assertFalse(PocketHceEngine.active)
        // Stopped engine must return 6A82
        val stopped = PocketHceEngine.processCommandApdu(
            PhoneNfcProtocol.hexToBytes("00A4040007D276000085010100")!!
        )
        assertEquals("6A82", PhoneNfcProtocol.bytesToCompactHex(stopped))
    }

    // output the client printed for a simulated reader, see TagParserTest
    private fun fixture(path: String): String =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("pm3/$path.txt")) { path }
            .bufferedReader().readText()

    @Test
    fun hardwareTelemetryReadsVersionStatusAndTuneOfAnRdv4() {
        var tel = HardwareTelemetryParser.ingest(ProxmarkHardwareTelemetry(), fixture("hw/version-rdv4"), "hw version")
        assertEquals("AT91SAM7S512", tel.mcuLabel)
        // the firmware's version, not the client's "Iceman/pocket/..." block above it
        assertEquals("Iceman/master/v4.20728-118-g3f9c1a2b4", tel.osVersion)
        assertTrue(tel.hasFlash)
        assertTrue(tel.hasSmartcard)
        assertFalse(tel.hasBtAddon)

        // `hw status` section headers and lines of armsrc (fpga, flash and smartcard status)
        tel = HardwareTelemetryParser.ingest(
            tel.copy(hasFlash = false, hasSmartcard = false),
            "[#] Current FPGA image\n[#]   mode.................... fpga_pm3_hf.ncd image 2s30vq100\n" +
                "[#] Flash memory\n[#]   Baudrate................ 24 MHz\n[#]   Init.................... ok\n" +
                "[#] Smart card module (ISO 7816)\n[#]   version................. v3.11 ( ok )",
            "hw status"
        )
        assertEquals("fpga_pm3_hf.ncd image 2s30vq100", tel.fpgaMode)
        assertTrue(tel.hasFlash)
        assertTrue(tel.hasSmartcard)

        tel = HardwareTelemetryParser.ingest(tel, "[#] Smart card module (ISO 7816)\n[#]   version................. ( fail )", "hw status")
        assertFalse(tel.hasSmartcard)
        assertTrue(HardwareTelemetryParser.ingest(tel, fixture("hw/status-sim"), "hw status").hasSmartcard)

        tel = HardwareTelemetryParser.ingest(tel, fixture("hw/tune-generic"), "hw tune")
        assertEquals(24100, tel.lf125Mv)
        assertEquals(21970, tel.lf134Mv)
        assertEquals(24580, tel.hfMv)
        assertEquals("24.80 V @ 125.00 kHz", tel.lfOptimalKhz)
        assertEquals("ok", tel.lfVerdict)
        assertEquals("ok", tel.hfVerdict)
        assertEquals(AntennaGrade.STRONG, tel.lfGrade)
        assertEquals(AntennaGrade.STRONG, tel.hfGrade)
    }

    @Test
    fun hardwareTelemetryTellsAGenericBoardAndFollowsLiveTuneReadings() {
        val seeded = ProxmarkHardwareTelemetry(boardLabel = "Proxmark3 RDV4")
        val easy = HardwareTelemetryParser.ingest(seeded, fixture("hw/version-generic"), "hw version")
        assertEquals("Proxmark3 Easy / Generic", easy.boardLabel)

        // the client's verdicts decide the grade: 6 V on HF is "ok" to it
        val weak = HardwareTelemetryParser.ingest(easy, "[+] LF antenna............ marginal\n[+] HF antenna ( ok )", "hw tune")
        assertEquals(AntennaGrade.WEAK, weak.lfGrade)
        assertEquals(AntennaGrade.OK, weak.copy(hfMv = 6_000).hfGrade)

        // the placeholder of the first line is not a reading
        val lf = HardwareTelemetryParser.ingest(
            ProxmarkHardwareTelemetry(),
            "[=] 0 mV / 0 V / 71 Vmax\r[=] 28120 mV / 28 V / 28 Vmax\r[=] 29340 mV / 29 V / 29 Vmax\r",
            "lf tune"
        )
        assertEquals(29340, lf.lf125Mv)
        val hf = HardwareTelemetryParser.ingest(lf, "[=] 19450 mV / 19 V / 19 Vmax\r", "hf tune")
        assertEquals(19450, hf.hfMv)
    }

    @Test
    fun helpTextDoesNotChangeWhichBoardIsShown() {
        val rdv4 = ProxmarkHardwareTelemetry(boardLabel = "Proxmark3 RDV4")
        // a line of the client's own command list, on every build
        val listed = HardwareTelemetryParser.ingest(rdv4, "pm5              { Proxmark5 hardware commands... }", "help")
        assertEquals("Proxmark3 RDV4", listed.boardLabel)
        assertFalse(listed.isPm5)
        assertEquals("Proxmark5", HardwareTelemetryParser.ingest(rdv4, "[+]   Firmware.................. PM5", "hw version").boardLabel)
    }

    @Test
    fun sessionCommandChainingSocketNamesDictionaryCacheAndCatalogIndexWork() {
        // Semicolon chaining preserves quoted arguments and ignores empty segments.
        assertEquals(
            listOf("hf mf eload -f \"my;card.bin\"", "hf mf sim --1k -u 04A1B2C3"),
            SessionController.splitChainedCommands("hf mf eload -f \"my;card.bin\"; ; hf mf sim --1k -u 04A1B2C3 ;")
        )
        assertEquals(
            listOf("hf search"),
            SessionController.splitChainedCommands("  hf search  ")
        )
        assertEquals(listOf("hf search", "lf search"), SessionController.splitChainedCommands("hf search\r\nlf search"))
        // quotes as the client reads them: either kind, where a word begins
        assertEquals(listOf("rem 'a;b'", "hw version"), SessionController.splitChainedCommands("rem 'a;b'; hw version"))
        assertEquals(listOf("rem it's", "hw version"), SessionController.splitChainedCommands("rem it's; hw version"))

        // AbstractSocketBridge tags names by transport so pm3_jni.c selects tuned RX timeouts.
        assertTrue(
            dev.proxmark.pocket.transport.AbstractSocketBridge
                .defaultSocketName(dev.proxmark.pocket.transport.TransportKind.USB_OTG)
                .startsWith("slop_prox_usb_")
        )
        assertTrue(
            dev.proxmark.pocket.transport.AbstractSocketBridge
                .defaultSocketName(dev.proxmark.pocket.transport.TransportKind.BLE)
                .startsWith("slop_prox_ble_")
        )
        assertTrue(
            dev.proxmark.pocket.transport.AbstractSocketBridge
                .defaultSocketName(dev.proxmark.pocket.transport.TransportKind.BLUETOOTH_CLASSIC)
                .startsWith("slop_prox_bt_")
        )

        // KeyDictionaryStore fast cache summarizes keys cleanly and invalidates on edits.
        val tmpDir = java.nio.file.Files.createTempDirectory("pm3-dict-cache-").toFile()
        try {
            val dic = dev.proxmark.pocket.tools.KeyDictionaryStore.createDictionary(tmpDir, "test_fast")
            dev.proxmark.pocket.tools.KeyDictionaryStore.addKeys(dic, "FFFFFFFFFFFF\nA0A1A2A3A4A5\n# comment\nINVALID")
            val first = dev.proxmark.pocket.tools.KeyDictionaryStore.listDictionaries(tmpDir)
            assertEquals(1, first.size)
            assertEquals(2, first[0].keyCount)
            assertEquals(listOf("FFFFFFFFFFFF", "A0A1A2A3A4A5"), first[0].sampleKeys)

            // Cached repeat call returns identical summary
            val cached = dev.proxmark.pocket.tools.KeyDictionaryStore.listDictionaries(tmpDir)
            assertEquals(2, cached[0].keyCount)

            // Adding a new key updates mtime/length and immediately invalidates the cache
            dev.proxmark.pocket.tools.KeyDictionaryStore.addKeys(dic, "D3F7D3F7D3F7")
            val updated = dev.proxmark.pocket.tools.KeyDictionaryStore.listDictionaries(tmpDir)
            assertEquals(3, updated[0].keyCount)
        } finally {
            tmpDir.deleteRecursively()
        }

        // ToolCatalog precomputed search & category maps return exact matches cleanly.
        val hfTools = dev.proxmark.pocket.tools.ToolCatalog.byCategory(dev.proxmark.pocket.tools.ToolCategory.HF)
        assertTrue(hfTools.isNotEmpty())
        assertTrue(hfTools.all { it.category == dev.proxmark.pocket.tools.ToolCategory.HF })
        val autopwnHits = dev.proxmark.pocket.tools.ToolCatalog.search("autopwn")
        assertTrue(autopwnHits.any { it.command.contains("hf mf autopwn") })
        assertTrue(dev.proxmark.pocket.tools.ToolCatalog.search("   ").isEmpty())
    }
}
