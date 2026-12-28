package dev.proxmark.pocket

import dev.proxmark.pocket.nfc.PartialMfcDumpState
import dev.proxmark.pocket.nfc.PhoneNfcProtocol
import dev.proxmark.pocket.tools.AutopwnHudParser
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

            // 3. Auto-harvest keys from live Iceman output (bracket + table + labeled formats)
            val consoleOut = """
                [+] found valid key [ 998877665544 ]
                [+] -----+-----+--------------+---+--------------+----
                [+]  Sec | Blk | key A        |res| key B        |res
                [+] -----+-----+--------------+---+--------------+----
                [+]  000 | 003 | AABB1122CCDD | 1 | 1234567890AB | D
                [+]  001 | 007 | ------------ | 0 | FEDCBA098765 | N
                [+] -----+-----+--------------+---+--------------+----
                [+] Key A: 010203040506
            """.trimIndent()
            val extracted = SmartKeyring.extractKeysFromOutput(consoleOut)
            assertTrue(extracted.containsAll(listOf("998877665544", "AABB1122CCDD", "1234567890AB", "FEDCBA098765", "010203040506")))

            val added = SmartKeyring.autoHarvestKeys(tmpDir, null, null, consoleOut)
            assertEquals(4, added) // AABB1122CCDD already existed in custom_keys.dic
            val customKeysAfter = KeyDictionaryStore.read(customDic).keys
            assertTrue(customKeysAfter.contains("998877665544"))
            assertTrue(customKeysAfter.contains("FEDCBA098765"))

            // Smart dict rebuild automatically invalidates cache and picks up harvested keys
            val res3 = SmartKeyring.buildSmartDictionary(tmpDir)
            assertTrue(res3.totalKeys > res1.totalKeys)
            assertTrue(KeyDictionaryStore.read(res3.file).keys.contains("998877665544"))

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

        state = AutopwnHudParser.ingest(state, "[+] loaded 1420 keys from dictionary file `pocket_smart_keys.dic`")
        assertTrue(state.stageLabel.contains("Fast Key Check"))

        state = AutopwnHudParser.ingest(state, "[=] Start using 8 threads and NEON SIMD core")
        assertEquals(8, state.cpuCores)
        assertEquals("NEON", state.simdLabel)
        assertTrue(state.stageLabel.contains("Hardnested (8 cores · NEON)"))

        state = AutopwnHudParser.ingest(state, "[+] found 24 / 32 keys")
        assertEquals(24, state.keysRecovered)
        assertTrue(state.detail.contains("24 / 32"))

        state = AutopwnHudParser.ingest(state, "[+] dumping sector 12...")
        assertTrue(state.stageLabel.contains("Dumping Memory"))
        assertTrue(state.detail.contains("sector 12"))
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
