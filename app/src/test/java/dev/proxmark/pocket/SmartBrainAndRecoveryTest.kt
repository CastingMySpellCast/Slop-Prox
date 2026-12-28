package dev.proxmark.pocket

import dev.proxmark.pocket.nfc.PartialMfcDumpState
import dev.proxmark.pocket.nfc.PhoneNfcProtocol
import dev.proxmark.pocket.tools.AutopwnHudParser
import dev.proxmark.pocket.tools.AutopwnStageState
import dev.proxmark.pocket.tools.DumpIntelligence
import dev.proxmark.pocket.tools.IntelSeverity
import dev.proxmark.pocket.tools.KeyDictionaryStore
import dev.proxmark.pocket.tools.SmartKeyring
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartBrainAndRecoveryTest {

    @Test fun smartKeyringPrioritizesPersonalAndVaultKeysCachesAndAutoHarvests() {
        val tmpDir = Files.createTempDirectory("pm3-smart-keyring-").toFile()
        try {
            SmartKeyring.clearCacheForTest()
            val dictDir = File(tmpDir, "dictionaries").apply { mkdirs() }

            // Seed upstream default dictionary
            File(dictDir, "mfc_default_keys.dic").writeText(
                "# defaults\nFFFFFFFFFFFF\n112233445566\n"
            )
            // Seed custom_keys.dic with a site-specific key
            val customDic = KeyDictionaryStore.createDictionary(dictDir, SmartKeyring.CUSTOM_DICT_NAME)
            KeyDictionaryStore.addKeys(customDic, "AABB1122CCDD")

            // Seed a Vault MIFARE Classic 1K dump with a distinct custom key in Sector 0 trailer
            val dump = buildSyntheticMfc1kDump(
                uid4 = byteArrayOf(0x04, 0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte()),
                sector0KeyA = "DEADBEEF1234",
                sector0KeyB = "CAFEBABE5678"
            )
            File(tmpDir, "hf-mf-04A1B2C3-dump.bin").writeBytes(dump)
            File(tmpDir, "hf-mf-04A1B2C3-key.bin").writeBytes(ByteArray(192))

            // 1. Build smart dictionary: personal keys MUST appear before upstream defaults
            val res1 = SmartKeyring.buildSmartDictionary(tmpDir)
            assertEquals(SmartKeyring.SMART_DICT_NAME, res1.dictName)
            assertTrue(res1.file.isFile)
            assertTrue("Expected at least 3 personal/vault keys, got ${res1.personalKeys}", res1.personalKeys >= 3)

            val mergedKeys = KeyDictionaryStore.read(res1.file).keys
            assertEquals("AABB1122CCDD", mergedKeys.first())
            val idxVaultKey = mergedKeys.indexOf("DEADBEEF1234")
            val idxUpstreamOnly = mergedKeys.indexOf("112233445566")
            assertTrue("Vault key should come before upstream-only default", idxVaultKey in 0 until idxUpstreamOnly)

            // 2. Repeated call hits signature cache cleanly
            val res2 = SmartKeyring.buildSmartDictionary(tmpDir)
            assertEquals(res1.totalKeys, res2.totalKeys)

            // 3. Auto-harvest keys from what `hf mf fchk` printed for a card with one unknown key
            val consoleOut = fixture("hf/mf-fchk-1k")
            val extracted = SmartKeyring.extractKeysFromOutput(consoleOut)
            assertEquals(setOf("FFFFFFFFFFFF", "A0A1A2A3A4A5", "B0B1B2B3B4B5"), extracted.toSet())

            val added = SmartKeyring.autoHarvestKeys(tmpDir, null, null, consoleOut)
            assertEquals(3, added)
            val customKeysAfter = KeyDictionaryStore.read(customDic).keys
            assertTrue(customKeysAfter.contains("A0A1A2A3A4A5"))
            assertTrue(customKeysAfter.contains("B0B1B2B3B4B5"))

            // Smart dict rebuild automatically invalidates cache and picks up harvested keys
            val res3 = SmartKeyring.buildSmartDictionary(tmpDir)
            assertTrue(res3.personalKeys > res1.personalKeys)
            assertTrue(KeyDictionaryStore.read(res3.file).keys.take(res3.personalKeys).contains("B0B1B2B3B4B5"))

            // 4. Known-Vault UID detection finds both dump and keyfile
            val known = SmartKeyring.findExistingVaultCard(tmpDir, "04 A1 B2 C3")
            assertNotNull(known)
            assertEquals("hf-mf-04A1B2C3-dump.bin", known!!.dumpFile.name)
            assertEquals("hf-mf-04A1B2C3-key.bin", known.keyFile?.name)
            assertNull(SmartKeyring.findExistingVaultCard(tmpDir, "DEADBEEF"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test fun keysAreTakenFromEveryLineInWhichTheClientNamesOne() {
        // `hf mf autopwn` against a simulated card: found lines, then a table with letter results
        val autopwn = fixture("hf/mf-autopwn-partial")
        assertEquals(
            setOf("FFFFFFFFFFFF", "A0A1A2A3A4A5", "B0B1B2B3B4B5"),
            SmartKeyring.extractKeysFromOutput(autopwn).toSet()
        )
        // the table alone is enough
        val table = autopwn.lines().filterNot { "found valid key" in it }.joinToString("\n")
        assertTrue(SmartKeyring.extractKeysFromOutput(table).contains("B0B1B2B3B4B5"))

        // formats of cmdhfmfhard.c and cmdhfmf.c that the simulator cannot produce
        val others = "[=]      13 |  123456 | Brute force completed. Key found:          8829DA9DAF76 " +
            "|                         0 |            0s \n" +
            "[+] Sector 0 key A... 112233445566\n" +
            "[+] UID: 01020304 Sector 03 key B [ AABBCCDDEEFF ]\n" +
            "[=] Reader is trying authenticate with: Key A, sector 00: [665544332211]\n" +
            "[=] --[ 000000000001 ]-- has been inserted for unknown keys where res is 0\n" +
            "[+]  002 | 011 | ------------ | 0 | ------------ | 0\n" +
            // the `Key A:`/`Key B=` labeled form (distinct from the three-dot "key A..." form above)
            "[+] Key A: 010203040506"
        assertEquals(
            setOf("8829DA9DAF76", "112233445566", "AABBCCDDEEFF", "665544332211", "010203040506"),
            SmartKeyring.extractKeysFromOutput(others).toSet()
        )
    }

    @Test fun numberedKeyFilesAreNotTakenForDumps() {
        val tmp = java.nio.file.Files.createTempDirectory("vault").toFile()
        try {
            File(tmp, "hf-mf-04A1B2C3-key-001.bin").writeBytes(ByteArray(192))
            assertNull(SmartKeyring.findExistingVaultCard(tmp, "04A1B2C3"))
            File(tmp, "hf-mf-04A1B2C3-dump-001.bin").writeBytes(ByteArray(1024))
            val known = SmartKeyring.findExistingVaultCard(tmp, "04A1B2C3")
            assertEquals("hf-mf-04A1B2C3-dump-001.bin", known?.dumpFile?.name)
            assertEquals("hf-mf-04A1B2C3-key-001.bin", known?.keyFile?.name)
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun fixture(path: String): String =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("pm3/$path.txt")) { path }
            .bufferedReader().readText()

    @Test fun dumpIntelligenceAnalyzesMifareClassicKeysValueBlocksLockedTrailersAndNtag() {
        // 1. MIFARE Classic 1K with MAD Sector 0, custom Sector 1, locked trailer Sector 2,
        //    valid Value Block in block 1, and embedded ASCII text in block 2.
        val mfc = buildSyntheticMfc1kDump(
            uid4 = byteArrayOf(0x04, 0x11, 0x22, 0x33),
            sector0KeyA = "A0A1A2A3A4A5",
            sector0KeyB = "FFFFFFFFFFFF"
        )
        // Put a custom key on Sector 1 trailer (block 7 = offset 112)
        val sec1KeyA = PhoneNfcProtocol.hexToBytes("1337C0DECAFE")!!
        System.arraycopy(sec1KeyA, 0, mfc, 7 * 16, 6)

        // Set Sector 2 trailer (block 11 = offset 176) access bits to permanently locked `111` (FF 07 80 -> C1=0,C2=0,C3=1;
        // for C1=1,C2=1,C3=1 on block 3: b7 bit7=1, b8 bit3=1, b8 bit7=1 -> e.g. 0x00, 0x80, 0x88)
        mfc[11 * 16 + 6] = 0x00
        mfc[11 * 16 + 7] = 0x80.toByte()
        mfc[11 * 16 + 8] = 0x88.toByte()

        // Put a valid MIFARE Value Block (balance = 2500, addr = 0x01) into block 1 (offset 16)
        val vb = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2500)
            .putInt(2500.inv())
            .putInt(2500)
            .put(0x01.toByte())
            .put(0xFE.toByte())
            .put(0x01.toByte())
            .put(0xFE.toByte())
            .array()
        System.arraycopy(vb, 0, mfc, 16, 16)
        assertTrue(DumpIntelligence.isMifareValueBlock(mfc, 16))
        assertFalse(DumpIntelligence.isMifareValueBlock(mfc, 32))

        // Put printable ASCII in block 2 (offset 32)
        val text = "LAB-BADGE-42".toByteArray(Charsets.US_ASCII)
        System.arraycopy(text, 0, mfc, 32, text.size)

        val report = DumpIntelligence.analyze(mfc)
        assertNotNull(report)
        assertEquals(16, report!!.totalSectors)
        assertEquals(15, report.defaultKeySectors)
        assertEquals(1, report.customKeySectors)
        assertEquals(1, report.valueBlockCount)
        assertTrue(report.hasMad)
        assertTrue(report.extractedStrings.any { it.contains("LAB-BADGE-42") })
        assertTrue(report.findings.any { it.severity == IntelSeverity.WARN && it.label.contains("permanently locked") })
        assertTrue(report.findings.any { it.label.contains("Value / Purse") })
        assertTrue(report.cloneRecommendation.contains("Gen1A"))

        // 2. NTAG213 raw dump (180 bytes = 45 pages) with NDEF TLV at page 4 and static lock bits set at page 2
        val ntag = ByteArray(180)
        // UID bytes
        ntag[0] = 0x04; ntag[1] = 0xAA.toByte(); ntag[2] = 0xBB.toByte()
        // Page 2 bytes 10..11 = static lock bytes non-zero
        ntag[10] = 0x0F; ntag[11] = 0x00
        // Page 4 byte 16 = Type 2 NDEF TLV 0x03 + URI string
        ntag[16] = 0x03
        val url = "proxmark.org".toByteArray(Charsets.US_ASCII)
        System.arraycopy(url, 0, ntag, 20, url.size)

        val ntagReport = DumpIntelligence.analyze(ntag)
        assertNotNull(ntagReport)
        assertEquals(45, ntagReport!!.totalSectors)
        assertTrue(ntagReport.findings.any { it.severity == IntelSeverity.WARN && it.label.contains("Static lock") })
        assertTrue(ntagReport.extractedStrings.any { it.contains("proxmark.org") })
        assertTrue(ntagReport.cloneRecommendation.contains("Static lock"))
    }

    @Test fun autopwnHudParserTracksStagesNeonCoresAndRecoveredKeyCounts() {
        assertTrue(AutopwnHudParser.shouldTrack("hf mf autopwn --1k -f pocket_smart_keys"))
        assertTrue(AutopwnHudParser.shouldTrack("hf mf hardnested --blk 0 -a -k FFFFFFFFFFFF --tblk 4 --ta"))
        assertTrue(AutopwnHudParser.shouldTrack("hf iclass loclass"))
        assertFalse(AutopwnHudParser.shouldTrack("hf search"))

        var state = AutopwnHudParser.initial("hf mf autopwn --1k -f pocket_smart_keys", nowMs = 1000L)
        assertTrue(state.active)
        assertEquals("Smart Autopwn", state.commandTitle)

        // the client's own banner on entering each sub-stage (cmdhfmf.c); see mf-autopwn-partial.txt
        state = AutopwnHudParser.ingest(state, "[=] --- Enter dictionary recovery mode -----------------------------")
        assertTrue(state.stageLabel.contains("Fast Key Check"))

        state = AutopwnHudParser.ingest(state, "[=] Start using 8 threads and NEON SIMD core")
        assertEquals(8, state.cpuCores)
        assertEquals("NEON", state.simdLabel)
        assertTrue(state.stageLabel.contains("Hardnested (8 cores · NEON)"))

        // the end-of-attack summary when it keeps a partial set (cmdhfmf.c, attack_failed: label)
        state = AutopwnHudParser.ingest(state, "[=] Keeping the 24 keys recovered so far")
        assertEquals(24, state.keysRecovered)
        assertTrue(state.detail.contains("24 sector key"))

        // the real per-block read progress while dumping (cmdhfmf.c: "Sector... %2d block...%2d")
        state = AutopwnHudParser.ingest(state, "[+] Sector...  12 block... 51 ( ok )")
        assertTrue(state.stageLabel.contains("Dumping Memory"))
        assertTrue(state.detail.contains("sector 12"))

        // the key table's own legend, and a found-key note naming the next attack, print after
        // dumping starts (mf-autopwn-partial.txt); neither may move the stage back
        state = AutopwnHudParser.ingest(state, "[=] --  D:Dictionary / S:darkSide / U:User / R:Reused / N:Nested  --")
        state = AutopwnHudParser.ingest(state, "[=] --  H:Hardnested / C:statiCnested / A:keyA                    --")
        state = AutopwnHudParser.ingest(
            state,
            "[+] Target sector   0 key type A -- found valid key [ FFFFFFFFFFFF ] (used for nested / hardnested attack)"
        )
        assertTrue(state.stageLabel.contains("Dumping Memory"))

        state = AutopwnHudParser.ingest(state, "[=] Dumping card content to emulator memory (Cmd Error: 04 can occur)")
        assertTrue(state.stageLabel.contains("Dumping Memory"))
    }

    // the lines of cmdhfmf.c and mifarehost.c that autopwn prints without -v
    private fun found(sector: Int) =
        "[+] Target sector   $sector key type A -- found valid key [ FFFFFFFFFFFF ]\n"

    private fun AutopwnStageState.after(vararg lines: String) =
        lines.fold(this) { state, line -> AutopwnHudParser.ingest(state, line) }

    @Test fun autopwnHudParserFollowsTheAttacksWithoutVerboseBanners() {
        val start = AutopwnHudParser.initial("hf mf autopwn --1k", nowMs = 1000L)
        val darkside = start.after(
            "[=] Running strategy 1\n",
            "[=] Running darkside ..........\n",
            "[+] found 1 candidate key\n",
            "[+] Found valid key [ FFFFFFFFFFFF ]\n",
            found(0)
        )
        assertTrue(darkside.stageLabel, darkside.stageLabel.contains("Darkside"))
        assertEquals(1, darkside.keysRecovered)

        val nested = darkside.after(
            "[+] Found 3 key candidates\n",
            "[+] Target block    4 key type A -- found valid key [ FFFFFFFFFFFF ]\n",
            found(1)
        )
        assertTrue(nested.stageLabel, nested.stageLabel.contains("Nested Attack"))
        assertEquals(2, nested.keysRecovered)

        val hard = nested.after(
            "[-] Tag isn't vulnerable to Nested Attack (PRNG is probably not predictable).\n" +
                "[-] Nested attack failed --> try hardnested\n"
        )
        assertTrue(hard.stageLabel, hard.stageLabel.contains("Hardnested"))

        val static = darkside.after(
            "[+] Found 2 key candidates\n",
            "[+] target block    4 key type A -- found valid key [ FFFFFFFFFFFF ]\n",
            found(1),
            "[+] Found 2 key candidates\n"
        )
        assertTrue(static.stageLabel, static.stageLabel.contains("StaticNested"))
        assertEquals(2, static.keysRecovered)
    }

    @Test fun aKeyCheckOfOneBlockIsNotTakenForANestedAttack() {
        val state = AutopwnHudParser.initial("hf mf fchk --blk 4 -a", nowMs = 1000L).after(
            "[=] Running strategy 1\n",
            "[+] Target block    4 key type A -- found valid key [ FFFFFFFFFFFF ]\n"
        )
        assertTrue(state.stageLabel, state.stageLabel.contains("Fast Key Check"))
        assertEquals(1, state.keysRecovered)
    }

    @Test fun autopwnHudParserTracksLoclassFromItsOwnStartBanner() {
        // elite_crack.c, bruteforceDump: the literal word "loclass" in its own output only ever
        // appears on failure ("loclass key recovery( fail )"), too late to announce the stage;
        // "bruteforce using N threads" is what actually marks it starting.
        var state = AutopwnHudParser.initial("hf iclass loclass -f iclass_mac_attack.bin", nowMs = 1000L)
        assertEquals("iCLASS Loclass", state.commandTitle)

        state = AutopwnHudParser.ingest(state, "[+] bruteforce using 4 threads")
        assertTrue(state.stageLabel.contains("iCLASS Loclass"))

        // a later failure naming "loclass" must not be mistaken for a fresh start
        val beforeFailure = state
        state = AutopwnHudParser.ingest(state, "[!!] loclass key recovery( fail )")
        assertEquals(beforeFailure.stageLabel, state.stageLabel)
    }

    @Test fun partialMfcDumpStateAndFastKeyBCandidatesSupportFastZeroZombieResume() {
        val keyA = PhoneNfcProtocol.hexToBytes("112233445566")!!
        val trailerB = PhoneNfcProtocol.hexToBytes("AABBCCDDEEFF")!!
        val candidates = PhoneNfcProtocol.fastKeyBCandidates(
            keyA = keyA,
            trailerKeyB = trailerB,
            discoveredUnique = listOf("998877665544", "112233445566")
        )
        val hexOrder = candidates.map(PhoneNfcProtocol::bytesToCompactHex)
        // 1) Trailer Key B first (1-shot verify!), 2) Key A, 3) discovered keys (deduped), 4) defaults
        assertEquals("AABBCCDDEEFF", hexOrder[0])
        assertEquals("112233445566", hexOrder[1])
        assertEquals("998877665544", hexOrder[2])
        assertEquals("FFFFFFFFFFFF", hexOrder[3])
        assertEquals(hexOrder.size, hexOrder.toSet().size)

        // All-zero trailer Key B (unreadable Key B) is skipped so Key A is probed first
        val noTrailerCandidates = PhoneNfcProtocol.fastKeyBCandidates(
            keyA = keyA,
            trailerKeyB = ByteArray(6),
            discoveredUnique = emptyList()
        ).map(PhoneNfcProtocol::bytesToCompactHex)
        assertEquals("112233445566", noTrailerCandidates[0])

        // PartialMfcDumpState tracks remaining sectors and matches only same UID + geometry
        val completed = BooleanArray(16) { it < 6 }
        val partial = PartialMfcDumpState(
            uidCompact = "04A1B2C3",
            sectorCount = 16,
            dumpBytes = ByteArray(1024),
            keyBin = ByteArray(192),
            foundKeyAHex = List(16) { if (it < 6) "FFFFFFFFFFFF" else null },
            foundKeyBHex = List(16) { if (it < 6) "FFFFFFFFFFFF" else null },
            completedSectors = completed,
            discoveredKeys = setOf("FFFFFFFFFFFF")
        )
        assertEquals(6, partial.completedCount)
        assertEquals(6, partial.nextRemainingSector)
        assertFalse(partial.isComplete)
        assertTrue(partial.canResumeFor("04a1b2c3", 16, 1024))
        assertFalse(partial.canResumeFor("DEADBEEF", 16, 1024))
        assertFalse(partial.canResumeFor("04A1B2C3", 40, 4096))
    }

    private fun buildSyntheticMfc1kDump(
        uid4: ByteArray,
        sector0KeyA: String,
        sector0KeyB: String
    ): ByteArray {
        val bytes = ByteArray(1024)
        // Block 0: 4-byte UID + BCC + SAK=08 + ATQA=04 00
        System.arraycopy(uid4, 0, bytes, 0, 4)
        bytes[4] = (uid4[0].toInt() xor uid4[1].toInt() xor uid4[2].toInt() xor uid4[3].toInt()).toByte()
        bytes[5] = 0x08
        bytes[6] = 0x04
        bytes[7] = 0x00

        val defKey = PhoneNfcProtocol.hexToBytes("FFFFFFFFFFFF")!!
        val transportBits = byteArrayOf(0xFF.toByte(), 0x07, 0x80.toByte(), 0x69)
        for (s in 0 until 16) {
            val trailerOff = (s * 4 + 3) * 16
            val kA = if (s == 0) PhoneNfcProtocol.hexToBytes(sector0KeyA)!! else defKey
            val kB = if (s == 0) PhoneNfcProtocol.hexToBytes(sector0KeyB)!! else defKey
            System.arraycopy(kA, 0, bytes, trailerOff, 6)
            System.arraycopy(transportBits, 0, bytes, trailerOff + 6, 4)
            System.arraycopy(kB, 0, bytes, trailerOff + 10, 6)
        }
        return bytes
    }
}
