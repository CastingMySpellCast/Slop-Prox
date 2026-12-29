package dev.proxmark.pocket.tools

import dev.proxmark.pocket.HardwareTelemetryParser
import dev.proxmark.pocket.ProxmarkHardwareTelemetry
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TagWorkflowEngineTest {
    @get:Rule val temp = TemporaryFolder()

    // output the client printed, see TagParserTest
    private fun fixture(path: String): String =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("pm3/$path.txt")) { path }
            .bufferedReader().readText()

    @Test fun infoOnSeveralTagsNeverMixesThem() {
        // the layout `hf 14a info` prints when two tags are in the field
        val output = """
            [+] Found 2 tags in the field
            [=]   1 | 04A1B2C3D4E5F6       | 00  | ISO14443-A
            [=]   2 | 04112233445566       | 20  | ISO14443-A

            [=]   Tag 1 / 2  |  UID 04A1B2C3D4E5F6
            [+]  UID: 04 A1 B2 C3 D4 E5 F6
            [+] ATQA: 00 44
            [+]  SAK: 00 [2]
            [+]       NTAG 213

            [=]   Tag 2 / 2  |  UID 04112233445566
            [+]  UID: 04 11 22 33 44 55 66
            [+] ATQA: 03 44
            [+]  SAK: 20 [1]
            [+]    MIFARE DESFire EV1
        """.trimIndent()

        val tag = TagWorkflowEngine.ingest(WorkflowContext(), "hf 14a info", output).detectedTag!!
        assertEquals("04A1B2C3D4E5F6", tag.uidOrId)
        assertEquals(TagFamily.NTAG_ULTRALIGHT, tag.family)
    }


    @Test fun mifareClassicProgressesFromScanToAutopwnToCloneSteps() {
        val afterScan = TagWorkflowEngine.ingest(WorkflowContext(), "hf mf info", fixture("hf/mf-info-mfc1k"))
        val tag = afterScan.detectedTag
        assertNotNull(tag)
        assertEquals(TagFamily.MIFARE_CLASSIC, tag!!.family)
        assertEquals("MIFARE Classic 1K", tag.title)
        assertEquals("DEADBEEF", tag.uidOrId)
        assertEquals("--1k", tag.mifareSizeFlag)
        assertEquals("Weak", tag.prngStrength)

        val step1 = afterScan.nextSteps()
        assertEquals("hf mf autopwn --1k -f pocket_smart_keys", step1.first().command)
        assertTrue(step1.first().isPrimary)
        assertFalse(step1.first().isDestructive)
        assertTrue(step1.first().subtitle.contains("Weak PRNG"))

        // the lines fileutils.c prints when autopwn saves the key and dump files
        val autopwnOutput = """
            [+] Saved 192 bytes to binary file `/data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-DEADBEEF-key.bin`
            [+] Saved 1024 bytes to binary file `/data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-DEADBEEF-dump.bin`
        """.trimIndent()

        val afterAutopwn = TagWorkflowEngine.ingest(afterScan, "hf mf autopwn --1k -f mfc_default_keys", autopwnOutput)
        assertEquals(
            "/data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-DEADBEEF-dump.bin",
            afterAutopwn.lastDumpFile
        )
        assertEquals(
            "/data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-DEADBEEF-key.bin",
            afterAutopwn.lastKeyFile
        )

        val step2 = afterAutopwn.nextSteps()
        // the blank is checked first; the writes that follow are still offered
        assertEquals("hf mf info", step2[0].command)
        assertTrue(step2[0].isPrimary)
        val cload = step2.first { it.id == "mf_step2_cload" }
        assertEquals(
            "hf mf cload -f /data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-DEADBEEF-dump.bin",
            cload.command
        )
        assertTrue(cload.isDestructive)
        assertTrue(cload.placementPrompt!!.contains("Gen1A"))

        assertEquals(
            "hf mf restore --1k -f /data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-DEADBEEF-dump.bin -k /data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-DEADBEEF-key.bin",
            step2.first { it.id == "mf_step2_restore" }.command
        )
        assertTrue(step2.first { it.id == "mf_step2_restore" }.isDestructive)
        // eload takes 1K unless told otherwise, so only other sizes are named
        assertTrue(
            step2.any {
                it.command == "hf mf eload -f /data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-DEADBEEF-dump.bin; hf mf sim --1k -u DEADBEEF"
            }
        )
        assertTrue(step2.any { it.command.startsWith("hf mf view -f ") })
    }

    @Test fun largerClassicCardsNameTheirSizeWhenLoadingADump() {
        val scan = """
            [+] UID: 04 A1 B2 C3
            [+] ATQA: 00 02
            [+] SAK: 18 [2]
            [+] Valid ISO 14443-A tag found: MIFARE Classic 4K
        """.trimIndent()
        val autopwn = "[+] Saved 4096 bytes to binary file `hf-mf-04A1B2C3-dump.bin`"
        val context = TagWorkflowEngine.ingest(
            TagWorkflowEngine.ingest(WorkflowContext(), "auto", scan), "hf mf autopwn --4k", autopwn
        )

        val commands = context.nextSteps().map { it.command }
        assertTrue("hf mf cload --4k -f hf-mf-04A1B2C3-dump.bin" in commands)
        assertTrue("hf mf eload --4k -f hf-mf-04A1B2C3-dump.bin; hf mf sim --4k -u 04A1B2C3" in commands)
    }

    @Test fun em410xScanRemembersCredentialWhenCheckingT5577Blank() {
        val afterEm = TagWorkflowEngine.ingest(WorkflowContext(), "lf search", fixture("lf/em410x"))
        assertEquals(TagFamily.EM410X, afterEm.detectedTag?.family)
        assertEquals("0F0368568B", afterEm.detectedTag?.uidOrId)
        assertEquals("lf em 410x clone --id 0F0368568B", afterEm.nextSteps().first().command)
        assertTrue(afterEm.nextSteps().first().isDestructive)
        assertTrue(afterEm.nextSteps().any { it.command == "lf em 410x sim --id 0F0368568B" })

        // User swaps to a writable blank T5577 and checks it.
        val afterBlank = TagWorkflowEngine.ingest(afterEm, "lf t55xx detect", fixture("lf/t55xx-detect"))
        assertEquals(TagFamily.T55XX, afterBlank.detectedTag?.family)
        assertFalse(afterBlank.detectedTag!!.passwordLocked)
        assertNotNull(afterBlank.lastCloneableLfTag)

        // Primary action should now be a 1-tap write of the remembered EM410x ID!
        val blankSteps = afterBlank.nextSteps()
        assertEquals("lf em 410x clone --id 0F0368568B", blankSteps.first().command)
        assertTrue(blankSteps.first().isPrimary)
        assertTrue(blankSteps.first().isDestructive)
        assertTrue(blankSteps.first().title.contains("EM410x"))
    }

    @Test fun lockedT5577SuggestsPasswordCrackBeforeWriting() {
        val lockedOut = fixture("lf/t55xx-detect-fsk").replace("Password set...... No", "Password set...... Yes")

        val ctx = TagWorkflowEngine.ingest(WorkflowContext(), "lf t55xx detect", lockedOut)
        assertEquals(TagFamily.T55XX, ctx.detectedTag?.family)
        assertTrue(ctx.detectedTag!!.passwordLocked)
        assertEquals("lf t55xx chk -f t55xx_default_pwds", ctx.nextSteps().first().command)
        // the client warns that trying passwords can brick a tag, so it asks first
        assertTrue(ctx.nextSteps().first().isDestructive)
    }

    @Test fun hidProxSuggestsCloneSimAndWiegandDecode() {
        val ctx = TagWorkflowEngine.ingest(WorkflowContext(), "lf hid reader", fixture("lf/hid-26"))
        assertEquals(TagFamily.HID_PROX, ctx.detectedTag?.family)
        assertEquals("000000000000002006020013", ctx.detectedTag?.rawHex)

        val steps = ctx.nextSteps()
        assertEquals("lf hid clone -r 000000000000002006020013", steps[0].command)
        assertTrue(steps.any { it.command == "lf hid sim -r 000000000000002006020013" })
        assertTrue(steps.any { it.command == "wiegand decode --raw 000000000000002006020013" })
    }

    @Test fun ntagProgressesFromDumpToRestoreAndNdefDecode() {
        val afterScan = TagWorkflowEngine.ingest(WorkflowContext(), "hf search", fixture("hf/search-ntag215"))
        assertEquals(TagFamily.NTAG_ULTRALIGHT, afterScan.detectedTag?.family)
        assertEquals("hf mfu dump", afterScan.nextSteps().first().command)

        val dumpOut = "[+] Saved 540 bytes to binary file `hf-mfu-045E1FA2C36A80-dump.bin`"
        val afterDump = TagWorkflowEngine.ingest(afterScan, "hf mfu dump", dumpOut)
        assertEquals("hf-mfu-045E1FA2C36A80-dump.bin", afterDump.lastDumpFile)
        assertEquals("hf mfu restore -f hf-mfu-045E1FA2C36A80-dump.bin", afterDump.nextSteps().first().command)
        assertTrue(afterDump.nextSteps().any { it.command == "nfc decode -f hf-mfu-045E1FA2C36A80-dump.bin" })
    }

    @Test fun sniffAndLfReadSurfaceFollowUpDissectAndDemodSteps() {
        val afterSniff = TagWorkflowEngine.ingest(WorkflowContext(), "hf iclass sniff", "[+] Trace captured")
        val sniffSteps = afterSniff.nextSteps()
        assertEquals("trace list -t iclass", sniffSteps[0].command)
        assertTrue(sniffSteps.any { it.command == "trace save -f capture_iclass.trace" })
        // A plain sniff's trace isn't loclass's input format (that comes from `hf iclass sim -t 2` only).
        assertTrue(sniffSteps.none { it.command.startsWith("hf iclass loclass") })

        val afterLfRead = TagWorkflowEngine.ingest(WorkflowContext(), "lf read", "[+] Captured 40000 samples")
        val lfSteps = afterLfRead.nextSteps()
        assertEquals("data rawdemod --ab", lfSteps[0].command)
        // -1 reads back the graph buffer already captured; -u re-triggers a live antenna read.
        assertTrue(lfSteps.any { it.command == "lf search -1" })

        // `lf sniff` records raw samples into the same graph buffer as `lf read` (no "raw" trace protocol exists).
        val afterLfSniff = TagWorkflowEngine.ingest(WorkflowContext(), "lf sniff", "[+] Captured 40000 samples")
        assertTrue(afterLfSniff.hasRawLfSamples)
        assertNull(afterLfSniff.lastTraceProtocol)
        val lfSniffSteps = afterLfSniff.nextSteps()
        assertTrue(lfSniffSteps.any { it.command == "data rawdemod --ab" })
        assertTrue(lfSniffSteps.any { it.command == "lf search -1" })
    }

    @Test fun iclassLoclassFollowsSimTypeTwoNotPlainSniff() {
        val simOutput = """
            [+] 9 out of 9 MAC obtained [OK]
            [+] saved 216 bytes to binary file `iclass_mac_attack.bin`
        """.trimIndent()
        val afterSim = TagWorkflowEngine.ingest(WorkflowContext(), "hf iclass sim -t 2", simOutput)
        assertEquals("iclass_mac_attack.bin", afterSim.lastMacCapture)
        val steps = afterSim.nextSteps()
        assertTrue(steps.any { it.command == "hf iclass loclass -f iclass_mac_attack.bin" && it.isPrimary })
    }

    @Test fun aMacCaptureIsNotTheScannedCardsDump() {
        val dumped = ingest(scanned(), "hf mf dump --1k", savedLine("/d/hf-mf-DEADBEEF-dump.bin"))
        val after = ingest(dumped, "hf iclass sim -t 2", savedLine("/d/iclass_mac_attack.bin", 216))
        assertEquals("/d/hf-mf-DEADBEEF-dump.bin", after.lastDumpFile)
        assertEquals("/d/hf-mf-DEADBEEF-dump.bin", after.lastHfDump?.dumpFile)
        val offered = after.nextSteps().filter { "iclass_mac_attack" in it.command }.map { it.command }
        assertEquals(listOf("hf iclass loclass -f /d/iclass_mac_attack.bin"), offered)
        // a run that saves nothing has nothing to offer
        val again = ingest(after, "hf iclass sim -t 2", "[!] Button pressed")
        assertTrue(again.nextSteps().none { "loclass -f" in it.command })
    }

    @Test fun scanningDifferentCardClearsOldDumpFiles() {
        val cardA = TagWorkflowEngine.ingest(WorkflowContext(), "hf search", fixture("hf/search-mfc1k")).let {
            TagWorkflowEngine.ingest(it, "hf mf autopwn", "[+] Saved 1024 bytes to binary file `hf-mf-DEADBEEF-dump.bin`")
        }
        assertNotNull(cardA.lastDumpFile)

        val cardB = TagWorkflowEngine.ingest(cardA, "hf search", fixture("hf/search-mfc4k"))
        assertEquals("A1B2C3D4", cardB.detectedTag?.uidOrId)
        assertNull(cardB.lastDumpFile)
    }

    @Test fun hardwareToolFilteringRespectsPm5Rdv4AndShowAllToggle() {
        val allHw = ToolCatalog.byCategory(ToolCategory.HARDWARE)

        // RDV4 device: keeps RDV4 tools, hides PM5 BWM tool.
        val rdv4Caps = DeviceCapabilities(isPm5 = false, hasRdv4Flash = true, hasRdv4Smartcard = true, checkedRdv4Addons = true, detected = true)
        val rdv4Visible = TagWorkflowEngine.filterHardwareTools(allHw, rdv4Caps, showAll = false)
        assertTrue(rdv4Visible.any { it.id == "mem_info" })
        assertFalse(rdv4Visible.any { it.id == "pm5_bwm_info" })

        // Proxmark5 device: keeps PM5 BWM tool, hides RDV4 flash/smartcard tools.
        val pm5Caps = DeviceCapabilities(isPm5 = true, detected = true)
        val pm5Visible = TagWorkflowEngine.filterHardwareTools(allHw, pm5Caps, showAll = false)
        assertTrue(pm5Visible.any { it.id == "pm5_bwm_info" })
        assertFalse(pm5Visible.any { it.id == "mem_info" })

        // PM3 Easy (hw version confirmed no RDV4 flash or smartcard): hides both PM5 and RDV4 tools.
        val easyCaps = DeviceCapabilities(isPm5 = false, hasRdv4Flash = false, hasRdv4Smartcard = false, checkedRdv4Addons = true, detected = true)
        val easyVisible = TagWorkflowEngine.filterHardwareTools(allHw, easyCaps, showAll = false)
        assertFalse(easyVisible.any { it.id == "pm5_bwm_info" })
        assertFalse(easyVisible.any { it.id == "mem_info" })
        assertTrue(easyVisible.any { it.id == "hw_version" })

        // Toggle "Show all" reveals every hardware tool regardless of capabilities.
        assertEquals(allHw.size, TagWorkflowEngine.filterHardwareTools(allHw, pm5Caps, showAll = true).size)
    }

    @Test fun ingestsVerbatimUpstreamHardwareCapabilitiesAndQuotesWhitespacePaths() {
        val rdv4Ctx = TagWorkflowEngine.ingest(
            WorkflowContext(),
            "hw version",
            """
             [ Proxmark3 ]
              External flash............ present
              Smartcard reader.......... present
            """.trimIndent()
        )
        assertTrue(rdv4Ctx.capabilities.detected)
        assertTrue(rdv4Ctx.capabilities.checkedRdv4Addons)
        assertTrue(rdv4Ctx.capabilities.hasRdv4Flash)
        assertTrue(rdv4Ctx.capabilities.hasRdv4Smartcard)
        assertFalse(rdv4Ctx.capabilities.isPm5)

        val easyCtx = TagWorkflowEngine.ingest(
            rdv4Ctx,
            "hw version",
            """
             [ Proxmark3 ]
              External flash............ absent
              Smartcard reader.......... absent
            """.trimIndent()
        )
        assertFalse(easyCtx.capabilities.hasRdv4Flash)
        assertFalse(easyCtx.capabilities.hasRdv4Smartcard)
        assertTrue(easyCtx.capabilities.checkedRdv4Addons)

        val pm5Ctx = TagWorkflowEngine.ingest(
            WorkflowContext(),
            "hw version",
            """
             [ Proxmark5 ]
              Firmware.................. PM5
              External flash............ present
            """.trimIndent()
        )
        assertTrue(pm5Ctx.capabilities.isPm5)
        assertTrue(pm5Ctx.capabilities.hasRdv4Flash)

        // ISO 14443-A generic card must suggest `emv scan`, not `hf emv scan`
        val iso14a = TagWorkflowEngine.ingest(
            WorkflowContext(),
            "hf search",
            "[+] UID: 04 11 22 33\n[+] ATQA: 00 04\n[+] SAK: 20\n[+] Valid ISO 14443-A tag found"
        )
        assertTrue(iso14a.nextSteps().any { it.command == "emv scan" })
        assertFalse(iso14a.nextSteps().any { it.command == "hf emv scan" })

        // Dump and key file paths containing spaces must be quoted in generated commands
        val mfcTag = TagParser.parseTag(fixture("hf/search-mfc1k"))!!
        val spacedCtx = WorkflowContext(
            detectedTag = mfcTag,
            lastDumpFile = "my card dump.bin",
            lastKeyFile = "my card key.bin"
        )
        val steps = spacedCtx.nextSteps()
        fun command(id: String) = steps.first { it.id == id }.command
        assertEquals("hf mf cload -f \"my card dump.bin\"", command("mf_step2_cload"))
        assertEquals("hf mf restore --1k -f \"my card dump.bin\" -k \"my card key.bin\"", command("mf_step2_restore"))
        assertTrue(steps.any { it.command == "hf mf view -f \"my card dump.bin\"" })
    }

    @Test fun parsesVerbatimUpstreamHfDotPaddedOutputsAndPrefersBinDump() {
        // 1. ISO 15693 (`hf 15 reader`)
        val iso15 = TagParser.parseTag(fixture("hf/15-reader"))
        assertEquals(TagFamily.ISO15693, iso15?.family)
        assertEquals("E004015012345678", iso15?.uidOrId)

        // 2. ISO 14443-B (`hf search`)
        val iso14b = TagParser.parseTag(fixture("hf/search-14b"))
        assertEquals(TagFamily.ISO14443B, iso14b?.family)
        assertEquals("1234567890", iso14b?.uidOrId)

        // 3. iCLASS (`hf iclass info`)
        val iclass = TagParser.parseTag(fixture("hf/iclass-info-legacy"))
        assertEquals(TagFamily.ICLASS, iclass?.family)
        assertEquals("8E2F5A01F7FF12E0", iclass?.uidOrId)

        // 4. FeliCa (`hf felica reader`)
        val felica = TagParser.parseTag(fixture("hf/felica-reader"))
        assertEquals(TagFamily.FELICA, felica?.family)
        assertEquals("012E4CD8A1B2C3D4", felica?.uidOrId)

        // 5. formats that need hardware, as the client prints them: hard PRNG, Q5, EM410x XL, 35-bit Pyramid
        val hardMfc = TagParser.parseTag(fixture("hf/mf-info-mfc1k").replace("Prng............... weak", "Prng............... hard"))
        assertEquals("Hard", hardMfc?.prngStrength)

        val q5 = TagParser.parseTag(fixture("lf/t55xx-detect").replace("Chip type......... T55x7", "Chip type......... Q5/T5555"))
        assertEquals(TagFamily.T55XX, q5?.family)

        val emXl = TagParser.parseTag("[+] EM 410x XL ID 0102030405060708090A0B ( RF/64 )")
        assertEquals(TagFamily.EM410X, emXl?.family)
        assertEquals("0102030405060708090A0B", emXl?.uidOrId)

        val pyr35 = TagParser.parseTag(
            "[+] Pyramid - len: 35, FC: 1000 Card: 123 - Wiegand: 12345, Raw: 00010101010101010101016eb35e5da4"
        )
        assertEquals("lf pyramid clone --fmt 35 --fc 1000 --cn 123", pyr35?.cloneCommand)

        val awid50 = TagParser.parseTag(fixture("lf/awid50"))
        assertEquals("lf awid clone --fmt 50 --fc 2001 --cn 13371337", awid50?.cloneCommand)

        // 6. When a command emits BOTH `.bin` and `.json`, Guided Workflow must pick `.bin`
        val bothFiles = """
            [+]  UID: 04 AA BB CC
            [+]  SAK: 08 [2]
            [+] Saved 1024 bytes to binary file `hf-mf-04AABBCC-dump.bin`
            [+] Saved to json file hf-mf-04AABBCC-dump.json
        """.trimIndent()
        val afterBoth = TagWorkflowEngine.ingest(WorkflowContext(), "hf mf autopwn --1k", bothFiles)
        assertEquals("hf-mf-04AABBCC-dump.bin", afterBoth.lastDumpFile)
        assertEquals("hf-mf-04AABBCC-dump.bin", afterBoth.lastHfDump?.dumpFile)
    }

    @Test fun twoCardHfCloningGen1aInstantDumpAndVerifyCloneWorkEndToEnd() {
        // 1. Scan & dump source MIFARE Classic 1K card
        val srcScan = TagWorkflowEngine.ingest(WorkflowContext(), "hf search", fixture("hf/search-mfc1k"))
        val afterDump = TagWorkflowEngine.ingest(
            srcScan,
            "hf mf autopwn --1k -f mfc_default_keys",
            "[+] Saved 192 bytes to binary file `hf-mf-DEADBEEF-key.bin`\n" +
                "[+] Saved 1024 bytes to binary file `hf-mf-DEADBEEF-dump.bin`"
        )
        assertNotNull(afterDump.lastHfDump)

        // 2. User swaps to a Gen1A magic blank (different UID!) and scans it -> immediate 1-tap Gen1A cload!
        val onGen1aBlank = TagWorkflowEngine.ingest(afterDump, "hf mf info", fixture("hf/mf-info-gen1a"))
        assertNull(onGen1aBlank.lastDumpFile) // current blank hasn't been dumped
        assertNotNull(onGen1aBlank.lastHfDump) // source dump is remembered!
        val gen1aSteps = onGen1aBlank.nextSteps()
        assertEquals("hf mf cload -f hf-mf-DEADBEEF-dump.bin", gen1aSteps.first().command)
        assertTrue(gen1aSteps.first().isPrimary)
        assertTrue(gen1aSteps.first().isDestructive)

        // 3. After cload completes cleanly, Step 3 Verify Clone appears at the top!
        val afterWrite = TagWorkflowEngine.ingest(
            onGen1aBlank,
            "hf mf cload -f hf-mf-DEADBEEF-dump.bin",
            "[+] Card loaded 64 blocks from file\n[=] Done!"
        )
        assertTrue(afterWrite.lastWriteSucceeded)
        val verifySteps = afterWrite.nextSteps()
        assertEquals("Step 3 · Verify Clone", verifySteps.first().stepBadge)
        assertEquals("hf mf info", verifySteps.first().command)
        assertTrue(verifySteps.first().isPrimary)

        // 4. Swapping to a Gen2/CUID blank offers 1-tap `hf mf restore --1k -f ... -k ...`
        val onGen2Blank = TagWorkflowEngine.ingest(afterDump, "hf search", fixture("hf/search-gen2"))
        assertEquals(
            "hf mf restore --1k -f hf-mf-DEADBEEF-dump.bin -k hf-mf-DEADBEEF-key.bin",
            onGen2Blank.nextSteps().first().command
        )

        // 5. Scanning a Gen1A card fresh (no pending dump) offers instant `hf mf csave --1k` first!
        val freshGen1a = TagWorkflowEngine.ingest(WorkflowContext(), "hf search", fixture("hf/search-gen1a"))
        assertEquals("hf mf csave --1k", freshGen1a.nextSteps().first().command)
        assertTrue(freshGen1a.nextSteps().first().isPrimary)

        // 6. NTAG dump offers chained `hf mfu eload; hf mfu sim -t 7`
        val ntagDump = TagWorkflowEngine.ingest(WorkflowContext(), "hf search", fixture("hf/search-ntag215")).let {
            TagWorkflowEngine.ingest(it, "hf mfu dump", "[+] Saved 540 bytes to binary file `hf-mfu-045E1FA2C36A80-dump.bin`")
        }
        assertTrue(
            ntagDump.nextSteps().any {
                it.command == "hf mfu eload -f hf-mfu-045E1FA2C36A80-dump.bin; hf mfu sim -t 7"
            }
        )
    }

    @Test fun standalonePhoneNfcGuidedStepsOfferLiveNativeActionsAndTwoCardClone() {
        // 1. Disconnected MIFARE Classic Phone NFC scan -> offers native Phone NFC Dump (NOT offline `hf mf autopwn`)
        val phoneMfc = TagWorkflowEngine.ingest(
            WorkflowContext(),
            "hf 14a info",
            "[=] Scanned via Android Phone NFC (NfcA, MifareClassic)\n[+]  UID: 04 A1 B2 C3\n[+] ATQA: 00 04\n[+]  SAK: 08\n[+] MIFARE Classic 1K"
        )
        val offlineSteps = phoneMfc.nextSteps(connected = false)
        assertEquals(1, offlineSteps.size)
        assertEquals(PhoneNfcStepKind.DUMP_MIFARE_CLASSIC, offlineSteps[0].phoneNfcKind)
        assertTrue(offlineSteps[0].isPrimary)

        // 2. Once dumped on Phone NFC, tapping a blank Gen2/CUID card offers 1-tap Phone NFC Write!
        val afterPhoneDump = phoneMfc.copy(
            lastDumpFile = "phone-mfc-04A1B2C3-dump.bin",
            lastHfDump = HfDumpArtifact(
                family = TagFamily.MIFARE_CLASSIC,
                title = "MIFARE Classic 1K",
                uidOrId = "04A1B2C3",
                dumpFile = "phone-mfc-04A1B2C3-dump.bin",
                mifareSizeFlag = "--1k"
            )
        )
        val tappedBlank = TagWorkflowEngine.ingest(
            afterPhoneDump,
            "hf 14a info",
            "[=] Scanned via Android Phone NFC (NfcA, MifareClassic)\n[+]  UID: 99 88 77 66\n[+]  SAK: 08\n[+] MIFARE Classic 1K"
        )
        val cloneSteps = tappedBlank.nextSteps(connected = false)
        assertEquals(PhoneNfcStepKind.WRITE_MIFARE_CLASSIC, cloneSteps.first().phoneNfcKind)
        assertEquals("phone-mfc-04A1B2C3-dump.bin", cloneSteps.first().fileArg)

        // 3. Disconnected ISO 15693 & DESFire & FeliCa Phone NFC scans classify cleanly
        val phone15 = TagWorkflowEngine.ingest(
            WorkflowContext(),
            "hf 14a info",
            "[=] Scanned via Android Phone NFC (NfcV)\n[+]  UID: E0 04 01 50 11 22 33 44\n[+] ISO 15693"
        )
        assertEquals(TagFamily.ISO15693, phone15.detectedTag?.family)
        assertEquals(PhoneNfcStepKind.DUMP_ISO15693, phone15.nextSteps(connected = false).first().phoneNfcKind)

        val phoneFelica = TagWorkflowEngine.ingest(
            WorkflowContext(),
            "hf 14a info",
            "[=] Scanned via Android Phone NFC (NfcF)\n[+]  UID: 01 2E 3A 4B 5C 6D 7E 8F\n[+] FeliCa"
        )
        assertEquals(TagFamily.FELICA, phoneFelica.detectedTag?.family)
    }

    @Test fun dualRadioVerifyCloneOnPhoneNfcAppearsForHfWritesOnly() {
        // HF MIFARE Classic write succeeded -> emits BOTH Proxmark verify AND Phone NFC dual-radio verify
        val hfAfterWrite = TagWorkflowEngine.ingest(WorkflowContext(), "hf search", fixture("hf/search-mfc1k")).let {
            TagWorkflowEngine.ingest(
                it,
                "hf mf cload -f hf-mf-DEADBEEF-dump.bin",
                "[+] Card loaded 64 blocks from file\n[=] Done!"
            )
        }
        assertTrue(hfAfterWrite.lastWriteSucceeded)
        val hfSteps = hfAfterWrite.nextSteps(connected = true)
        assertTrue(hfSteps.any { it.phoneNfcKind == PhoneNfcStepKind.IDENTIFY_VERIFY && it.title.contains("Phone NFC") })

        // LF EM410x write succeeded -> NO Phone NFC verify (phones are 13.56 MHz HF only!)
        val lfAfterWrite = TagWorkflowEngine.ingest(WorkflowContext(), "lf search", fixture("lf/em410x")).let {
            TagWorkflowEngine.ingest(
                it,
                "lf em 410x clone --id 0F0368568B",
                "[+] Done!"
            )
        }
        assertTrue(lfAfterWrite.lastWriteSucceeded)
        val lfSteps = lfAfterWrite.nextSteps(connected = true)
        assertEquals("lf em 410x reader", lfSteps.first().command)
        assertFalse(lfSteps.any { it.phoneNfcKind == PhoneNfcStepKind.IDENTIFY_VERIFY })
    }

    // --- what a command's output may change -------------------------------------------------

    private fun ingest(context: WorkflowContext, command: String, output: String, status: Int? = 0) =
        TagWorkflowEngine.ingest(context, command, output, status)

    private fun scanned(): WorkflowContext = ingest(WorkflowContext(), "hf mf info", fixture("hf/mf-info-mfc1k"))

    private fun savedLine(path: String, bytes: Int = 1024) = "[+] Saved $bytes bytes to binary file `$path`\n"

    @Test fun viewingAnotherCardsDumpDoesNotMakeItTheDumpToWrite() {
        val dumped = ingest(scanned(), "hf mf dump --1k", savedLine("/d/hf-mf-DEADBEEF-dump.bin"))
        val other = "/d/hf-mf-11223344-dump.bin"
        for ((command, output) in listOf(
            "hf mf view -f $other" to "[+] Loaded 1024 bytes from binary file `$other`",
            "nfc decode -f $other" to "[+] Loaded 1024 bytes from binary file `$other`",
            "hf mf eload -f $other" to "[+] Loaded 1024 bytes from binary file `$other`\n[+] Done!"
        )) {
            val after = ingest(dumped, command, output)
            assertEquals(command, "/d/hf-mf-DEADBEEF-dump.bin", after.lastDumpFile)
            assertEquals(command, "/d/hf-mf-DEADBEEF-dump.bin", after.lastHfDump?.dumpFile)
        }
        val fresh = ingest(WorkflowContext(), "hf mf view -f $other", "[+] Loaded 1024 bytes from binary file `$other`")
        assertNull(fresh.lastDumpFile)
        assertNull(fresh.lastHfDump)
    }

    @Test fun savingSomethingElseDoesNotReplaceThePendingDump() {
        val dumped = ingest(scanned(), "hf mf dump --1k", savedLine("/d/hf-mf-DEADBEEF-dump.bin"))
        for ((command, output) in listOf(
            "prefs set color --off" to "[+] Saved to json file /d/.proxmark3/preferences.json",
            "hf mf ndefread -f note" to savedLine("/d/note.bin", 32) + "[+] Saved to json file /d/note.json",
            "mad read --aid 03e1 -f app" to savedLine("/d/app.bin", 48),
            "hw readmem -f flash" to savedLine("/d/flash.bin", 4096),
            "hf fido reg -f mine" to "[+] Saved to json file /d/mine.json",
            "hf seos managekeys --save -f keys.bin" to savedLine("/d/keys.bin", 128)
        )) {
            val after = ingest(dumped, command, output)
            assertEquals(command, "/d/hf-mf-DEADBEEF-dump.bin", after.lastDumpFile)
            assertEquals(command, "/d/hf-mf-DEADBEEF-dump.bin", after.lastHfDump?.dumpFile)
        }
    }

    @Test fun desfireKeysSavedByAKeyCheckAreNotADump() {
        val dumped = ingest(scanned(), "hf mf dump --1k", savedLine("/d/hf-mf-DEADBEEF-dump.bin"))
        val after = ingest(dumped, "hf mfdes chk --aid 123456 --pattern1b -j keys", "[+] Saved to json file /d/keys.json\n")
        assertEquals("/d/hf-mf-DEADBEEF-dump.bin", after.lastDumpFile)
        assertEquals("/d/hf-mf-DEADBEEF-dump.bin", after.lastHfDump?.dumpFile)
        // the name the client's notes use, whatever command saved it
        val named = "[+] Saved to json file /d/hf-mfdes-04AABBCCDDEEFF-keys.json\n"
        assertNull(TagParser.extractSavedArtifacts(named, "script run mine").first)
    }

    @Test fun theDumpOfTheFullRecoveryScriptIsTheCardsDump() {
        // fm11rf08s_full.py, its colours gone: 18 sectors
        val folder = temp.newFolder("full")
        val dump = File(folder, "hf-mf-DEADBEEF-dump18.bin").apply { writeBytes(ByteArray(1152) { (it % 251).toByte() }) }
        fun output(path: String, result: String = "Save file operations ( ok )") =
            "[=] \n[=] Dump card data to file... $path\n" +
                "[=] Bad data exists, and has been saved as 0xFF\n[+]  $result\n"
        val saved = ingest(scanned(), "script run fm11rf08s_full", output(dump.absolutePath))
        assertEquals(dump.absolutePath, saved.lastDumpFile)
        assertEquals(dump.absolutePath, saved.lastHfDump?.dumpFile)
        assertTrue(saved.nextSteps().any { it.id == "mf_step2_view" })
        assertTrue(saved.nextSteps().any { it.id == "mf_step2_restore" })
        // one that was not written, or names another card
        val failed = "Save file operations: [Errno 28] No space left on device ( fail )"
        assertNull(ingest(scanned(), "script run fm11rf08s_full", output("/d/x/hf-mf-DEADBEEF-dump18.bin", failed)).lastDumpFile)
        assertNull(ingest(scanned(), "script run fm11rf08s_full", output("/d/hf-mf-11223344-dump18.bin")).lastDumpFile)
        // decrypted blocks are not a copy to write to a card
        val decrypted = "Wrote a BIN dump to:  toydump_2026-12-28_101010-DEADBEEF.bin\n"
        assertNull(ingest(scanned(), "script run hf_mf_tnp3_dump", decrypted).lastDumpFile)
    }

    @Test fun chainedCommandsStillSayWhichCardWasRead() {
        val after = ingest(WorkflowContext(), "hf mf info; hf mf sim --1k", fixture("hf/mf-info-mfc1k"))
        assertEquals("DEADBEEF", after.detectedTag?.uidOrId)
    }

    @Test fun aDumpNamedLikeAKeyIsADumpAndNeverTheKeyFile() {
        for (name in listOf("hotel_key", "keyfob_dump", "my-key")) {
            val (dump, key) = TagParser.extractSavedArtifacts(
                savedLine("/d/$name.bin") + "[+] Saved to json file /d/$name.json", "hf mf dump --1k -f $name"
            )
            assertEquals("/d/$name.bin", dump)
            assertNull(name, key)
        }
    }

    @Test fun keyFilesComeFromTheClientsKeyMessages() {
        fun key(command: String, output: String) = TagParser.extractSavedArtifacts(output, command).second
        val loaded = "[+] Loaded binary key file `/d/my keys.bin`"
        assertEquals("/d/my keys.bin", key("hf mf dump -k \"/d/my keys.bin\"", loaded))
        // the keys given to a write are what goes onto the card, not what was read from one
        assertNull(key("hf mf restore -f dump.bin -k \"/d/my keys.bin\"", loaded))
        // static encrypted recovery saves its keys with the plain message, 17 sectors by default
        val (dump, recovered) =
            TagParser.extractSavedArtifacts(savedLine("/d/hf-mf-DEADBEEF-key.bin", 204), "hf mf autopwn")
        assertEquals("/d/hf-mf-DEADBEEF-key.bin", recovered)
        assertNull(dump)
        assertEquals(
            "/d/hf-mf-DEADBEEF-dump.bin",
            TagParser.extractSavedArtifacts("[+] Data has been dumped to `/d/hf-mf-DEADBEEF-dump.bin`", "script run x").first
        )
    }

    @Test fun aFileNamedAfterAnotherCardIsNotAttachedToTheScannedOne() {
        val swapped = ingest(
            scanned(), "hf mf autopwn --1k",
            "[+] Found keys have been dumped to `/d/hf-mf-04A1B2C3-key.bin`\n" + savedLine("/d/hf-mf-04A1B2C3-dump.bin")
        )
        assertNull(swapped.lastDumpFile)
        assertNull(swapped.lastKeyFile)
        assertNull(swapped.lastHfDump)
        // esave and csave name a 7 byte card after the first four bytes of block 0
        val long = ingest(WorkflowContext(), "hf mf info", "[+]  UID: 04 11 22 33 44 55 66\n[+]  SAK: 08\n[+] MIFARE Classic 1K")
        val saved = ingest(long, "hf mf esave", savedLine("/d/hf-mf-04112233-dump.bin"))
        assertEquals("/d/hf-mf-04112233-dump.bin", saved.lastDumpFile)
    }

    // ISO 14443-3: a card with a random ID shows a new one each time it is selected
    @Test fun aRandomIdCardKeepsTheFilesItsAutopwnSaved() {
        fun info(uid: String) = "[+]  UID: $uid   ( RID - random ID )\n[+]  SAK: 08\n[+] MIFARE Classic 1K\n"
        val card = ingest(WorkflowContext(), "hf mf info", info("08 1A 2B 3C"))
        val saved = ingest(
            card, "hf mf autopwn --1k",
            "[+] Found keys have been dumped to `/d/hf-mf-085D6E7F-key.bin`\n" + savedLine("/d/hf-mf-085D6E7F-dump.bin")
        )
        assertEquals("/d/hf-mf-085D6E7F-dump.bin", saved.lastDumpFile)
        assertEquals("/d/hf-mf-085D6E7F-key.bin", saved.lastKeyFile)
        assertTrue(saved.nextSteps().any { it.id == "mf_step2_restore" })
        // scanned again it may be the same card: not offered as the blank for its own dump
        val again = ingest(saved, "hf mf info", info("08 99 88 77"))
        assertTrue(again.nextSteps().none { it.id.startsWith("mf_write_pending_") })
        assertTrue(again.nextSteps(connected = false).none { it.id == "phone_mfc_write_pending" })
        // a blank shows a fixed UID
        val blank = ingest(again, "hf mf info", "[+]  UID: 99 88 77 66\n[+]  SAK: 08\n[+] MIFARE Classic 1K")
        assertTrue(blank.nextSteps().any { it.id == "mf_write_pending_gen2" })
        // a file named after a fixed UID is still another card's
        assertNull(ingest(card, "hf mf autopwn --1k", savedLine("/d/hf-mf-DEADBEEF-dump.bin")).lastDumpFile)
    }

    @Test fun aDecoderPrintingAnotherNumberAsUidDoesNotChangeTheCard() {
        // a transit card decoder, run by autopwn, dump and view
        val decoded = "[=]  UID.............. 4022250974\n"
        for (command in listOf("hf mf autopwn --1k", "hf mf dump --1k")) {
            val after = ingest(scanned(), command, decoded + savedLine("/d/hf-mf-DEADBEEF-dump.bin"))
            assertEquals(command, "DEADBEEF", after.detectedTag?.uidOrId)
            assertEquals(command, TagFamily.MIFARE_CLASSIC, after.detectedTag?.family)
            assertEquals(command, "/d/hf-mf-DEADBEEF-dump.bin", after.lastHfDump?.dumpFile)
        }
        assertEquals("DEADBEEF", ingest(scanned(), "hf mf view -f a.bin", decoded).detectedTag?.uidOrId)
        assertNull(ingest(WorkflowContext(), "hf mf dump --1k", decoded).detectedTag)
    }

    @Test fun aDumpOfACardThatWasNeverScannedStillSaysWhichCardItWas() {
        val output = "[+]  UID: DE AD BE EF\n[+]  SAK: 08\n[+] MIFARE Classic 1K\n" + savedLine("/d/hf-mf-DEADBEEF-dump.bin")
        val lfKnown = ingest(WorkflowContext(), "lf search", fixture("lf/em410x"))
        for (start in listOf(WorkflowContext(), lfKnown)) {
            val after = ingest(start, "hf mf dump --1k", output)
            assertEquals("DEADBEEF", after.detectedTag?.uidOrId)
            assertEquals("/d/hf-mf-DEADBEEF-dump.bin", after.lastHfDump?.dumpFile)
        }
    }

    @Test fun helpTextSavesAndIdentifiesNothing() {
        val dumped = ingest(scanned(), "hf mf dump --1k", savedLine("/d/hf-mf-DEADBEEF-dump.bin"))
        val help = "[+]  UID: 11 22 33 44\n[+]  SAK: 08\n" + savedLine("/d/hf-mf-11223344-dump.bin")
        val after = ingest(dumped, "hf mf info -h", help, -10)
        assertEquals("DEADBEEF", after.detectedTag?.uidOrId)
        assertEquals("/d/hf-mf-DEADBEEF-dump.bin", after.lastDumpFile)
    }

    @Test fun traceFollowUpsOnlyFollowTheSniffThatRecordedTheTrace() {
        val sniffed = ingest(WorkflowContext(), "hf 14a sniff", "[+] Trace captured")
        assertTrue(sniffed.nextSteps().any { it.command == "trace list -t 14a" })
        for (command in listOf("hf sniff", "hf topaz sniff", "lf sniff", "lf em 4x70 info")) {
            val after = ingest(sniffed, command, "[+] Done")
            assertTrue(command, after.nextSteps().none { it.command == "trace list -t 14a" })
        }
    }

    @Test fun aKeyFileTooShortForTheCardIsNotRestoredWith() {
        val folder = temp.newFolder("short")
        val short = File(folder, "hf-mf-A1B2C3D4-key.bin").apply { writeBytes(ByteArray(192)) }
        val card = ingest(WorkflowContext(), "hf search", fixture("hf/search-mfc4k"))
        val found = "[+] Loaded binary key file `${short.absolutePath}`\n"
        // the dump cannot be read from here, so no other key file can be made
        val unread = ingest(card, "hf mf dump --4k", found + savedLine("/d/hf-mf-A1B2C3D4-dump.bin", 4096))
        assertTrue(unread.nextSteps().none { it.id == "mf_step2_restore" })
        val dump = File(folder, "hf-mf-A1B2C3D4-dump.bin").apply { writeBytes(ByteArray(4096) { (it % 251).toByte() }) }
        val read = ingest(card, "hf mf dump --4k", found + savedLine(dump.absolutePath, 4096))
        val restore = read.nextSteps().first { it.id == "mf_step2_restore" }.command
        assertTrue(restore, "-k ${folder.absolutePath}/hf-mf-A1B2C3D4-key-001.bin" in restore)
    }

    @Test fun laterMacCapturesAreOfferedToLoclassToo() {
        for (name in listOf("iclass_mac_attack.bin", "iclass_mac_attack-001.bin")) {
            val after = ingest(WorkflowContext(), "hf iclass sim -t 2", savedLine("/d/$name", 216))
            assertTrue(name, after.nextSteps().any { it.command == "hf iclass loclass -f /d/$name" })
        }
    }

    @Test fun restoreGetsAKeyFileMadeFromADumpSavedWithoutOne() {
        val folder = temp.newFolder("saves")
        val dump = File(folder, "hf-mf-DEADBEEF-dump.bin")
        dump.writeBytes(ByteArray(1024) { (it % 251).toByte() })
        val saved = ingest(scanned(), "hf mf csave", savedLine(dump.absolutePath))
        val keys = File(folder, "hf-mf-DEADBEEF-key.bin")
        assertArrayEquals(VaultActions.keyFileFromDump(dump.readBytes()), keys.readBytes())
        val restore = saved.nextSteps().first { it.id == "mf_step2_restore" }.command
        assertTrue(restore, restore.endsWith("-k ${keys.absolutePath}"))
        // the same keys go with the dump to the next blank, without a second copy of the file
        val blank = ingest(saved, "hf mf info", "[+]  UID: 99 88 77 66\n[+]  SAK: 08\n[+] MIFARE Classic 1K")
        val write = blank.nextSteps().first { it.id == "mf_write_pending_gen2" }.command
        assertTrue(write, write.endsWith("-k ${keys.absolutePath}"))
        assertEquals(setOf(dump.name, keys.name), folder.list()!!.toSet())
    }

    @Test fun restoreIsNotOfferedWithoutAKeyFile() {
        // a dump the app cannot read, so there is nothing to make the keys from
        val saved = ingest(scanned(), "hf mf csave", savedLine("hf-mf-DEADBEEF-dump.bin"))
        assertTrue(saved.nextSteps().any { it.command.startsWith("hf mf cload") })
        assertTrue(saved.nextSteps().none { it.command.startsWith("hf mf restore") })
        val blank = ingest(saved, "hf mf info", "[+]  UID: 99 88 77 66\n[+]  SAK: 08\n[+] MIFARE Classic 1K")
        assertTrue(blank.nextSteps().none { it.command.startsWith("hf mf restore") })
    }

    @Test fun aFileThatCannotHoldTheKeysIsNotRecordedAsTheKeyFile() {
        val dump = File(temp.newFolder("other"), "old-dump.bin").apply { writeBytes(ByteArray(1024)) }
        val after = ingest(scanned(), "hf mf dump -k ${dump.absolutePath}", "[+] Loaded binary key file `${dump.absolutePath}`")
        assertNull(after.lastKeyFile)
    }

    @Test fun aCardLoadedFromTheWalletStillHasItsDumpToWrite() {
        val saved = SavedTag(
            label = "Badge", family = TagFamily.MIFARE_CLASSIC, frequency = TagFrequency.HF_13_56,
            title = "MIFARE Classic 1K", summaryBadge = "UID DEADBEEF", uidOrId = "DEADBEEF",
            mifareSizeFlag = "--1k", dumpFile = "/d/hf-mf-DEADBEEF-dump.bin", keyFile = "/d/hf-mf-DEADBEEF-key.bin"
        )
        val loaded = saved.toWorkflowContext(DeviceCapabilities(detected = true))
        val blank = ingest(loaded, "hf mf info", fixture("hf/mf-info-gen1a"))
        val write = blank.nextSteps().first { it.id == "mf_write_pending_gen1a" }
        assertEquals("hf mf cload -f /d/hf-mf-DEADBEEF-dump.bin", write.command)
    }

    // the parsers run on the main thread after every command: a long or mostly empty output must not stop it
    @Test(timeout = 10_000) fun longLinesAndRunsOfBlankLinesAreReadInNoTime() {
        val save = "\n" + savedLine("/d/hf-mf-DEADBEEF-dump.bin")
        val outputs = listOf("1".repeat(100_000), "AB ".repeat(40_000), "a/".repeat(50_000), "\n".repeat(60_000) + "done")
        for (output in outputs) {
            HardwareTelemetryParser.ingest(ProxmarkHardwareTelemetry(), output, "hw status")
            SmartKeyring.extractKeysFromOutput(output)
            TagParser.hasWriteError(TagParser.boundLines(output), "hf mf restore")
            assertEquals("/d/hf-mf-DEADBEEF-dump.bin", ingest(scanned(), "hf mf dump", output + save).lastDumpFile)
        }
    }
}
