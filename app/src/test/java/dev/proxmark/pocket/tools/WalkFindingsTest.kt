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
}
