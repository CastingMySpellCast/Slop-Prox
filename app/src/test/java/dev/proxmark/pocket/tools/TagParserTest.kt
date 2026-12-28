package dev.proxmark.pocket.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The fixtures under `pm3/` are what the client itself printed: LF demodulations of the traces in
 * share/traces, and HF commands against a fake device (Electra is a synthesized trace).
 */
class TagParserTest {
    private fun fixture(path: String): String =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("pm3/$path.txt")) { path }
            .bufferedReader().readText()

    private fun parse(path: String): DetectedTag =
        requireNotNull(TagParser.parseTag(fixture(path))) { "nothing found in $path" }

    private data class Lf(
        val file: String,
        val family: TagFamily,
        val id: String,
        val clone: String?
    )

    @Test fun everyLfDemodulationGivesItsFamilyIdAndCloneCommand() {
        val expected = listOf(
            Lf("em410x", TagFamily.EM410X, "0F0368568B", "lf em 410x clone --id 0F0368568B"),
            Lf("electra", TagFamily.ELECTRA, "0F0368568B", "lf electra clone --id 0F0368568B"),
            Lf("avid", TagFamily.AVID, "046*794*110", "lf avid clone --id 046*794*110"),
            Lf("awid26", TagFamily.AWID, "26:224:1337", "lf awid clone --fmt 26 --fc 224 --cn 1337"),
            Lf("awid50", TagFamily.AWID, "50:2001:13371337", "lf awid clone --fmt 50 --fc 2001 --cn 13371337"),
            Lf("destron", TagFamily.DESTRON, "0000013531", "lf destron clone --uid 0000013531"),
            Lf("fdxb-animal", TagFamily.FDXB, "999-000000112233", "lf fdxb clone --country 999 --national 112233 --animal"),
            Lf("fdxb-biothermo", TagFamily.FDXB, "999-000000112233",
                "lf fdxb clone --country 999 --national 112233 --extended 00016A"),
            Lf("gallagher", TagFamily.GALLAGHER, "7FEAA30D4ED09A35968D6190", "lf gallagher clone -r 7FEAA30D4ED09A35968D6190"),
            Lf("gproxii", TagFamily.GPROXII, "F98C7038C63356C7AC26398C", "lf gproxii clone --xor 102 --fmt 26 --fc 123 --cn 11223"),
            Lf("hid-26", TagFamily.HID_PROX, "000000000000002006020013", "lf hid clone -r 000000000000002006020013"),
            Lf("hid-48", TagFamily.HID_PROX, "09E000000001400076000C86", "lf hid clone -r 09E000000001400076000C86"),
            Lf("io", TagFamily.IOPROX, "007840603059CF3F", "lf io clone -r 007840603059CF3F"),
            // the decimal Card ID (4963871, from "Card ID 4963871 ( 0x4BBE1F )"), not the raw bytes, is the id
            Lf("idteck", TagFamily.IDTECK, "4963871", "lf idteck clone --raw 4944544B351FBE4B"),
            Lf("indala", TagFamily.INDALA, "A0000000AF49D2A2", "lf indala clone -r A0000000AF49D2A2"),
            Lf("indala224", TagFamily.INDALA, "80000001B23523A6C2E31EBA3CBEE4AFB3C6AD1FCF649393928C14E5",
                "lf indala clone -r 80000001B23523A6C2E31EBA3CBEE4AFB3C6AD1FCF649393928C14E5"),
            // "Card:" is printed with %PRIx64 (no zero-padding); clone/sim need whole bytes, as the
            // client's own usage example shows ("lf jablotron clone --cn 01b669").
            Lf("jablotron", TagFamily.JABLOTRON, "01B669", "lf jablotron clone --cn 01B669"),
            // both fixtures are "KERI - Internal ID:" format; `-t i` is required (MS and Internal are
            // both 8 raw bytes, so a bare `--raw` would be ambiguous between them).
            Lf("keri", TagFamily.KERI, "E000000080003039", "lf keri clone -t i --cn 12345"),
            Lf("keri-ms", TagFamily.KERI, "E0000000D01440B9", "lf keri clone -t i --cn 1343504569"),
            Lf("motorola", TagFamily.MOTOROLA, "A0000000E308C0C1", "lf motorola clone --raw A0000000E308C0C1"),
            Lf("nedap", TagFamily.NEDAP, "291:12345", "lf nedap clone --st 1 --cc 291 --id 12345"),
            Lf("nexwatch", TagFamily.NEXWATCH, "5600000000213C9F8F150C00", "lf nexwatch clone -r 5600000000213C9F8F150C00"),
            Lf("noralsy", TagFamily.NORALSY, "112233:2000", "lf noralsy clone --cn 112233 --year 2000"),
            // "Card: CD4F5552" is a decoded ASCII string (pac_buf_to_cardid), not a `--cn <dec>` value,
            // so the raw bits are this tag's real identifier.
            Lf("pac", TagFamily.PAC, "FF2049906D8511C593155B56D5B2649F", "lf pac clone --raw FF2049906D8511C593155B56D5B2649F"),
            Lf("paradox", TagFamily.PARADOX, "96:40426", "lf paradox clone -r 0F55555695596A6A9999A59A"),
            Lf("presco", TagFamily.PRESCO, "1E8021D9", "lf presco clone -c 1E8021D9"),
            Lf("pyramid", TagFamily.PYRAMID, "26:123:11223", "lf pyramid clone --fc 123 --cn 11223"),
            Lf("securakey", TagFamily.SECURAKEY, "7FCB400001ADEA5344300000", "lf securakey clone --raw 7FCB400001ADEA5344300000"),
            Lf("viking", TagFamily.VIKING, "0001A337", "lf viking clone --cn 0001A337"),
            Lf("visa2000", TagFamily.VISA2000, "112233", "lf visa2000 clone --cn 112233"),
            Lf("cotag", TagFamily.COTAG, "2402442", null)
        )
        for (case in expected) {
            val tag = parse("lf/${case.file}")
            assertEquals(case.file, case.family, tag.family)
            assertEquals(case.file, case.id, tag.uidOrId)
            assertEquals(case.file, case.clone, tag.cloneCommand)
            assertNotNull(case.file, tag.readCommand)
        }
    }

    @Test fun lfDetailsComeFromTheLinesAroundTheDemodulation() {
        val hid = parse("lf/hid-26")
        assertEquals("HID Prox (H10301)", hid.title)
        assertEquals("H10301 · FC 1 · CN 9", hid.summaryBadge)
        assertTrue(hid.fields.contains("Also matches" to "ind26, Tecom26, ind27, indasc27, Tecom27"))

        assertEquals("FC 123 · CN 1337", parse("lf/indala").summaryBadge)
        assertEquals("1410-00-0011-2233", parse("lf/jablotron").summaryBadge)
        assertEquals(TagFrequency.LF_134, parse("lf/fdxb-animal").frequency)
        assertTrue(parse("lf/fdxb-biothermo").fields.any { it.first == "Temperature" })
        assertTrue(parse("lf/nexwatch").summaryBadge.startsWith("Quadrakey"))
        assertEquals("lf em 410x reader", parse("lf/em410x").readCommand)
    }

    // the formats below need a live tag, so they follow the client's print statements
    @Test fun parsesLfOutputsThatNeedALiveTag() {
        val xl = TagParser.parseTag("[+] EM 410x XL ID 0102030405060708090A ( RF/64 )")!!
        assertEquals(TagFamily.EM410X, xl.family)
        assertNull(xl.cloneCommand)
        assertNull(xl.simCommand)

        val electra = TagParser.parseTag("[+] EM 410x ID 0F0368568B Electra 042")!!
        assertEquals(TagFamily.ELECTRA, electra.family)
        assertTrue(electra.fields.any { it.first == "Copy" })

        val trovan = TagParser.parseTag("[+] Trovan animal ID 00-0784-5A3C")!!
        assertEquals("lf trovan clone --id 0007845A3C", trovan.cloneCommand)
        assertNull(trovan.simCommand)

        val paxton = TagParser.parseTag(
            "[+] Paxton Net2.... 01234567 ( fob )\n[+] EM4102 ID...... 0012D687\n\n[+] Valid Paxton ID found!"
        )!!
        assertEquals(TagFamily.PAXTON, paxton.family)
        assertEquals("lf paxton clone --id 1234567", paxton.cloneCommand)
        assertEquals("Hitag2", paxton.cloneTarget)

        val watchnet = TagParser.parseTag(
            "[+] WatchNET - len: 55 FC: 12 CN: 345 - Wiegand: 1800000159 parity ( ok ), Raw: 0123456789ABCDEF01234567"
        )!!
        // FC/CN decoded successfully, so clone uses them directly rather than the raw bytes.
        assertEquals("lf watchnet clone --fc 12 --cn 345", watchnet.cloneCommand)

        val ict = TagParser.parseTag(
            "[+] ICT - Type: ICT 24X, Decoded (26 bits): 2004CA2, Raw: " + "0123abcd".repeat(7)
        )!!
        assertEquals(TagFamily.ICT, ict.family)
        assertEquals("lf ict clone --raw " + "0123ABCD".repeat(7), ict.cloneCommand)

        val em4x50 = TagParser.parseTag("[=]  Serial: 1A 2B 3C 4D\n\n[+] Valid EM4x50 ID found!")!!
        assertEquals(TagFamily.EM4X50, em4x50.family)
        assertEquals("1A2B3C4D", em4x50.uidOrId)
    }

    @Test fun lfSearchNamesTheChipWhenThereIsNoId() {
        val blank = TagParser.parseTag("[-] No known 125/134 kHz tags found!\n[+] Chipset... T55xx")!!
        assertEquals(TagFamily.T55XX, blank.family)
        assertNull(blank.cloneCommand)

        val em4305 = TagParser.parseTag("[+] Chipset... EM4x05 / EM4x69")!!
        assertEquals(TagFamily.EM4X05, em4305.family)

        val hitag = TagParser.parseTag("[+] Chipset... Hitag 2\n[+] UID....... 1A2B3C4D")!!
        assertEquals(TagFamily.HITAG, hitag.family)
        assertEquals("1A2B3C4D", hitag.uidOrId)

        // the chip of a tag with an ID is kept alongside it
        val em = TagParser.parseTag("[+] EM 410x ID 0F0368568B\n[+] Chipset... T55xx")!!
        assertEquals(TagFamily.EM410X, em.family)
        assertEquals("T55xx", em.chipset)

        assertNull(TagParser.parseTag("[=] Couldn't identify a chipset\n[-] No known 125/134 kHz tags found!"))
    }

    private data class Hf(val file: String, val family: TagFamily, val id: String)

    @Test fun everyHfOutputGivesItsFamilyAndId() {
        val expected = listOf(
            Hf("search-mfc1k", TagFamily.MIFARE_CLASSIC, "DEADBEEF"),
            Hf("search-mfc4k", TagFamily.MIFARE_CLASSIC, "A1B2C3D4"),
            Hf("search-mfcmini", TagFamily.MIFARE_CLASSIC, "11223344"),
            Hf("search-gen1a", TagFamily.MIFARE_CLASSIC, "01020304"),
            Hf("search-gen2", TagFamily.MIFARE_CLASSIC, "55667788"),
            Hf("search-gen3", TagFamily.MIFARE_CLASSIC, "12345678"),
            Hf("search-gen4gtu", TagFamily.MIFARE_CLASSIC, "99AABBCC"),
            Hf("search-gdm", TagFamily.MIFARE_CLASSIC, "87654321"),
            Hf("search-jcop", TagFamily.MIFARE_CLASSIC, "3A2B1C0D"),
            Hf("search-ntag215", TagFamily.NTAG_ULTRALIGHT, "045E1FA2C36A80"),
            Hf("search-ulev1", TagFamily.NTAG_ULTRALIGHT, "04112233445566"),
            Hf("search-desfire", TagFamily.DESFIRE, "04335B9AC32680"),
            Hf("search-plus", TagFamily.MIFARE_PLUS, "04667A9AC32680"),
            Hf("search-15693", TagFamily.ISO15693, "E004015012345678"),
            Hf("search-iclass", TagFamily.ICLASS, "8E2F5A01F7FF12E0"),
            Hf("search-felica", TagFamily.FELICA, "012E4CD8A1B2C3D4"),
            Hf("search-14b", TagFamily.ISO14443B, "1234567890"),
            Hf("search-st25tb", TagFamily.ISO14443B, "5566778899020ED0"),
            Hf("search-legic", TagFamily.LEGIC, "3D0ACE42"),
            Hf("search-thinfilm", TagFamily.THINFILM, "http://www.proxmark.com"),
            Hf("search-topaz", TagFamily.TOPAZ, "77665544332211"),
            Hf("search-xerox", TagFamily.XEROX, "0A0B0C0D0E0F1011"),
            Hf("search-lto", TagFamily.LTO, "1234567890"),
            Hf("14a-reader-mfc1k", TagFamily.MIFARE_CLASSIC, "DEADBEEF"),
            Hf("14a-info-desfire", TagFamily.DESFIRE, "04335B9AC32680"),
            Hf("mf-info-mfc1k", TagFamily.MIFARE_CLASSIC, "DEADBEEF"),
            Hf("mf-info-gen1a", TagFamily.MIFARE_CLASSIC, "01020304"),
            Hf("mfu-info-ntag215", TagFamily.NTAG_ULTRALIGHT, "045E1FA2C36A80"),
            Hf("iclass-reader", TagFamily.ICLASS, "8E2F5A01F7FF12E0"),
            Hf("iclass-info-legacy", TagFamily.ICLASS, "8E2F5A01F7FF12E0"),
            Hf("15-reader", TagFamily.ISO15693, "E004015012345678"),
            Hf("felica-reader", TagFamily.FELICA, "012E4CD8A1B2C3D4")
        )
        for (case in expected) {
            val tag = parse("hf/${case.file}")
            assertEquals(case.file, case.family, tag.family)
            assertEquals(case.file, case.id, tag.uidOrId)
            assertEquals(case.file, TagFrequency.HF_13_56, tag.frequency)
            assertNotNull(case.file, tag.infoCommand)
        }
        assertNull(TagParser.parseTag(fixture("hf/search-none")))
    }

    @Test fun mifareDetailsComeFromTheClientsOwnLines() {
        assertEquals("--1k", parse("hf/search-mfc1k").mifareSizeFlag)
        assertEquals("--4k", parse("hf/search-mfc4k").mifareSizeFlag)
        assertEquals("--mini", parse("hf/search-mfcmini").mifareSizeFlag)
        assertNull(parse("hf/search-mfc1k").magicType)

        assertEquals(MagicCardType.GEN1A, parse("hf/search-gen1a").magicType)
        assertEquals(MagicCardType.GEN2_CUID, parse("hf/search-gen2").magicType)
        assertEquals(MagicCardType.GEN3, parse("hf/search-gen3").magicType)
        assertEquals(MagicCardType.GEN4, parse("hf/search-gen4gtu").magicType)
        assertEquals(MagicCardType.GDM, parse("hf/search-gdm").magicType)
        assertEquals(MagicCardType.GEN1A, parse("hf/mf-info-gen1a").magicType)

        val info = parse("hf/mf-info-mfc1k")
        assertEquals("Weak", info.prngStrength)
        assertTrue(info.summaryBadge.contains("Weak PRNG"))
    }

    @Test fun prngLinesOfHfMfInfoAndAutopwn() {
        fun prng(line: String) = TagParser.parseTag("[+]  UID: 01 02 03 04\n[+]  SAK: 08 [2]\n$line")!!.prngStrength
        // cmdhfmf.c print of the nonce tests
        assertEquals("Hard", prng("[+] Prng............... hard"))
        assertNull(prng("[!] Prng............... fail"))
        assertEquals("Static", prng("[+] Static nonce....... yes, even when nested"))
        assertEquals("Static encrypted", prng("[+] Static nonce....... yes\n[+] Static enc nonce... yes"))
        // `hf mf autopwn -v`
        assertEquals("Static encrypted", prng("[=] Card PRNG ..... STATIC ENCRYPTED"))
        assertEquals("Weak", prng("[=] Card PRNG ..... weak"))
    }

    @Test fun cardTypesComeFromTheTypeListAndHints() {
        assertEquals("MIFARE Mini", parse("hf/search-mfcmini").fields.first { it.first == "Type" }.second.take(11))
        assertEquals("NTAG 2xx", parse("hf/search-ntag215").title)
        assertEquals("NTAG 215", parse("hf/mfu-info-ntag215").title)
        assertEquals("MIFARE Ultralight EV1", parse("hf/search-ulev1").title)
        assertEquals("MIFARE DESFire EV2", parse("hf/search-desfire").title)
        assertEquals("HID iCLASS / PicoPass", parse("hf/search-iclass").title)
        assertEquals("HID iCLASS Legacy", parse("hf/iclass-info-legacy").title)
        assertEquals("HID iCLASS SE", parse("hf/iclass-info-se").title)
        assertEquals("ISO 14443-B (ST25TB / SRx)", parse("hf/search-st25tb").title)
        assertEquals("ISO 14443-B", parse("hf/search-14b").title)

        // SL1 behaves as MIFARE Classic, so the key recovery commands apply
        val sl1 = TagParser.parseTag(
            "[+]  UID: 04 11 22 33 44 55 66\n[+] ATQA: 00 44\n[+]  SAK: 08 [2]\n" +
                "[+] Possible types:\n[+]    MIFARE Plus EV1 2K in SL1\n[=] \n[?] Hint: Try `hf mfp info`"
        )!!
        assertEquals(TagFamily.MIFARE_CLASSIC, sl1.family)
        assertEquals("--2k", sl1.mifareSizeFlag)

        // hints of the application search, as `hf search` prints them for 14443-4 cards
        fun hinted(hint: String) = TagParser.parseTag(
            "[+]  UID: 04 11 22 33\n[+] ATQA: 00 04\n[+]  SAK: 20 [1]\n[?] Hint: Try $hint"
        )!!
        assertEquals(TagFamily.EMV, hinted("`emv` commands").family)
        assertEquals(TagFamily.SEOS, hinted("`hf seos` commands").family)
        assertEquals(TagFamily.NTAG424, hinted("`hf ntag424 info`").family)
        assertEquals(TagFamily.ST25TA, hinted("`hf st25ta info`").family)
        assertEquals(TagFamily.ICTEL, hinted("`hf ictel info`").family)
        val passport = hinted("`hf emrtd` commands")
        assertEquals(TagFamily.ISO14443A_OTHER, passport.family)
        assertEquals(listOf("eMRTD"), passport.applications)
        assertEquals("ISO 14443-A (eMRTD)", passport.title)
    }

    @Test fun savedKeyFilesAreNotDictionaries() {
        val (dump, key) = TagParser.extractSavedArtifacts(
            "[+] Loaded 1619 keys from dictionary file `/data/files/.proxmark3/dictionaries/mfc_default_keys.dic`\n" +
                "[+] Saved 1024 bytes to binary file `/data/files/hf-mf-DEADBEEF-dump.bin`"
        )
        assertEquals("/data/files/hf-mf-DEADBEEF-dump.bin", dump)
        assertNull(key)

        val (_, saved) = TagParser.extractSavedArtifacts(
            "[+] Saved 192 bytes to binary file `/data/files/hf-mf-DEADBEEF-key-001.bin`"
        )
        assertEquals("/data/files/hf-mf-DEADBEEF-key-001.bin", saved)
    }

    @Test fun writeFailuresOfTheClientAreSeen() {
        assertTrue(TagParser.hasWriteError("[!] Can't set magic card block: 0"))
        assertTrue(TagParser.hasWriteError("[=]   4 | 00 11 | ( fail ) key A"))
        assertTrue(TagParser.hasWriteError("[!] ⚠️  command execution time out"))
        assertTrue(TagParser.hasWriteError("[-] Cloning ( fail )"))
        // `lf t55xx restore` leaves block 0 as it was, then says it is done
        assertTrue(
            TagParser.hasWriteError("[!] Warning: the dump file contains a all zero config block.\n[+] Done!", "lf t55xx restore")
        )
        assertTrue(!TagParser.hasWriteError("[+] Done!\n[?] Hint: Try `lf hid reader` to verify"))
        assertTrue(TagParser.isWriteCommand("lf em 410x clone --id 0f0368568b"))
        assertTrue(TagParser.isWriteCommand("hf mf wrbl --blk 4 -d 00"))
        assertTrue(!TagParser.isWriteCommand("hf mf rdbl --blk 4"))
    }

    @Test fun hwStatusReportsTheAddOns() {
        // the section headers `hw status` prints from the firmware
        val caps = TagParser.parseCapabilities(
            DeviceCapabilities(), "hw status",
            "[#] Flash memory\n[#]   Init.................... ok\n" +
                "[#] Smart card module (ISO 7816)\n[#]   version................. v3.11 ( ok )"
        )!!
        assertTrue(caps.hasRdv4Flash)
        assertTrue(caps.hasRdv4Smartcard)
    }
}
