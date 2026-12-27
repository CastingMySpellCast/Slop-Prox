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
        assertFalse(rdv4Visible.any { it.id == "hw_bwm_status" })

        // Proxmark5 device: keeps PM5 BWM tool, hides RDV4 flash/smartcard tools.
        val pm5Caps = DeviceCapabilities(isPm5 = true, detected = true)
        val pm5Visible = TagWorkflowEngine.filterHardwareTools(allHw, pm5Caps, showAll = false)
        assertTrue(pm5Visible.any { it.id == "hw_bwm_status" })
        assertFalse(pm5Visible.any { it.id == "mem_info" })

        // PM3 Easy (hw status confirmed no RDV4 flash or smartcard): hides both PM5 and RDV4 tools.
        val easyCaps = DeviceCapabilities(isPm5 = false, hasRdv4Flash = false, hasRdv4Smartcard = false, checkedRdv4Addons = true, detected = true)
        val easyVisible = TagWorkflowEngine.filterHardwareTools(allHw, easyCaps, showAll = false)
        assertFalse(easyVisible.any { it.id == "hw_bwm_status" })
        assertFalse(easyVisible.any { it.id == "mem_info" })
        assertTrue(easyVisible.any { it.id == "hw_version" })

        // Toggle "Show all" reveals every hardware tool regardless of capabilities.
        assertEquals(allHw.size, TagWorkflowEngine.filterHardwareTools(allHw, pm5Caps, showAll = true).size)
    }
}
