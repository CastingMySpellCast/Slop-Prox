package dev.proxmark.pocket.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verbatim-upstream-format tests for the LF credential families added on top of the original
 * nine (EM410x/HID/AWID/Indala/IOProx/Paradox/Pyramid/Viking/FDX-B). Every fixture string below
 * is copied from the matching `PrintAndLogEx(SUCCESS, ...)` call in
 * `third_party/proxmark3/client/src/cmdlf*.c`, and every generated clone/sim command was checked
 * against that command's own `-h` usage on the host-built client (see scratchpad research notes).
 */
class TagParserNewLfFamiliesTest {
    @Test fun avid() {
        val tag = TagWorkflowEngine.parseTag("[+] AVID ID: 046*794*110, Raw: A07E12345678")
        assertNotNull(tag)
        assertEquals(TagFamily.AVID, tag!!.family)
        assertEquals("046*794*110", tag.uidOrId)
        assertEquals("lf avid clone --id 046*794*110", tag.cloneCommand)
        assertEquals("lf avid sim --id 046*794*110", tag.simCommand)
    }

    @Test fun destron() {
        val tag = TagWorkflowEngine.parseTag("[+] FDX-A FECAVA Destron: a02b03c04d")
        assertNotNull(tag)
        assertEquals(TagFamily.DESTRON, tag!!.family)
        assertEquals("A02B03C04D", tag.uidOrId)
        assertEquals("lf destron clone --uid A02B03C04D", tag.cloneCommand)
        assertEquals("lf destron sim --uid A02B03C04D", tag.simCommand)
    }

    @Test fun electra() {
        val tag = TagWorkflowEngine.parseTag(
            // cmdlfelectra.c prints 4 groups of 8 hex digits (32 total), not 24.
            "[+] Electra - EM ID: 0011223344 Electra: 1991 ( 0x7C7 ), Raw: 00112233440007C700000000FFFFFFFF"
        )
        assertNotNull(tag)
        assertEquals(TagFamily.ELECTRA, tag!!.family)
        assertEquals("0011223344", tag.uidOrId)
        assertEquals("lf electra clone --id 0011223344", tag.cloneCommand)
        assertEquals("lf electra sim --id 0011223344", tag.simCommand)
    }

    @Test fun gallagher() {
        val tag = TagWorkflowEngine.parseTag(
            "[+] GALLAGHER - Region: 0 Facility: 9876 Card No.: 1234 Issue Level: 1"
        )
        assertNotNull(tag)
        assertEquals(TagFamily.GALLAGHER, tag!!.family)
        assertEquals("lf gallagher clone --rc 0 --fc 9876 --cn 1234 --il 1", tag.cloneCommand)
        assertEquals("lf gallagher sim --rc 0 --fc 9876 --cn 1234 --il 1", tag.simCommand)
    }

    @Test fun gProxII() {
        val tag = TagWorkflowEngine.parseTag(
            "[+] G-Prox-II - Len: 26 FC: 123 Card: 1337 xor: 141, Raw: 11223344556677889900aabb"
        )
        assertNotNull(tag)
        assertEquals(TagFamily.GPROXII, tag!!.family)
        assertEquals("lf gproxii clone --xor 141 --fmt 26 --fc 123 --cn 1337", tag.cloneCommand)
        assertEquals("lf gproxii sim --xor 141 --fmt 26 --fc 123 --cn 1337", tag.simCommand)
        // The "Unknown len" variant (no FC/Card) must not be mistaken for the recognized one.
        val unknown = TagWorkflowEngine.parseTag("[+] G-Prox-II - Unknown len: 26 xor: 5, Raw: 1122334455")
        assertNull(unknown)
    }

    @Test fun ict() {
        val expectedRaw = "11111111222222223333333344444444555555556666666677777777"
        val tag = TagWorkflowEngine.parseTag(
            "[+] ICT - Type: ICT 24X, Decoded (24 bits): abcdef, Raw: $expectedRaw"
        )
        assertNotNull(tag)
        assertEquals(TagFamily.ICT, tag!!.family)
        assertEquals(expectedRaw, tag.uidOrId)
        assertEquals("lf ict clone --raw $expectedRaw", tag.cloneCommand)
        assertEquals("lf ict sim --raw $expectedRaw", tag.simCommand)
    }

    @Test fun idteck() {
        val tag = TagWorkflowEngine.parseTag(
            "[+] IDTECK Tag Found: Card ID 523707 ( 0x07F9BB ) Raw: 4944544B351FBE4B  chksum 0x90 ( ok )"
        )
        assertNotNull(tag)
        assertEquals(TagFamily.IDTECK, tag!!.family)
        assertEquals("523707", tag.uidOrId)
        assertEquals("lf idteck clone --raw 4944544B351FBE4B", tag.cloneCommand)
        assertEquals("lf idteck sim --raw 4944544B351FBE4B", tag.simCommand)
    }

    @Test fun jablotron() {
        val tag = TagWorkflowEngine.parseTag("[+] Jablotron - Card: 1b669, Raw: 00011b6699887766")
        assertNotNull(tag)
        assertEquals(TagFamily.JABLOTRON, tag!!.family)
        assertEquals("01B669", tag.uidOrId)
        assertEquals("lf jablotron clone --cn 01B669", tag.cloneCommand)
        assertEquals("lf jablotron sim --cn 01B669", tag.simCommand)
    }

    @Test fun keriScrambledMs() {
        val tag = TagWorkflowEngine.parseTag("[+] Scrambled MS - FC: 123 Card: 4567, Raw: E0000000089A5F3C")
        assertNotNull(tag)
        assertEquals(TagFamily.KERI, tag!!.family)
        assertEquals("lf keri clone -t m --fc 123 --cn 4567", tag.cloneCommand)
        assertEquals("lf keri sim -t m --fc 123 --cn 4567", tag.simCommand)
    }

    @Test fun keriInternalId() {
        val tag = TagWorkflowEngine.parseTag("[+] KERI - Internal ID: 112233, Raw: 0000000000112233")
        assertNotNull(tag)
        assertEquals(TagFamily.KERI, tag!!.family)
        assertEquals("lf keri clone -t i --cn 112233", tag.cloneCommand)
        assertEquals("lf keri sim -t i --cn 112233", tag.simCommand)
    }

    @Test fun keriNxt() {
        val tag = TagWorkflowEngine.parseTag("[+] KERI NXT - Raw: 11111111222222223333333344444444")
        assertNotNull(tag)
        assertEquals(TagFamily.KERI, tag!!.family)
        assertEquals("lf keri clone -t n --raw 11111111222222223333333344444444", tag.cloneCommand)
        assertEquals("lf keri sim -t n --raw 11111111222222223333333344444444", tag.simCommand)
    }

    @Test fun motorola() {
        val tag = TagWorkflowEngine.parseTag("[+] Motorola - fmt: 26 FC: 123 Card: 4567, Raw: 1234ABCD5678EF90")
        assertNotNull(tag)
        assertEquals(TagFamily.MOTOROLA, tag!!.family)
        assertEquals("1234ABCD5678EF90", tag.uidOrId)
        assertEquals("lf motorola clone --raw 1234ABCD5678EF90", tag.cloneCommand)
        // `lf motorola sim` re-broadcasts the graph buffer; it takes no identity flags at all.
        assertEquals("lf motorola sim", tag.simCommand)
    }

    @Test fun nedap() {
        val tag = TagWorkflowEngine.parseTag(
            "[+] NEDAP (128b) - ID: 001337 subtype: 1 customer code: 101 / 0x065 Raw: 00112233"
        )
        assertNotNull(tag)
        assertEquals(TagFamily.NEDAP, tag!!.family)
        assertEquals("lf nedap clone --st 1 --cc 101 --id 1337 --long", tag.cloneCommand)
        assertEquals("lf nedap sim --st 1 --cc 101 --id 1337 --long", tag.simCommand)

        val shortTag = TagWorkflowEngine.parseTag(
            "[+] NEDAP (64b) - ID: 01337 subtype: 5 customer code: 9 / 0x009 Raw: 0011"
        )
        assertNotNull(shortTag)
        assertEquals("lf nedap clone --st 5 --cc 9 --id 1337", shortTag!!.cloneCommand)
    }

    @Test fun nexwatchDetectedWithoutCloneCommand() {
        val tag = TagWorkflowEngine.parseTag("[+] NexWatch raw id : 0x1a2b3c4d")
        assertNotNull(tag)
        assertEquals(TagFamily.NEXWATCH, tag!!.family)
        assertEquals("1A2B3C4D", tag.uidOrId)
        assertNull(tag.cloneCommand)
        assertNull(tag.simCommand)
    }

    @Test fun noralsy() {
        val tag = TagWorkflowEngine.parseTag("[+] Noralsy - Card: 112233, Year: 2010, Raw: 0011223344556677")
        assertNotNull(tag)
        assertEquals(TagFamily.NORALSY, tag!!.family)
        assertEquals("lf noralsy clone --cn 112233 --year 2010", tag.cloneCommand)
        assertEquals("lf noralsy sim --cn 112233 --year 2010", tag.simCommand)
    }

    @Test fun pacStanley() {
        val tag = TagWorkflowEngine.parseTag("[+] PAC/Stanley - Card: AB12, Raw: 1122334455667788990011223344AABB")
        assertNotNull(tag)
        assertEquals(TagFamily.PAC, tag!!.family)
        assertEquals("1122334455667788990011223344AABB", tag.uidOrId)
        assertEquals("lf pac clone --raw 1122334455667788990011223344AABB", tag.cloneCommand)
        assertEquals("lf pac sim --raw 1122334455667788990011223344AABB", tag.simCommand)
    }

    @Test fun paxtonTargetsHitag2NotT5577() {
        val tag = TagWorkflowEngine.parseTag("[+] Paxton Net2.... 12345678 ( ff )")
        assertNotNull(tag)
        assertEquals(TagFamily.PAXTON, tag!!.family)
        assertEquals("lf paxton clone --id 12345678", tag.cloneCommand)
        assertEquals("lf paxton sim --id 12345678", tag.simCommand)

        val ctx = TagWorkflowEngine.ingest(WorkflowContext(), "lf paxton reader", "[+] Paxton Net2.... 12345678 ( ff )")
        val steps = TagWorkflowEngine.suggestNextSteps(ctx)
        val cloneStep = steps.first { it.command == "lf paxton clone --id 12345678" }
        assertTrue(cloneStep.placementPrompt!!.contains("Hitag 2"))
        assertTrue(steps.none { it.command.contains("t55xx") })
    }

    @Test fun presco() {
        val tag = TagWorkflowEngine.parseTag(
            "[+] Presco Site code: 1 User code: 2 Full code: 01234567 Raw: 0123456789abcdef00000000"
        )
        assertNotNull(tag)
        assertEquals(TagFamily.PRESCO, tag!!.family)
        assertEquals("01234567", tag.uidOrId)
        assertEquals("lf presco clone -c 01234567", tag.cloneCommand)
        assertEquals("lf presco sim -c 01234567", tag.simCommand)
    }

    @Test fun securakeyShortAndStandard() {
        val short = TagWorkflowEngine.parseTag("[+] Securakey Short - CN: 1234, Raw: 1122334455667788")
        assertNotNull(short)
        assertEquals(TagFamily.SECURAKEY, short!!.family)
        assertEquals("lf securakey clone --raw 1122334455667788", short.cloneCommand)

        val std = TagWorkflowEngine.parseTag(
            "[+] Securakey - len: 26 FC: 0x12 Card: 4567, Raw: 112233445566778899001122"
        )
        assertNotNull(std)
        assertEquals(TagFamily.SECURAKEY, std!!.family)
        assertEquals("lf securakey clone --raw 112233445566778899001122", std.cloneCommand)
    }

    @Test fun visa2000() {
        val tag = TagWorkflowEngine.parseTag("[+] Visa2000 - Card 112233, Raw: 0011223300445566")
        assertNotNull(tag)
        assertEquals(TagFamily.VISA2000, tag!!.family)
        assertEquals("lf visa2000 clone --cn 112233", tag.cloneCommand)
        assertEquals("lf visa2000 sim --cn 112233", tag.simCommand)
    }

    @Test fun watchnetKnownFormat() {
        // watchnet_print_result (cmdlfwatchnet.c) always appends the Wiegand/parity/Raw tail too.
        val tag = TagWorkflowEngine.parseTag(
            "[+] WatchNET - len: 55 FC: 10 CN: 1234 - Wiegand: 1a2b3c4d parity ( ok ), Raw: 112233445566778899001122"
        )
        assertNotNull(tag)
        assertEquals(TagFamily.WATCHNET, tag!!.family)
        assertEquals("lf watchnet clone --fc 10 --cn 1234", tag.cloneCommand)
        assertEquals("lf watchnet sim --fc 10 --cn 1234", tag.simCommand)
    }

    @Test fun watchnetUnsupportedFormatFallsBackToRaw() {
        val tag = TagWorkflowEngine.parseTag("[+] WatchNET - len: 26 (unsupported format), Raw: 112233445566778899001122")
        assertNotNull(tag)
        assertEquals(TagFamily.WATCHNET, tag!!.family)
        assertEquals("lf watchnet clone --raw 112233445566778899001122", tag.cloneCommand)
        assertEquals("lf watchnet sim --raw 112233445566778899001122", tag.simCommand)
    }

    @Test fun trovanAnimalId() {
        val tag = TagWorkflowEngine.parseTag("[+] Trovan animal ID 1A-2B3C-4D5E")
        assertNotNull(tag)
        assertEquals(TagFamily.TROVAN, tag!!.family)
        assertEquals("1A2B3C4D5E", tag.uidOrId)
        assertEquals("lf trovan clone --id 1A2B3C4D5E", tag.cloneCommand)
        // upstream has no `lf trovan sim`.
        assertNull(tag.simCommand)
    }

    @Test fun gen3MagicMifareIsDetected() {
        val tag = TagWorkflowEngine.parseTag(
            """
            [+] UID: 04 A1 B2 C3
            [+] ATQA: 00 04
            [+] SAK: 08 [2]
            [+] Magic capabilities... Gen 3 / APDU ( possibly )
            [+] Valid ISO 14443-A tag found: MIFARE Classic 1K
            """.trimIndent()
        )
        assertNotNull(tag)
        assertEquals(MagicCardType.GEN3, tag!!.magicType)
    }

    @Test fun em4305ChipWithSerialIsDetected() {
        val tag = TagWorkflowEngine.parseTag(
            """
            [+] Chip type..... EM4305
            [+] Serialno...... 1A2B3C4D
            [+] Block0........ 00148040
            """.trimIndent()
        )
        assertNotNull(tag)
        assertEquals(TagFamily.EM4X05, tag!!.family)
        assertEquals("1A2B3C4D", tag.uidOrId)
        assertEquals("EM4305", tag.fields.first { it.first == "Chip" }.second)
    }

    @Test fun em4469ChipWithNoSerialIsStillDetectedAsBlank() {
        val tag = TagWorkflowEngine.parseTag("[+] Chip type..... EM4469\n[+] Block0........ 00148078")
        assertNotNull(tag)
        assertEquals(TagFamily.EM4X05, tag!!.family)
        assertEquals("EM4469", tag.uidOrId) // no serial reported -> falls back to chip name
        assertTrue(tag.summaryBadge.contains("Blank", ignoreCase = true))
    }

    @Test fun em4x05SuggestsDumpThenWipeNotConfusedWithT55xx() {
        val tag = TagWorkflowEngine.parseTag("[+] Chip type..... EM4305\n[+] Serialno...... 1A2B3C4D")!!
        val ctx = WorkflowContext(detectedTag = tag)
        val steps = ctx.nextSteps()
        assertEquals("lf em 4x05 dump", steps.first { it.id == "em4x05_dump" }.command)
        val wipe = steps.first { it.id == "em4x05_wipe" }
        assertEquals("lf em 4x05 wipe", wipe.command)
        assertTrue(wipe.isDestructive)
        // Make sure the disjoint-value-set regexes really don't cross-match the other family.
        val t55 = TagWorkflowEngine.parseTag("[+] Chip type..... T55x7")
        assertEquals(TagFamily.T55XX, t55!!.family)
    }

    @Test fun em4x05RestoreOffersOnceADumpExistsAndMarksWriteSucceeded() {
        val scan = TagWorkflowEngine.ingest(WorkflowContext(), "lf em 4x05 info", "[+] Chip type..... EM4305\n[+] Serialno...... 1A2B3C4D")
        val afterDump = TagWorkflowEngine.ingest(scan, "lf em 4x05 dump", "[+] Saved 16 blocks to binary file `lf-4x05-1A2B3C4D-dump.bin`")
        val restoreStep = afterDump.nextSteps().first { it.id == "em4x05_restore" }
        assertEquals("lf em 4x05 restore -f lf-4x05-1A2B3C4D-dump.bin", restoreStep.command)

        val afterRestore = TagWorkflowEngine.ingest(afterDump, restoreStep.command, "[+] Writing to tag\n[+] done")
        assertTrue(afterRestore.lastWriteSucceeded)
    }
}
