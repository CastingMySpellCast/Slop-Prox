package dev.proxmark.pocket.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TagWorkflowEngineTest {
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
        val scanOutput = """
            [=] Checking for known tags...
            [+] UID: 04 A1 B2 C3
            [+] ATQA: 00 04
            [+] SAK: 08 [2]
            [+] Prng detection: weak
            [+] Valid ISO 14443-A tag found: MIFARE Classic 1K
        """.trimIndent()

        val afterScan = TagWorkflowEngine.ingest(WorkflowContext(), "auto", scanOutput)
        val tag = afterScan.detectedTag
        assertNotNull(tag)
        assertEquals(TagFamily.MIFARE_CLASSIC, tag!!.family)
        assertEquals("MIFARE Classic 1K", tag.title)
        assertEquals("04A1B2C3", tag.uidOrId)
        assertEquals("--1k", tag.mifareSizeFlag)
        assertEquals("Weak", tag.prngStrength)

        val step1 = afterScan.nextSteps()
        assertEquals("hf mf autopwn --1k -f pocket_smart_keys", step1.first().command)
        assertTrue(step1.first().isPrimary)
        assertFalse(step1.first().isDestructive)
        assertTrue(step1.first().subtitle.contains("Weak PRNG"))

        // Now ingest real upstream-style autopwn output saving key + dump files.
        val autopwnOutput = """
            [+] Target: MIFARE Classic 1K
            [+] Saved 192 bytes to binary file `/data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-04A1B2C3-key.bin`
            [+] Saved 1024 bytes to binary file `/data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-04A1B2C3-dump.bin`
        """.trimIndent()

        val afterAutopwn = TagWorkflowEngine.ingest(afterScan, "hf mf autopwn --1k -f mfc_default_keys", autopwnOutput)
        assertEquals(
            "/data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-04A1B2C3-dump.bin",
            afterAutopwn.lastDumpFile
        )
        assertEquals(
            "/data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-04A1B2C3-key.bin",
            afterAutopwn.lastKeyFile
        )

        val step2 = afterAutopwn.nextSteps()
        assertEquals(
            "hf mf cload -f /data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-04A1B2C3-dump.bin",
            step2[0].command
        )
        assertTrue(step2[0].isPrimary)
        assertTrue(step2[0].isDestructive)
        assertTrue(step2[0].placementPrompt!!.contains("Gen1A"))

        assertEquals(
            "hf mf restore --1k -f /data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-04A1B2C3-dump.bin -k /data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-04A1B2C3-key.bin",
            step2[1].command
        )
        assertTrue(step2[1].isDestructive)
        assertTrue(
            step2.any {
                it.command == "hf mf eload -f /data/user/0/dev.proxmark.pocket/files/.proxmark3/hf-mf-04A1B2C3-dump.bin; hf mf sim --1k -u 04A1B2C3"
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
        val emOutput = """
            [+] EM 410x ID: 0F0368568B
            [+] Optional: lf em 410x clone --id 0F0368568B
        """.trimIndent()

        val afterEm = TagWorkflowEngine.ingest(WorkflowContext(), "lf search", emOutput)
        assertEquals(TagFamily.EM410X, afterEm.detectedTag?.family)
        assertEquals("0F0368568B", afterEm.detectedTag?.uidOrId)
        assertEquals("lf em 410x clone --id 0F0368568B", afterEm.nextSteps().first().command)
        assertTrue(afterEm.nextSteps().first().isDestructive)
        assertTrue(afterEm.nextSteps().any { it.command == "lf em 410x sim --id 0F0368568B" })

        // User swaps to a writable blank T5577 and checks it.
        val t55Output = """
            [+] Chip type......... T55x7
            [+] Modulation........ ASK
            [+] Bit rate.......... 5 - RF/64
            [+] Password mode..... No
        """.trimIndent()

        val afterBlank = TagWorkflowEngine.ingest(afterEm, "lf t55xx detect", t55Output)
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
        val lockedOut = """
            [+] Chip type......... T55x7
            [+] Modulation........ FSK2a
            [+] Bit rate.......... 6 - RF/50
            [+] Password mode..... Yes
        """.trimIndent()

        val ctx = TagWorkflowEngine.ingest(WorkflowContext(), "lf t55xx detect", lockedOut)
        assertEquals(TagFamily.T55XX, ctx.detectedTag?.family)
        assertTrue(ctx.detectedTag!!.passwordLocked)
        assertEquals("lf t55xx chk -f t55xx_default_pwds", ctx.nextSteps().first().command)
        assertFalse(ctx.nextSteps().first().isDestructive)
    }

    @Test fun hidProxSuggestsCloneSimAndWiegandDecode() {
        val hidOut = """
            [+] [H10301] HID H10301 26-bit  FC: 101  CN: 4242  parity ( ok )
            [+] Raw: 2004CA2125
        """.trimIndent()

        val ctx = TagWorkflowEngine.ingest(WorkflowContext(), "lf hid reader", hidOut)
        assertEquals(TagFamily.HID_PROX, ctx.detectedTag?.family)
        assertEquals("2004CA2125", ctx.detectedTag?.rawHex)

        val steps = ctx.nextSteps()
        assertEquals("lf hid clone -r 2004CA2125", steps[0].command)
        assertTrue(steps.any { it.command == "lf hid sim -r 2004CA2125" })
        assertTrue(steps.any { it.command == "wiegand decode --raw 2004CA2125" })
    }

    @Test fun ntagProgressesFromDumpToRestoreAndNdefDecode() {
        val scanOut = """
            [+] UID: 04 55 66 77 88 99 00
            [+] ATQA: 00 44
            [+] SAK: 00 [2]
            [+] Prng detection: ok
            [+] NTAG 215 detected
        """.trimIndent()

        val afterScan = TagWorkflowEngine.ingest(WorkflowContext(), "hf search", scanOut)
        assertEquals(TagFamily.NTAG_ULTRALIGHT, afterScan.detectedTag?.family)
        assertEquals("hf mfu dump", afterScan.nextSteps().first().command)

        val dumpOut = "[+] Saved 540 bytes to binary file `hf-mfu-04556677889900-dump.bin`"
        val afterDump = TagWorkflowEngine.ingest(afterScan, "hf mfu dump", dumpOut)
        assertEquals("hf-mfu-04556677889900-dump.bin", afterDump.lastDumpFile)
        assertEquals("hf mfu restore -f hf-mfu-04556677889900-dump.bin", afterDump.nextSteps().first().command)
        assertTrue(afterDump.nextSteps().any { it.command == "nfc decode -f hf-mfu-04556677889900-dump.bin" })
    }

    @Test fun sniffAndLfReadSurfaceFollowUpDissectAndDemodSteps() {
        val afterSniff = TagWorkflowEngine.ingest(WorkflowContext(), "hf iclass sniff", "[+] Trace captured")
        val sniffSteps = afterSniff.nextSteps()
        assertEquals("trace list -t iclass", sniffSteps[0].command)
        assertTrue(sniffSteps.any { it.command == "trace save -f capture_iclass.trace" })
        assertTrue(sniffSteps.any { it.command == "hf iclass loclass" })

        val afterLfRead = TagWorkflowEngine.ingest(WorkflowContext(), "lf read", "[+] Captured 40000 samples")
        val lfSteps = afterLfRead.nextSteps()
        assertEquals("data rawdemod --ab", lfSteps[0].command)
        assertTrue(lfSteps.any { it.command == "lf search -1" })
    }

    @Test fun scanningDifferentCardClearsOldDumpFiles() {
        val cardA = TagWorkflowEngine.ingest(
            WorkflowContext(),
            "auto",
            "[+] UID: 04 11 22 33\n[+] SAK: 08\n[+] MIFARE Classic 1K"
        ).let {
            TagWorkflowEngine.ingest(it, "hf mf autopwn", "[+] Saved dump to hf-mf-04112233-dump.bin")
        }
        assertNotNull(cardA.lastDumpFile)

        val cardB = TagWorkflowEngine.ingest(
            cardA,
            "auto",
            "[+] UID: 04 AA BB CC\n[+] SAK: 08\n[+] MIFARE Classic 1K"
        )
        assertEquals("04AABBCC", cardB.detectedTag?.uidOrId)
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

    @Test fun parsesVerbatimUpstreamLfOutputsAndEmitsValidUpstreamFlags() {
        // 1. EM410x: upstream cmdlfem410x.c:114 has NO colon after "ID"
        val em = TagWorkflowEngine.parseTag("[+] EM 410x ID 0F0368568B")
        assertNotNull(em)
        assertEquals(TagFamily.EM410X, em!!.family)
        assertEquals("0F0368568B", em.uidOrId)
        assertEquals("lf em 410x clone --id 0F0368568B", em.cloneCommand)

        // 2. HID Prox: upstream wiegand_formats.c:1618 pads `[%-8s]` and cmdlfhid.c:225 emits 24-hex `raw:`
        val hid = TagWorkflowEngine.parseTag(
            "[=] [H10301  ] HID H10301 26-bit                FC: 101  CN: 4242  parity ( ok )\n" +
                "[=] raw: 000000000000002004ca2125"
        )
        assertNotNull(hid)
        assertEquals(TagFamily.HID_PROX, hid!!.family)
        assertEquals("HID Prox (H10301)", hid.title)
        assertEquals("000000000000002004CA2125", hid.rawHex)
        assertEquals("lf hid clone -r 000000000000002004CA2125", hid.cloneCommand)

        // 3. AWID: upstream cmdlfawid.c:218 uses `len: 26` and `Card: 4567`
        val awid = TagWorkflowEngine.parseTag(
            "[+] AWID - len: 26 FC: 123 Card: 4567 - Wiegand: 123456 - Raw: 0123456789abcdef"
        )
        assertNotNull(awid)
        assertEquals(TagFamily.AWID, awid!!.family)
        assertEquals("lf awid clone --fmt 26 --fc 123 --cn 4567", awid.cloneCommand)

        // 4. Viking: upstream cmdlfviking.c:57 prints `Viking - Card` and clone/sim uses `--cn`
        val viking = TagWorkflowEngine.parseTag("[+] Viking - Card 01020304, Raw: f200010203040000")
        assertNotNull(viking)
        assertEquals(TagFamily.VIKING, viking!!.family)
        assertEquals("lf viking clone --cn 01020304", viking.cloneCommand)
        assertEquals("lf viking sim --cn 01020304", viking.simCommand)

        // 5. IOProx: upstream cmdlfio.c:119 prints `XSF(01)ab:12345, Raw: 00789abc01234567` — must capture Raw
        val io = TagWorkflowEngine.parseTag("[+] IO Prox - XSF(01)ab:12345, Raw: 00789abc01234567 ( ok )")
        assertNotNull(io)
        assertEquals(TagFamily.IOPROX, io!!.family)
        assertEquals("00789ABC01234567", io.rawHex)
        assertEquals("lf io clone -r 00789ABC01234567", io.cloneCommand)

        // 6. FDX-B: upstream cmdlffdxb.c:178,196-198 is multi-line and clone/sim uses `--national`
        val fdxb = TagWorkflowEngine.parseTag(
            """
            [+] FDX-B / ISO 11784/5 Animal Tag ID Found:
            [+] Animal ID:     0999-000012345678
            [+] National Code: 000012345678
            [+] CountryCode:   0999
            """.trimIndent()
        )
        assertNotNull(fdxb)
        assertEquals(TagFamily.FDXB, fdxb!!.family)
        assertEquals("lf fdxb clone --country 0999 --national 000012345678", fdxb.cloneCommand)
        assertEquals("lf fdxb sim --country 0999 --national 000012345678", fdxb.simCommand)

        // 7. T55xx detect: upstream cmdlft55xx.c:4003 prints `Password set...... Yes`
        val t55 = TagWorkflowEngine.parseTag(
            """
            [=]  Chip type......... T55x7
            [=]  Modulation........ ASK
            [=]  Bit rate.......... 5 - RF/64
            [=]  Password set...... Yes
            """.trimIndent()
        )
        assertNotNull(t55)
        assertEquals(TagFamily.T55XX, t55!!.family)
        assertTrue(t55.passwordLocked)

        // 8. Indala 224-bit: 56 hex characters
        val indala224 = TagWorkflowEngine.parseTag(
            "[+] Indala (len 224)  Raw: 80000001b23523a6c2e31eba3cbee4afb3c6ad1fcf649393928c14e5"
        )
        assertNotNull(indala224)
        assertEquals(TagFamily.INDALA, indala224!!.family)
        assertEquals(56, indala224.rawHex!!.length)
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
        val mfcTag = TagWorkflowEngine.parseTag("[+] UID: 04 A1 B2 C3\n[+] SAK: 08\n[+] MIFARE Classic 1K")!!
        val spacedCtx = WorkflowContext(
            detectedTag = mfcTag,
            lastDumpFile = "my card dump.bin",
            lastKeyFile = "my card key.bin"
        )
        val steps = spacedCtx.nextSteps()
        assertEquals("hf mf cload -f \"my card dump.bin\"", steps[0].command)
        assertEquals("hf mf restore --1k -f \"my card dump.bin\" -k \"my card key.bin\"", steps[1].command)
        assertTrue(steps.any { it.command == "hf mf view -f \"my card dump.bin\"" })
    }

    @Test fun parsesVerbatimUpstreamHfDotPaddedOutputsAndPrefersBinDump() {
        // 1. ISO 15693: upstream `hf 15` uses dot-padded `UID.......` with no colon
        val iso15 = TagWorkflowEngine.parseTag("[+]  UID....... E0 04 01 50 11 22 33 44\n[+]  TYPE...... NXP ICODE SLIX")
        assertNotNull(iso15)
        assertEquals(TagFamily.ISO15693, iso15!!.family)
        assertEquals("E004015011223344", iso15.uidOrId)

        // 2. ISO 14443-B: upstream `hf 14b` uses dot-padded `PUPI.....`
        val iso14b = TagWorkflowEngine.parseTag("[+]  PUPI..... 11 22 33 44")
        assertNotNull(iso14b)
        assertEquals(TagFamily.ISO14443B, iso14b!!.family)
        assertEquals("11223344", iso14b.uidOrId)

        // 3. iCLASS: upstream `hf iclass` uses dot-padded `CSN...`
        val iclass = TagWorkflowEngine.parseTag("[+]  CSN....... 01 02 03 04 05 06 07 08\n[+]  iCLASS Legacy")
        assertNotNull(iclass)
        assertEquals(TagFamily.ICLASS, iclass!!.family)
        assertEquals("0102030405060708", iclass.uidOrId)

        // 4. FeliCa: upstream `hf felica` uses dot-padded `IDm............`
        val felica = TagWorkflowEngine.parseTag("[+]  IDm............ 01 2E 3A 4B 5C 6D 7E 8F")
        assertNotNull(felica)
        assertEquals(TagFamily.FELICA, felica!!.family)
        assertEquals("012E3A4B5C6D7E8F", felica.uidOrId)

        // 5. Hard PRNG (`Prng detection..... hard`) + Q5/T5555 + EM410x XL + Pyramid 37-bit
        val hardMfc = TagWorkflowEngine.parseTag("[+] UID: 04 11 22 33\n[+] SAK: 08\n[+] Prng detection..... hard\n[+] MIFARE Classic 1K")
        assertEquals("Hard", hardMfc?.prngStrength)

        val q5 = TagWorkflowEngine.parseTag("[=]  Chip type......... Q5/T5555\n[=]  Modulation........ ASK\n[=]  Bit rate.......... RF/64\n[=]  Password set...... No")
        assertEquals(TagFamily.T55XX, q5?.family)

        val emXl = TagWorkflowEngine.parseTag("[+] EM 410x XL ID 0102030405060708090A")
        assertEquals(TagFamily.EM410X, emXl?.family)
        assertEquals("0102030405060708090A", emXl?.uidOrId)

        val pyr35 = TagWorkflowEngine.parseTag("[+] Pyramid - len: 35, FC: 1000 Card: 123 - Wiegand: 12345")
        assertEquals("lf pyramid clone --fmt 35 --fc 1000 --cn 123", pyr35?.cloneCommand)

        val awid50 = TagWorkflowEngine.parseTag("[+] AWID - len: 50 FC: 123 Card: 4567 - Raw: 0123456789abcdef")
        assertEquals("lf awid clone --fmt 50 --fc 123 --cn 4567", awid50?.cloneCommand)

        // 6. When a command emits BOTH `.bin` and `.json`, Guided Workflow must pick `.bin`
        val bothFiles = """
            [+] UID: 04 AA BB CC
            [+] SAK: 08
            [+] MIFARE Classic 1K
            [+] Saved 1024 bytes to binary file `hf-mf-04AABBCC-dump.bin`
            [+] Saved to json file `hf-mf-04AABBCC-dump.json`
        """.trimIndent()
        val afterBoth = TagWorkflowEngine.ingest(WorkflowContext(), "hf mf autopwn --1k", bothFiles)
        assertEquals("hf-mf-04AABBCC-dump.bin", afterBoth.lastDumpFile)
        assertEquals("hf-mf-04AABBCC-dump.bin", afterBoth.lastHfDump?.dumpFile)
    }

    @Test fun twoCardHfCloningGen1aInstantDumpAndVerifyCloneWorkEndToEnd() {
        // 1. Scan & dump source MIFARE Classic 1K card
        val srcScan = TagWorkflowEngine.ingest(
            WorkflowContext(),
            "auto",
            "[+] UID: 04 11 22 33\n[+] SAK: 08\n[+] MIFARE Classic 1K"
        )
        val afterDump = TagWorkflowEngine.ingest(
            srcScan,
            "hf mf autopwn --1k -f mfc_default_keys",
            "[+] Saved 192 bytes to binary file `hf-mf-04112233-key.bin`\n" +
                "[+] Saved 1024 bytes to binary file `hf-mf-04112233-dump.bin`"
        )
        assertNotNull(afterDump.lastHfDump)

        // 2. User swaps to a Gen1A magic blank (different UID!) and scans it -> immediate 1-tap Gen1A cload!
        val onGen1aBlank = TagWorkflowEngine.ingest(
            afterDump,
            "hf mf info",
            "[+] UID: 11 22 33 44\n[+] SAK: 08\n[+] MIFARE Classic 1K\n[+] Magic capabilities... Gen 1a"
        )
        assertNull(onGen1aBlank.lastDumpFile) // current blank hasn't been dumped
        assertNotNull(onGen1aBlank.lastHfDump) // source dump is remembered!
        val gen1aSteps = onGen1aBlank.nextSteps()
        assertEquals("hf mf cload -f hf-mf-04112233-dump.bin", gen1aSteps.first().command)
        assertTrue(gen1aSteps.first().isPrimary)
        assertTrue(gen1aSteps.first().isDestructive)

        // 3. After cload completes cleanly, Step 3 Verify Clone appears at the top!
        val afterWrite = TagWorkflowEngine.ingest(
            onGen1aBlank,
            "hf mf cload -f hf-mf-04112233-dump.bin",
            "[+] Loaded 64 blocks from file `hf-mf-04112233-dump.bin`\n[+] Done!"
        )
        assertTrue(afterWrite.lastWriteSucceeded)
        val verifySteps = afterWrite.nextSteps()
        assertEquals("Step 3 · Verify Clone", verifySteps.first().stepBadge)
        assertEquals("hf mf info", verifySteps.first().command)
        assertTrue(verifySteps.first().isPrimary)

        // 4. Swapping to a Gen2/CUID blank offers 1-tap `hf mf restore --1k -f ... -k ...`
        val onGen2Blank = TagWorkflowEngine.ingest(
            afterDump,
            "hf 14a info",
            "[+] UID: 55 66 77 88\n[+] SAK: 08\n[+] MIFARE Classic 1K"
        )
        assertEquals(
            "hf mf restore --1k -f hf-mf-04112233-dump.bin -k hf-mf-04112233-key.bin",
            onGen2Blank.nextSteps().first().command
        )

        // 5. Scanning a Gen1A card fresh (no pending dump) offers instant `hf mf csave --1k` first!
        val freshGen1a = TagWorkflowEngine.ingest(
            WorkflowContext(),
            "hf mf info",
            "[+] UID: AA BB CC DD\n[+] SAK: 08\n[+] MIFARE Classic 1K\n[+] Chinese magic backdoor commands (GEN 1a) detected"
        )
        assertEquals("hf mf csave --1k", freshGen1a.nextSteps().first().command)
        assertTrue(freshGen1a.nextSteps().first().isPrimary)

        // 6. NTAG dump offers chained `hf mfu eload; hf mfu sim -t 7`
        val ntagDump = TagWorkflowEngine.ingest(
            WorkflowContext(),
            "hf search",
            "[+] UID: 04 55 66 77 88 99 00\n[+] SAK: 00\n[+] NTAG 215"
        ).let {
            TagWorkflowEngine.ingest(it, "hf mfu dump", "[+] Saved 540 bytes to binary file `hf-mfu-04556677889900-dump.bin`")
        }
        assertTrue(
            ntagDump.nextSteps().any {
                it.command == "hf mfu eload -f hf-mfu-04556677889900-dump.bin; hf mfu sim -t 7"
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
        val hfAfterWrite = TagWorkflowEngine.ingest(
            WorkflowContext(),
            "auto",
            "[+] UID: 04 11 22 33\n[+] SAK: 08\n[+] MIFARE Classic 1K"
        ).let {
            TagWorkflowEngine.ingest(
                it,
                "hf mf cload -f hf-mf-04112233-dump.bin",
                "[+] Loaded 64 blocks\n[+] Done!"
            )
        }
        assertTrue(hfAfterWrite.lastWriteSucceeded)
        val hfSteps = hfAfterWrite.nextSteps(connected = true)
        assertTrue(hfSteps.any { it.phoneNfcKind == PhoneNfcStepKind.IDENTIFY_VERIFY && it.title.contains("Phone NFC") })

        // LF EM410x write succeeded -> NO Phone NFC verify (phones are 13.56 MHz HF only!)
        val lfAfterWrite = TagWorkflowEngine.ingest(
            WorkflowContext(),
            "lf search",
            "[+] EM 410x ID: 0F0368568B"
        ).let {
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
}
