package dev.proxmark.pocket.tools

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A first-time user's walk through scan, copy and check. */
class WalkFindingsTest {
    private fun WorkflowContext.after(command: String, output: String, status: Int? = null) =
        TagWorkflowEngine.ingest(this, command, output, status)

    private fun WorkflowContext.steps() = TagWorkflowEngine.suggestNextSteps(this)
    private fun WorkflowContext.primary() = steps().filter { it.isPrimary }.map { it.command }

    private fun em(id: String) = "[=] Checking for known tags...\n[+] EM 410x ID $id\n[+] Valid EM410x ID found!\n"

    private fun mf(uid: String) =
        "[+]  UID: $uid\n[+] ATQA: 00 04\n[+]  SAK: 08 [2]\n[+] Possible types:\n[+]    MIFARE Classic 1K\n"

    private fun emWritten(): WorkflowContext {
        val scanned = WorkflowContext().after("lf search", em("0F00112233"))
        val clone = requireNotNull(scanned.detectedTag?.cloneCommand)
        return scanned.after(clone, "[+] Done\n", 0)
    }

    @Test fun anotherFobScannedAfterAWriteIsNotCalledABadCopy() {
        val written = emWritten()
        assertNotNull(written.expected)
        val other = written.after("lf search", em("0A00000001"))
        assertNull(other.verify)
        assertNull(other.expected)
        assertEquals("0A00000001", other.lastCloneableLfTag?.uidOrId)
    }

    @Test fun afterAMismatchTheCardThatWasCopiedIsWrittenAgain() {
        val written = emWritten()
        val read = requireNotNull(written.expected?.readCommand)
        val back = written.after(read, em("0A00000001"))
        assertEquals(VerifyOutcome.MISMATCH, back.verify?.outcome)
        assertEquals(listOf(written.lastCommand), back.primary())
        assertTrue(back.steps().none { it.command == back.detectedTag?.cloneCommand })
    }

    @Test fun anLfSearchThatFindsNothingDropsTheOldCard() {
        val scanned = WorkflowContext().after("lf search", em("0F00112233"))
        val output = File("src/test/resources/pm3sim/lf/nocard/lf_search.txt").readText()
        val empty = scanned.after("lf search", output)
        assertNull(empty.detectedTag)
        assertTrue(empty.scanMissed)
    }

    @Test fun checkingForABlankOnAnEmptyAntennaSaysSo() {
        val dumped = WorkflowContext().after("hf 14a info", mf("04 A1 B2 C3")).after(
            "hf mf autopwn", "[+] Saved 1024 bytes to binary file `/pm3/hf-mf-04A1B2C3-dump.bin`\n"
        )
        val empty = dumped.after("hf mf info", "", -4)
        assertTrue(empty.scanMissed)
        assertTrue(empty.steps().none { it.isDestructive })
        assertNotNull(empty.lastHfDump)
    }

    @Test fun anUnrecognisedBlankDoesNotInviteReplacingTheCardToCopy() {
        val dumped = WorkflowContext().after("hf 14a info", mf("04 A1 B2 C3")).after(
            "hf mf autopwn", "[+] Saved 1024 bytes to binary file `/pm3/hf-mf-04A1B2C3-dump.bin`\n"
        )
        val blank = dumped.after("hf mf info", mf("11 22 33 44"))
        assertEquals(listOf("hf mf info"), blank.primary())
        val autopwn = blank.steps().first { it.command.startsWith("hf mf autopwn") }
        assertTrue(autopwn.isDestructive)
        assertTrue(autopwn.warning!!.contains("replaces the saved"))
    }

    @Test fun aGProxCardReadBackWithAnotherWordingIsStillTheCopy() {
        val card = DetectedTag(
            TagFamily.GPROXII, TagFrequency.LF_125, "Guardall G-Prox II", "FC 1 CN 2", "1234",
            cloneCommand = "lf gproxii clone --xor 0 --fmt 26 --fc 1 --cn 2", readCommand = "lf gproxii reader"
        )
        val written = WorkflowContext(expected = card, lastCloneableLfTag = card)
        val read = written.after("lf gproxii reader", "[+] G-Prox-II - Len: 26 FC: 1 Card: 2 xor: 0, Raw: 0a0b0c0d0e0f0a0b0c0d0e0f\n")
        assertEquals(VerifyOutcome.MATCH, read.verify?.outcome)
    }

    @Test fun cardsBuiltNotToBeCopiedSaySo() {
        for (family in listOf(TagFamily.EMV, TagFamily.SEOS, TagFamily.MIFARE_PLUS)) {
            val tag = DetectedTag(family, TagFrequency.HF_13_56, family.label, "UID 01020304", "01020304")
            assertNotNull(family.name, TagWorkflowEngine.cannotBeCopied(tag))
        }
    }

    @Test fun aFailedRestoreOffersTheKeysTheBlankMayAlreadyHold() {
        val dump = HfDumpArtifact(
            TagFamily.MIFARE_CLASSIC, "MIFARE Classic 1K", "04A1B2C3", "d.bin", "k.bin", "--1k"
        )
        val blank = DetectedTag(TagFamily.MIFARE_CLASSIC, TagFrequency.HF_13_56, "MIFARE Classic 1K", "", "11223344")
        val failed = WorkflowContext(detectedTag = blank, lastHfDump = dump)
            .after("hf mf restore --1k -f d.bin -k k.bin", "[-] Write block 4 ( fail )\n", -1)
        val again = failed.steps().single { it.id == "mf_restore_ka" }
        assertEquals("hf mf restore --1k -f d.bin -k k.bin --ka", again.command)
        assertTrue(again.isDestructive)
    }

    private fun dumped() = WorkflowContext().after("hf 14a info", mf("04 A1 B2 C3")).after(
        "hf mf autopwn", "[+] Saved 1024 bytes to binary file `/pm3/hf-mf-04A1B2C3-dump.bin`\n"
    )

    @Test fun scanningABlankDoesNotMakeItTheCardToCopy() {
        val blank = dumped().after(
            "auto", mf("11 22 33 44") + "[+] Saved 1024 bytes to binary file `/pm3/hf-mf-11223344-dump.bin`\n"
        )
        assertEquals("04A1B2C3", blank.lastHfDump?.uidOrId)
        assertNull(blank.lastDumpFile)
        assertTrue(blank.steps().none { it.isDestructive && "11223344-dump" in it.command })
    }

    @Test fun aRestoreThatOnlyKeptTheCardNumberCountsAsWritten() {
        val output = "[=]   0 | 04 A1 B2 C3 | ( fail ) key B\n[=]   1 | 00 00 00 00 | ( ok )\n"
        val written = dumped().after("hf mf info", mf("11 22 33 44"))
            .after("hf mf restore --1k -f /pm3/hf-mf-04A1B2C3-dump.bin -k k.bin", output, 0)
        assertTrue(written.lastWriteSucceeded)
        assertNull(written.expected)
        assertTrue(written.steps().none { it.id == "mf_restore_ka" })
        assertTrue(written.steps().any { it.id.startsWith("verify_write_") })
    }
}
