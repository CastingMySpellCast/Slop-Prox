package dev.proxmark.pocket.flow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandSafetyTest {
    @Test fun writesAndErasesAreDestructive() {
        for (command in listOf(
            "lf em 410x clone --id 0F0368568B",
            "lf avid clone --id 046*794*110",
            "hf mf cload -f dump.bin",
            "hf mf restore --1k -f dump.bin -k key.bin",
            "hf mf gdmwipe --gen1a",
            "lf t55xx wipe -p DEADBEEF",
            "lf em 4x05 unlock -p DEADBEEF",
            "hw flash -f firmware.elf"
        )) {
            assertTrue("`$command` should be destructive", CommandSafety.isDestructive(command))
        }
    }

    @Test fun readsAndSimAreNotDestructive() {
        for (command in listOf(
            "lf search -1", "hf search", "hf mf info", "lf avid reader", "trace list -t 14a",
            "lf avid sim --id 046*794*110", "hf mf sim --1k -u 04A1B2C3", "data plot",
            "wiegand decode --raw 2004ca2125"
        )) {
            assertFalse("`$command` should not be destructive", CommandSafety.isDestructive(command))
        }
    }

    @Test fun aDestructivePartAnywhereInASemicolonChainMakesTheWholeChainDestructive() {
        assertTrue(CommandSafety.isDestructive("hf mf info; hf mf cload -f dump.bin"))
        assertTrue(CommandSafety.isDestructive("hf mf cload -f dump.bin; hf mf view -f dump.bin"))
        // eload only loads the emulator's own RAM and sim only drives the antenna; neither
        // touches the card physically, matching tools/TagWorkflowEngine's existing eload+sim steps.
        assertFalse(CommandSafety.isDestructive("hf mf eload --1k -f dump.bin; hf mf sim --1k -u 04A1B2C3"))
    }

    @Test fun onlyAllowListedReadOnlyCommandsAreAutoRunEligible() {
        for (command in listOf(
            "lf search -1", "lf search", "lf read", "hf search", "hf mf info", "hf mfu info",
            "lf avid reader", "lf t55xx detect", "hf mf view -f dump.bin", "hf mf dump -f dump.bin",
            "lf em 410x demod", "trace list -t 14a", "trace save -f capture.trace", "data plot",
            "data rawdemod --ab", "analyse crc -d 11223344", "wiegand decode --raw 2004ca2125",
            "hw version", "hw status", "hw tune", "hw ping", "emv scan", "piv scan", "nfc decode"
        )) {
            assertTrue("`$command` should be auto-run eligible", CommandSafety.isAutoRunEligible(command))
        }
    }

    @Test fun writesScriptsAndUnknownCommandsAreNeverAutoRunEligible() {
        for (command in listOf(
            "lf em 410x clone --id 0F0368568B", "hf mf cload -f dump.bin", "hf mf gdmwipe --gen1a",
            "lf avid sim --id 046*794*110", // sim is a plain tap, never auto-run
            "script run hf_mf_autopwn", "script run anything", "custom made up command",
            "hf mf eload --1k -f dump.bin; hf mf sim --1k -u 04A1B2C3" // the sim half isn't allow-listed
        )) {
            assertFalse("`$command` must never auto-run", CommandSafety.isAutoRunEligible(command))
        }
    }

    @Test fun blankAndEmptyCommandsAreNeverAutoRunEligible() {
        assertFalse(CommandSafety.isAutoRunEligible(""))
        assertFalse(CommandSafety.isAutoRunEligible("   "))
        assertFalse(CommandSafety.isAutoRunEligible(";;;"))
    }

    @Test fun injectionCharactersAreRejected() {
        assertNotNull(CommandSafety.rejectInjection("dump.bin; hf mf cload -f pwned.bin"))
        assertNotNull(CommandSafety.rejectInjection("dump\nhf mf wipe"))
        assertNotNull(CommandSafety.rejectInjection("dump\r\nhf mf wipe"))
        assertNotNull(CommandSafety.rejectInjection("dump\u0000.bin"))
    }

    @Test fun ordinaryValuesAreAccepted() {
        assertNull(CommandSafety.rejectInjection("my card dump.bin"))
        assertNull(CommandSafety.rejectInjection("04A1B2C3"))
        assertNull(CommandSafety.rejectInjection("Office badge - front desk"))
    }
}
