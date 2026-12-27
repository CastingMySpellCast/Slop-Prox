package dev.proxmark.pocket.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TagWorkflowEngineTest {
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
        assertEquals("hf mf autopwn --1k -f mfc_default_keys", step1.first().command)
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
        assertTrue(step2.any { it.command == "hf mf sim --1k -u 04A1B2C3" })
        assertTrue(step2.any { it.command.startsWith("hf mf view -f ") })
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
        assertTrue(lfSteps.any { it.command == "lf search -u" })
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
}
