package dev.proxmark.pocket

import dev.proxmark.pocket.nfc.NdefDraftKind
import dev.proxmark.pocket.nfc.PhoneNfcProtocol
import dev.proxmark.pocket.nfc.PocketHceEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        assertEquals(listOf("F51100", "010203"), PhoneNfcProtocol.parseDesfireAids(PhoneNfcProtocol.hexToBytes("F51100010203")!!))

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

    @Test
    fun hardwareTelemetryParserExtractsBoardCapabilitiesAndDualBandVoltages() {
        val sampleHwOutput = """
            [=] --- Hardware Information ---
            [=] Proxmark3 RDV4.01
            [=] uC: AT91SAM7S512
            [=] OS......... Iceman/master/v4.23346
            [=] FPGA mode.... HF 14a
            [+] External flash memory present (SPIFFS)
            [+] Smartcard module detected
            [+] BT add-on (BlueShark) detected
            [+] LF antenna: 29.84 V - 125.00 kHz
            [+] LF antenna: 24.10 V - 134.20 kHz
            [+] LF optimal: 31.20 V - 125.00 kHz
            [+] HF antenna: 27.45 V - 13.56 MHz
        """.trimIndent()

        val tel = HardwareTelemetryParser.ingest(ProxmarkHardwareTelemetry(), sampleHwOutput)
        assertEquals("Proxmark3 RDV4", tel.boardLabel)
        assertEquals("AT91SAM7S512", tel.mcuLabel)
        assertEquals("Iceman/master/v4.23346", tel.osVersion)
        assertEquals("HF 14a", tel.fpgaMode)
        assertTrue(tel.hasFlash)
        assertTrue(tel.hasSmartcard)
        assertTrue(tel.hasBtAddon)
        assertEquals(29840, tel.lf125Mv)
        assertEquals(24100, tel.lf134Mv)
        assertEquals(27450, tel.hfMv)
        assertEquals(AntennaGrade.STRONG, tel.lfGrade)
        assertEquals(AntennaGrade.STRONG, tel.hfGrade)
        assertNotNull(tel.lfOptimalKhz)
    }
}
