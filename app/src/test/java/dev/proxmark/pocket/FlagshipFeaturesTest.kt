package dev.proxmark.pocket

import android.content.Context
import dev.proxmark.pocket.terminal.TerminalMacro
import dev.proxmark.pocket.terminal.TerminalMacroStore
import dev.proxmark.pocket.tools.AccessBitsPreset
import dev.proxmark.pocket.tools.DumpDiff
import dev.proxmark.pocket.tools.DumpInspector
import dev.proxmark.pocket.tools.KeyDictionaryStore
import dev.proxmark.pocket.tools.StructuredDump
import dev.proxmark.pocket.transport.BleHandshakePolicy
import dev.proxmark.pocket.transport.MtuFallbackGuard
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FlagshipFeaturesTest {

    @Test fun mifareEditorRecalculatesBccAndBlocksInvalidAccessBits() {
        val dump = ByteArray(1024)
        // Start with valid factory trailers
        for (sec in 0 until 16) {
            val off = (sec * 4 + 3) * 16
            dump[off + 6] = 0xFF.toByte()
            dump[off + 7] = 0x07
            dump[off + 8] = 0x80.toByte()
            dump[off + 9] = 0x69
        }

        // Update 4-byte UID -> BCC must auto-compute (DE ^ AD ^ BE ^ EF = 0x22)
        val withUid = DumpInspector.withUpdatedUid4(dump, "DEADBEEF", sakHex = "08", atqaHex = "0400")
        assertNotNull(withUid)
        assertEquals(0x22.toByte(), withUid!![4])
        val parsed = DumpInspector.inspectBytes(withUid)!!
        assertEquals("DE AD BE EF", parsed.uidHex)
        assertEquals(true, parsed.bccValid)
        assertEquals("08", parsed.sakHex)
        assertEquals("04 00", parsed.atqaHex)

        // All 4 AccessBitsPresets must produce valid sector trailers
        for (preset in AccessBitsPreset.entries) {
            val updated = DumpInspector.withUpdatedSectorTrailer(
                withUid,
                sectorIndex = 1,
                keyAHex = "A0A1A2A3A4A5",
                accessHex3 = preset.hex3,
                userByteHex = "69",
                keyBHex = "B0B1B2B3B4B5"
            )
            assertNotNull("Preset ${preset.label} (${preset.hex3}) must validate", updated)
            val sec1 = DumpInspector.inspectBytes(updated!!)!!.sectors[1]
            assertTrue(sec1.accessValid)
            assertEquals("A0A1A2A3A4A5", sec1.keyA)
            assertEquals("B0B1B2B3B4B5", sec1.keyB)
        }

        // Invalid complement access bits MUST be rejected so sectors cannot be bricked
        assertNull(
            DumpInspector.withUpdatedSectorTrailer(
                withUid, 1, "FFFFFFFFFFFF", "000000", "69", "FFFFFFFFFFFF"
            )
        )
        assertNull(
            DumpInspector.withUpdatedSectorTrailer(
                withUid, 1, "FFFFFFFFFFFF", "123456", "69", "FFFFFFFFFFFF"
            )
        )

        // Arbitrary block edit succeeds on valid 32 hex chars and rejects malformed input
        val editedBlk = DumpInspector.withUpdatedBlock(withUid, 4, "00112233445566778899AABBCCDDEEFF")
        assertNotNull(editedBlk)
        assertEquals(0x11.toByte(), editedBlk!![4 * 16 + 1])
        assertNull(DumpInspector.withUpdatedBlock(withUid, 4, "ZZZZ"))
        assertNull(DumpInspector.withUpdatedBlock(withUid, 99, "00112233445566778899AABBCCDDEEFF"))
    }

    @Test fun ntagInspectorDecodesUidBccNdefAndEditsPages() {
        val ntag = ByteArray(180) // NTAG213 = 45 pages * 4 bytes
        // 7-byte UID: 04 11 22 33 44 55 66
        ntag[0] = 0x04; ntag[1] = 0x11; ntag[2] = 0x22
        ntag[3] = (0x88 xor 0x04 xor 0x11 xor 0x22).toByte() // BCC0
        ntag[4] = 0x33; ntag[5] = 0x44; ntag[6] = 0x55; ntag[7] = 0x66
        ntag[8] = (0x33 xor 0x44 xor 0x55 xor 0x66).toByte() // BCC1
        ntag[10] = 0x00; ntag[11] = 0x00 // static lock
        // CC: E1 10 12 00
        ntag[12] = 0xE1.toByte(); ntag[13] = 0x10; ntag[14] = 0x12; ntag[15] = 0x00
        // User NDEF ASCII starting at page 4 (offset 16)
        "https://rfid.test".toByteArray(Charsets.US_ASCII).copyInto(ntag, 16)

        val any = DumpInspector.inspectAnyBytes(ntag)
        assertTrue(any is StructuredDump.Ntag)
        val summary = (any as StructuredDump.Ntag).summary
        assertEquals(45, summary.pageCount)
        assertEquals("04 11 22 33 44 55 66", summary.uidHex)
        assertTrue(summary.bcc0Valid)
        assertTrue(summary.bcc1Valid)
        assertEquals("E1 10 12 00", summary.capabilityContainerHex)
        assertTrue(summary.ndefPreview!!.contains("https://rfid.test"))
        assertEquals("PWD", summary.pages[43].role)
        assertEquals("PACK", summary.pages[44].role)

        // Edit PWD page 43 and corrupt BCC0 to verify detection
        val edited = DumpInspector.withUpdatedNtagPage(ntag, 43, "12345678")!!
        assertEquals("12 34 56 78", DumpInspector.inspectNtagBytes(edited)!!.pages[43].hex)
        edited[3] = (edited[3].toInt() xor 0xFF).toByte()
        assertFalse(DumpInspector.inspectNtagBytes(edited)!!.bcc0Valid)
    }

    @Test fun t55xxInspectorDecodesBlock0ConfigurationBitfields() {
        val t55 = ByteArray(48) // Page 0 (8 blocks) + Page 1 (4 blocks)
        // EM410x style Block 0: RF/64 (0x00140000) | Manchester (0x00008000) | MaxBlock 2 (2 << 5 = 0x40) = 0x00148040
        t55[0] = 0x00; t55[1] = 0x14; t55[2] = 0x80.toByte(); t55[3] = 0x40
        val dump = DumpInspector.inspectAnyBytes(t55) as StructuredDump.T55xx
        assertEquals(12, dump.summary.blocks.size)
        assertEquals("RF/64", dump.summary.config.bitrateLabel)
        assertEquals("Manchester", dump.summary.config.modulationLabel)
        assertEquals(2, dump.summary.config.maxBlock)
        assertFalse(dump.summary.config.passwordMode)
        assertFalse(dump.summary.config.sequenceTerminator)

        // Mutate Block 0 to HID/FSK2a + RF/50 + MaxBlock 3 + PWD + ST: 0x00107078
        val updated = DumpInspector.withUpdatedT55xxBlock(t55, 0, "00107078")!!
        val cfg2 = DumpInspector.inspectT55xxBytes(updated)!!.config
        assertEquals("RF/50", cfg2.bitrateLabel)
        assertEquals("FSK2a", cfg2.modulationLabel)
        assertEquals(3, cfg2.maxBlock)
        assertTrue(cfg2.passwordMode)
        assertTrue(cfg2.sequenceTerminator)
    }

    @Test fun dumpDiffHighlightsExactChangedBytesAndSizes() {
        val a = ByteArray(64) { it.toByte() }
        val b = a.copyOf()
        assertTrue(DumpDiff.diff("a.bin", a, "b.bin", b).identical)

        b[2] = 0xFF.toByte()
        b[35] = 0xAA.toByte()
        val res = DumpDiff.diff("a.bin", a, "b.bin", b, rowWidth = 16)
        assertFalse(res.identical)
        assertEquals(2, res.differingBytes)
        assertEquals(2, res.differingRows)
        assertEquals(setOf(2), res.rows[0].changedByteIndices)
        assertTrue(res.rows[1].changedByteIndices.isEmpty())
        assertEquals(setOf(3), res.rows[2].changedByteIndices)

        // Different sizes don't crash and flag extra trailing bytes
        val shorter = ByteArray(16) { it.toByte() }
        val diffSize = DumpDiff.diff("a.bin", a, "short.bin", shorter, rowWidth = 16)
        assertEquals(48, diffSize.differingBytes)
        assertEquals(3, diffSize.differingRows)
    }

    @Test fun keyDictionaryStoreValidatesDeduplicatesAndPersistsKeys() {
        val dir = Files.createTempDirectory("dict-test-").toFile()
        try {
            val file = KeyDictionaryStore.createDictionary(dir, "My Office Keys!!", listOf("ffffffffffff"))
            assertEquals("My_Office_Keys.dic", file.name)

            val (added, rejected) = KeyDictionaryStore.addKeys(
                file,
                "a0:a1:a2:a3:a4:a5\nFFFFFFFFFFFF\n0x19920427\nINVALID_KEY\n12345\n0011223344556677"
            )
            assertEquals(3, added) // A0A1A2A3A4A5 (12), 19920427 (8), 0011223344556677 (16); FFFFFFFFFFFF deduped
            assertEquals(listOf("INVALID_KEY", "12345"), rejected)

            val parsed = KeyDictionaryStore.read(file)
            assertEquals(
                listOf("FFFFFFFFFFFF", "A0A1A2A3A4A5", "19920427", "0011223344556677"),
                parsed.keys
            )
            assertTrue(parsed.headerComments.isNotEmpty())

            assertTrue(KeyDictionaryStore.removeKey(file, "a0a1a2a3a4a5"))
            assertFalse(KeyDictionaryStore.removeKey(file, "DEADBEEFCAFE"))
            assertEquals(3, KeyDictionaryStore.read(file).keys.size)
            assertEquals(1, KeyDictionaryStore.listDictionaries(dir).size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun waveformCursorMathAndTraceTimelineParserWorkAccurately() {
        assertEquals(64, WaveformCursorMath.deltaSamples(100, 164))
        assertEquals(64, WaveformCursorMath.nearestRfClock(62))
        assertTrue(WaveformCursorMath.formatMeasurement(100, 164).contains("RF/64"))
        assertTrue(WaveformCursorMath.formatMeasurement(100, 125).contains("half-bit of RF/50"))

        val esc = 27.toChar()
        val rawTrace = """
            [=]       Start |        End | Src | Data (! denotes parity error)                                           | CRC | Annotation
            [=] ------------+------------+-----+-------------------------------------------------------------------------+-----+--------------------
                      0 |        992 | ${esc}[36mRdr${esc}[0m |52                                                                       |     | WUPA
                   2228 |       4596 | ${esc}[32mTag${esc}[0m |04  00                                                                   |     |
                  19072 |      29536 | Rdr |93  70  04  a1  b2  c3  d4  58  c7                                       |  ok | SELECT_UID
                        |            |     |aa  bb                                                                   |     | cont
                  30772 |      34292 | Tag |08! b6  dd                                                               | err | SAK
        """.trimIndent()

        val frames = TraceTimelineParser.parse(rawTrace)
        assertEquals(4, frames.size)
        assertTrue(frames[0].isReader)
        assertEquals("52", frames[0].dataHex)
        assertEquals("WUPA", frames[0].annotation)

        assertFalse(frames[1].isReader)
        assertEquals(2228L - 992L, frames[1].deltaFromPrev)

        // Continuation line merged cleanly into frame #3
        assertEquals("93 70 04 A1 B2 C3 D4 58 C7 AA BB", frames[2].dataHex)
        assertEquals(TraceCrcState.OK, frames[2].crcState)
        assertTrue(frames[2].annotation.contains("SELECT_UID"))

        // Parity & CRC errors detected on frame #4
        assertTrue(frames[3].hasParityError)
        assertEquals(TraceCrcState.ERROR, frames[3].crcState)
    }

    @Test fun bleHandshakePolicyAndMtuFallbackGuardHardenBleConnections() {
        assertTrue(BleHandshakePolicy.shouldRetryGattStatus(133, attempt = 0))
        assertFalse(BleHandshakePolicy.shouldRetryGattStatus(133, attempt = 1))
        assertFalse(BleHandshakePolicy.shouldRetryGattStatus(8, attempt = 0))
        assertFalse(BleHandshakePolicy.shouldRetryGattStatus(null, attempt = 0))

        // Case 1: peripheral ignores requestMtu -> watchdog fires discoverServices once after timeout
        val fires = AtomicInteger(0)
        val latch = CountDownLatch(1)
        val guard = MtuFallbackGuard(timeoutMs = 80L) {
            fires.incrementAndGet()
            latch.countDown()
        }
        guard.start()
        assertTrue("Expected MTU fallback watchdog to trigger discoverServices", latch.await(2, TimeUnit.SECONDS))
        guard.triggerNow() // late onMtuChanged must NOT trigger a second discovery!
        assertEquals(1, fires.get())

        // Case 2: onMtuChanged arrives before timeout -> triggerNow fires once and cancels watchdog
        val fires2 = AtomicInteger(0)
        val guard2 = MtuFallbackGuard(timeoutMs = 100L) { fires2.incrementAndGet() }
        guard2.start()
        guard2.triggerNow()
        Thread.sleep(160L)
        assertEquals(1, fires2.get())
    }

    @Test fun terminalMacrosFlagAutocompleteFontSizeAndApplicationSessionWork() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences("macro_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = TerminalMacroStore(prefs)
        assertTrue(store.load().isNotEmpty())
        store.save(listOf(TerminalMacro("m1", "Quick Sniff", "hf 14a sniff")))
        assertEquals("hf 14a sniff", TerminalMacroStore(prefs).load().single().command)

        // PocketModel flag-level autocomplete + font size stepper + transcript save + PocketApplication singleton
        val pocketApp = ctx as? PocketApplication
        val m1 = PocketModel(ctx)
        val m2 = PocketModel(ctx)
        if (pocketApp != null) {
            assertSame(pocketApp.sessionManager, m1.session)
            assertSame(m1.session, m2.session)
        }

        val flagHints = m1.autocompleteSuggestions("hf mf autopwn ")
        assertTrue("Expected flag suggestions for `hf mf autopwn `, got $flagHints", flagHints.any { it.contains("--1k") || it.contains("-f") })
        val dashHints = m1.autocompleteSuggestions("hf mf autopwn -f")
        assertTrue("Expected `-f` match, got $dashHints", dashHints.any { it.endsWith("-f") })

        val startSize = m1.terminalFontSizeSp
        m1.increaseTerminalFont()
        assertEquals((startSize + 1).coerceAtMost(18), m1.terminalFontSizeSp)
        repeat(20) { m1.decreaseTerminalFont() }
        assertEquals(10, m1.terminalFontSizeSp)

        m1.appendOutput("hello proxmark\n")
        val savedLog = m1.saveTranscriptToVault()
        assertNotNull(savedLog)
        assertTrue(savedLog!!.isFile)
        assertTrue(savedLog.readText().contains("hello proxmark"))
        savedLog.delete()
    }

    @Test fun dumpInteropRoundTripsIcemanJsonFlipperMctAndStrips56ByteMfuHeader() {
        // 1. MIFARE Classic 1K -> Iceman JSON / Flipper .nfc / MCT .mct round-trip
        val mfc = ByteArray(1024)
        for (sec in 0 until 16) {
            val off = (sec * 4 + 3) * 16
            for (i in 0 until 6) mfc[off + i] = if (sec == 0) 0xA0.toByte() else 0xFF.toByte()
            mfc[off + 6] = 0xFF.toByte(); mfc[off + 7] = 0x07; mfc[off + 8] = 0x80.toByte(); mfc[off + 9] = 0x69
            for (i in 10 until 16) mfc[off + i] = 0xB1.toByte()
        }
        val mfcReady = DumpInspector.withUpdatedUid4(mfc, "11223344", sakHex = "08", atqaHex = "0400")!!

        val icemanJson = dev.proxmark.pocket.tools.DumpInterop.toIcemanJson(mfcReady)!!
        assertTrue(icemanJson.contains("\"FileType\": \"mfc v2\""))
        assertTrue(icemanJson.contains("\"UID\": \"11223344\""))
        assertTrue(mfcReady.contentEquals(dev.proxmark.pocket.tools.DumpInterop.parseIcemanJson(icemanJson)!!))

        val flipperNfc = dev.proxmark.pocket.tools.DumpInterop.toFlipperNfc(mfcReady)!!
        assertTrue(flipperNfc.contains("Filetype: Flipper NFC device"))
        assertTrue(flipperNfc.contains("Block 0: 11 22 33 44"))
        assertTrue(mfcReady.contentEquals(dev.proxmark.pocket.tools.DumpInterop.parseFlipperNfc(flipperNfc)!!))

        val mct = dev.proxmark.pocket.tools.DumpInterop.toMctText(mfcReady)!!
        assertTrue(mct.contains("+Sector: 0"))
        assertTrue(mfcReady.contentEquals(dev.proxmark.pocket.tools.DumpInterop.parseMctText(mct)!!))

        // 2. NTAG213 with 56-byte upstream Iceman mfu_dump_t binary header + JSON + Flipper .nfc round-trip
        val ntagBody = ByteArray(180)
        ntagBody[0] = 0x04; ntagBody[1] = 0xAA.toByte(); ntagBody[2] = 0xBB.toByte()
        ntagBody[3] = (0x88 xor 0x04 xor 0xAA xor 0xBB).toByte()
        ntagBody[4] = 0x11; ntagBody[5] = 0x22; ntagBody[6] = 0x33; ntagBody[7] = 0x44
        ntagBody[8] = (0x11 xor 0x22 xor 0x33 xor 0x44).toByte()
        val with56Header = ByteArray(56 + ntagBody.size)
        ntagBody.copyInto(with56Header, destinationOffset = 56)

        val stripped = dev.proxmark.pocket.tools.DumpInterop.stripIcemanMfuHeaderIfPresent(with56Header)
        assertEquals(180, stripped.size)
        assertTrue(ntagBody.contentEquals(stripped))
        assertTrue(DumpInspector.inspectAnyBytes(with56Header) is StructuredDump.Ntag)

        val mfuJson = dev.proxmark.pocket.tools.DumpInterop.toIcemanJson(ntagBody)!!
        assertTrue(mfuJson.contains("\"FileType\": \"mfu\""))
        assertTrue(ntagBody.contentEquals(dev.proxmark.pocket.tools.DumpInterop.parseIcemanJson(mfuJson)!!))

        val ntagFlipper = dev.proxmark.pocket.tools.DumpInterop.toFlipperNfc(ntagBody)!!
        assertTrue(ntagBody.contentEquals(dev.proxmark.pocket.tools.DumpInterop.parseFlipperNfc(ntagFlipper)!!))

        // 3. Flipper Zero .rfid (EM4100 + H10301) parsing & clone/sim command generation
        val emRfid = """
            Filetype: Flipper RFID key
            Version: 1
            Key type: EM4100
            Data: 01 02 03 04 05
        """.trimIndent()
        val parsedEm = dev.proxmark.pocket.tools.DumpInterop.parseFlipperRfid(emRfid)!!
        assertEquals("EM4100", parsedEm.keyType)
        assertEquals("lf em 410x clone --id 0102030405", parsedEm.cloneCommand)
        assertEquals("lf em 410x sim --id 0102030405", parsedEm.simCommand)

        val hidRfid = """
            Filetype: Flipper RFID key
            Version: 1
            Key type: H10301
            Data: 0A 12 34
        """.trimIndent()
        val parsedHid = dev.proxmark.pocket.tools.DumpInterop.parseFlipperRfid(hidRfid)!!
        assertEquals("H10301", parsedHid.keyType)
        assertEquals("lf hid clone -w H10301 --fc 10 --cn 4660", parsedHid.cloneCommand)
    }

    @Test fun keySyncExtractsKeysFromKeyBinAndDumpIntoCustomDictionary() {
        val ctx = RuntimeEnvironment.getApplication()
        val model = PocketModel(ctx)
        val pm3Dir = dev.proxmark.pocket.nativebridge.Pm3Resources.pm3Dir(ctx).apply { mkdirs() }
        val dictDir = File(pm3Dir, "dictionaries").apply { mkdirs() }
        val targetDic = File(dictDir, "test_sync_keys.dic").apply { delete() }

        // Build a 192-byte upstream MIFARE 1K `*-key.bin` (16 KeyA + 16 KeyB) with 2 unique non-zero keys
        val keyBin = ByteArray(192)
        val key1 = byteArrayOf(0xA0.toByte(), 0xA1.toByte(), 0xA2.toByte(), 0xA3.toByte(), 0xA4.toByte(), 0xA5.toByte())
        val key2 = byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x9A.toByte(), 0xBC.toByte())
        key1.copyInto(keyBin, 0)
        key2.copyInto(keyBin, 6)
        key1.copyInto(keyBin, 96) // duplicate in Key B section must deduplicate
        val keyFile = File(pm3Dir, "hf-mf-11223344-key.bin").apply { writeBytes(keyBin) }

        val extracted = dev.proxmark.pocket.tools.DumpInterop.extractKeysFromFile(keyFile)
        assertEquals(listOf("A0A1A2A3A4A5", "123456789ABC"), extracted)

        val addedFirst = model.syncKeysFromFileToDictionary(keyFile, dictName = "test_sync_keys")
        assertEquals(2, addedFirst)
        assertTrue(targetDic.isFile)
        assertEquals(listOf("A0A1A2A3A4A5", "123456789ABC"), KeyDictionaryStore.read(targetDic).keys)

        // Second sync is idempotent (0 new keys added)
        val addedSecond = model.syncKeysFromFileToDictionary(keyFile, dictName = "test_sync_keys")
        assertEquals(0, addedSecond)

        keyFile.delete()
        targetDic.delete()
    }

    @Test fun savingAWaveformKeepsTheWholeTraceNotOnlyWhatTheCardShows() {
        val model = PocketModel(RuntimeEnvironment.getApplication())
        val trace = IntArray(70_000) { it % 200 - 100 }
        model.controller.plotGraph = dev.proxmark.pocket.plot.graph(samples = trace)
        model.controller.waveformSamples = trace.copyOf(65_536)
        val file = model.saveWaveformToVault()
        assertNotNull(file)
        assertEquals(70_000, file!!.readLines().size)
        file.delete()
    }

    @Test fun phoneNfcScannerDecodesNdefAndFeedsGuidedWorkflow() {
        assertEquals("MIFARE Classic 1K", PhoneNfcScanner.inferCardType("08", listOf("NfcA"), null, null))
        assertEquals("MIFARE Classic 4K", PhoneNfcScanner.inferCardType("18", listOf("NfcA"), null, null))
        assertEquals("NTAG / MIFARE Ultralight", PhoneNfcScanner.inferCardType("00", listOf("NfcA"), null, null))
        assertEquals("ISO 14443-4 / DESFire / Smartcard", PhoneNfcScanner.inferCardType("20", listOf("IsoDep"), null, null))

        // NDEF URI record (0x04 = https://) & Text record
        val uriPayload = byteArrayOf(0x04) + "proxmark.org".toByteArray(Charsets.UTF_8)
        assertEquals(
            "https://proxmark.org",
            PhoneNfcScanner.decodeNdefPayload(android.nfc.NdefRecord.TNF_WELL_KNOWN, byteArrayOf('U'.code.toByte()), uriPayload)
        )
        val textPayload = byteArrayOf(0x02, 'e'.code.toByte(), 'n'.code.toByte()) + "Badge #42".toByteArray(Charsets.UTF_8)
        assertEquals(
            "Badge #42",
            PhoneNfcScanner.decodeNdefPayload(android.nfc.NdefRecord.TNF_WELL_KNOWN, byteArrayOf('T'.code.toByte()), textPayload)
        )

        val ctx = RuntimeEnvironment.getApplication()
        val model = PocketModel(ctx)
        model.clearWorkflowTag()
        model.ingestPhoneNfcScan(
            PhoneNfcScanResult(
                uidHex = "DE AD BE EF",
                uidCompact = "DEADBEEF",
                atqaHex = "00 04",
                sakHex = "08",
                techNames = listOf("NfcA", "MifareClassic"),
                cardTypeHint = "MIFARE Classic 1K",
                ndefPreview = "https://proxmark.org"
            )
        )
        val detected = model.workflow.detectedTag
        assertNotNull("Phone NFC scan must populate Guided detectedTag", detected)
        assertEquals("DEADBEEF", detected!!.uidOrId)
        assertTrue(model.workflow.nextSteps().any { it.command.contains("hf mf autopwn") })
        model.clearWorkflowTag()
    }

    @Test fun sessionControllerSurvivesViewModelRecreationOnPocketApplication() {
        val ctx = RuntimeEnvironment.getApplication()
        val pocketApp = ctx as? PocketApplication
        assertNotNull("Robolectric Application should be PocketApplication", pocketApp)

        val vm1 = PocketModel(ctx)
        vm1.clearOutput()
        vm1.appendOutput("surviving line from vm1\n")

        // Simulate Activity destruction calling ViewModel.onCleared()
        val onCleared = androidx.lifecycle.ViewModel::class.java.getDeclaredMethod("onCleared")
        onCleared.isAccessible = true
        onCleared.invoke(vm1)

        // New Activity/ViewModel must see the exact same process-scoped SessionController & live terminal lines
        val vm2 = PocketModel(ctx)
        assertSame(vm1.controller, vm2.controller)
        assertSame(pocketApp!!.sessionController, vm2.controller)
        assertTrue(
            "Expected terminal buffer to survive ViewModel onCleared(), got: ${vm2.plainOutputText()}",
            vm2.plainOutputText().contains("surviving line from vm1")
        )
        vm2.clearOutput()
    }
}
