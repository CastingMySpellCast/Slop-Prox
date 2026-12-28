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

    @Test fun everyMagicCardWriteVerbIsDestructive() {
        // Gen4 GTU/GDM full-dump write and every other GDM/Gen3 verb that personalizes or wipes a
        // magic card, which commands.json lists but earlier destructiveTokens missed entirely.
        for (command in listOf(
            "hf mf gload --1k -f dump.bin",
            "hf mf gsetblk --blk 0 -d 00112233445566660102030405060708",
            "hf mf gchpwd --pwd 00000000 --newpwd 01020304",
            "hf mf gdmsetcfg -d 850000000000000000005A5A00000008",
            "hf mf gdmsethidblk --blk 0 -d 880494716904EA0C2394510800000000",
            "hf mf gdmsetsig -s 00112233",
            "hf mf gdmsetuid -u 01020304",
            "hf mf gen3blk -b 0 -d 00112233445566660102030405060708",
            "hf mf gen3freeze",
            "hf mf gen3uid -u 01020304",
            // compound (no-space) verbs that the plain "write"/"format"/"delete" tokens can't catch
            "hf mfu setkey -k 00000000000000000000000000000000",
            "hf mfdes setconfig --param 1234",
            "hf 14a ndefwrite -f myfilename",
            "hf mf ndefformat",
            "nfc mf cwrite -b 1 -d 00112233445566778899AABBCCDDEEFF",
            "nfc mf cformat",
            "hf cipurse delete",
            "hf mfdes deleteapp --aid 112233",
            "hf 15 writeafi --afi 07",
            "hf 15 slixwritepwd --pwd 00000000",
            "hw bootloader",
            "smart upgrade -f firmware.bin"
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

    @Test fun aTailWordAsAFlagsArgumentValueDoesNotMasqueradeAsTheVerb() {
        // Regression test: the tail-word fallback used to scan every token, so a filename or other
        // flag argument that happened to spell "dump"/"info"/etc made an unrelated, unrecognized
        // command auto-run eligible. Only the verb position (before any flag) may match now.
        for (command in listOf(
            "custom made up command --file dump",
            "custom made up command -f info",
            "made up thing --mode detect"
        )) {
            assertFalse("`$command` must not be auto-run eligible", CommandSafety.isAutoRunEligible(command))
        }
        // The real verb itself still allow-lists normally, whatever flags follow it.
        assertTrue(CommandSafety.isAutoRunEligible("lf avid reader --fc 9876"))
    }

    @Test fun scriptIsNeverAutoRunEligibleEvenWhenItEndsInATailWord() {
        // Regression test: "script run dump" used to pass the tail-word fallback (its last token
        // is literally "dump") because a `script` invocation's own arguments are unclassifiable.
        for (command in listOf("script run dump", "script run info", "script dump", "SCRIPT RUN DUMP")) {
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
