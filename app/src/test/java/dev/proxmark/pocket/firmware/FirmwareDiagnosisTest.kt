package dev.proxmark.pocket.firmware

import dev.proxmark.pocket.nativebridge.FIRMWARE_MISMATCH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The messages here are what the host build of the client printed against a simulated bootloader. */
class FirmwareDiagnosisTest {
    private fun explain(vararg lines: String) = FirmwareDiagnosis.explain(lines.joinToString("\n"))

    @Test
    fun aLockedBootromOffersUnlocking() {
        val advice = explain(
            "[=] Note: Extending previous segment from 0x1b58 to 0x1b98 bytes",
            "[\u001B[31m!!\u001B[0m] Attempted to write bootloader but bootloader writes are not enabled",
            "[!] The flashing procedure failed, follow the suggested steps!",
            "[!!] Aborted on error"
        )!!
        assertEquals(listOf(NextStep.UNLOCK_BOOTLOADER), advice.next)
        assertTrue(advice.message.contains("locked. Nothing was written."))
    }

    @Test
    fun anOldBootloaderTooSmallForTheImageNeedsTheBootromFirst() {
        // the bootloader prints its warning on every flash; the PHDR error makes it the cause
        val warning = "[!!] Your bootloader does not support writing above 256k"
        val failed = explain(warning, "[=] Permitted flash range: 0x00102000-0x00140000",
            "[!!] Error: PHDR is not contained in Flash", "[!!] Firmware is probably too big for your device",
            "[!] The flashing procedure failed, follow the suggested steps!")!!
        assertEquals(listOf(NextStep.FLASH_BOOTROM), failed.next)
        assertNull(explain(warning, "[+] All done"))
        assertEquals(
            listOf(NextStep.CHOOSE_IMAGE),
            explain("[!!] Error: PHDR is not contained in Flash")!!.next
        )
    }

    @Test
    fun wirelessRefusalsPointToUsb() {
        val old = explain("[!!] This bootloader cannot flash over a wireless link (flags 0x000039f7)",
            "[=] Flash the bootrom over USB once, then retry.", "[=] Nothing was written.",
            "[-] Aborted by user")!!
        assertEquals(listOf(NextStep.USE_USB, NextStep.FLASH_BOOTROM), old.next)
        val silent = explain("[!!] No reply from bootloader. Wireless bootrom is not talking BWM.")!!
        // flash.c prints this for any wireless timeout, so it does not send anyone to the bootrom
        assertEquals(listOf(NextStep.RETRY, NextStep.USE_USB), silent.next)
    }

    @Test
    fun aMissingReaderIsNotBlamedOnTheFiles() {
        val advice = explain(
            "[+] Waiting for Proxmark3 to appear on socket:pm3-cap-d7c1a632cf",
            "[!] ERROR: invalid serial port socket:pm3-cap-d7c1a632cf",
            "[?] Hint: Try the shell script ``./pm3 --list` to get a list of possible serial ports",
            "[!!] Could not find Proxmark3 on socket:pm3-cap-d7c1a632cf.",
            "[!!] Aborted on error -4"
        )!!
        assertEquals(listOf(NextStep.RETRY, NextStep.USE_USB), advice.next)
    }

    @Test
    fun aFailedWriteCanBeRepeated() {
        val advice = explain(
            "[+]  0x00102000..0x001782db [0x762dc / 946 blocks]",
            "[!!] Error: Unexpected reply 0x00fe NACK (expected ACK)", "       Lock Error",
            "[!!] Error writing block 39 of 946", "[!] Staying in the bootloader, rerun the flash"
        )!!
        assertEquals(listOf(NextStep.RETRY), advice.next)
        assertTrue(advice.problem.contains("stays in its bootloader"))
    }

    @Test
    fun badFilesAreQuotedBack() {
        val advice = explain("[!!] Not an ELF file or wrong ELF type")!!
        assertTrue(advice.message.contains("(Not an ELF file or wrong ELF type)"))
        assertEquals(listOf(NextStep.CHOOSE_IMAGE), advice.next)
    }

    @Test
    fun otherSourcesCanBeForced() {
        val advice = explain(
            "[!!] ARM firmware does not match the source at the time the client was compiled",
            "[=] You can force flashing this firmware by using the option '--force'"
        )!!
        assertEquals(listOf(NextStep.FLASH, NextStep.CHOOSE_IMAGE, NextStep.FORCE), advice.next)
    }

    @Test
    fun unknownOutputKeepsTheClientsOwnError() {
        assertNull(explain("[!] something new"))
        assertNull(explain())
    }

    @Test
    fun aMismatchedReaderNeedsFlashing() {
        assertTrue(FirmwareDiagnosis.needsFlash("$FIRMWARE_MISMATCH Flash it."))
        assertFalse(FirmwareDiagnosis.needsFlash("The reader did not answer."))
        assertFalse(FirmwareDiagnosis.needsFlash(null))
    }
}
