package dev.proxmark.pocket

import dev.proxmark.pocket.commands.CommandCatalog
import dev.proxmark.pocket.commands.CommandFormParser
import dev.proxmark.pocket.commands.CommandLineBuilder
import dev.proxmark.pocket.commands.CommandStop
import dev.proxmark.pocket.firmware.FirmwareDiagnosis
import dev.proxmark.pocket.firmware.NextStep
import dev.proxmark.pocket.tools.DumpIdentity
import dev.proxmark.pocket.tools.DumpKind
import dev.proxmark.pocket.tools.IdentitySource
import dev.proxmark.pocket.tools.HostToolCatalog
import dev.proxmark.pocket.tools.VaultActions
import dev.proxmark.pocket.tools.VaultFile
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReviewFindingsTest {
    private val catalog by lazy {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "third_party/proxmark3/doc/commands.json").isFile }
        CommandCatalog.parse(File(root, "third_party/proxmark3/doc/commands.json").readText())
    }

    private fun line(name: String, vararg values: Pair<String, String>) = CommandLineBuilder.build(
        CommandFormParser.parse(catalog.commands.getValue(name)), values.groupBy({ it.first }, { it.second })
    )

    @Test fun aHalfWrittenReaderIsNotToBeReplugged() {
        val advice = FirmwareDiagnosis.explain("[!!] Staying in the bootloader, rerun the flash")!!
        assertFalse(advice.message, "Replug the reader first" in advice.message)
        assertTrue(advice.message, "hold" in advice.message.lowercase())
    }

    @Test fun theBundledFirmwareIsOfferedWhereItIsAdvised() {
        val advice = FirmwareDiagnosis.explain("[!!] You can force flashing this firmware")!!
        assertTrue(NextStep.FLASH in advice.next)
    }

    @Test fun aHitagNumberOfTheWrongLengthIsNotReadAsZero() {
        val tool = HostToolCatalog.forBinary("ht2crack5")
        val values = tool.params.associate { it.id to "1234567" }
        assertTrue(tool.problems(values).any { "exactly 8" in it })
    }

    @Test fun revengIsInTheCommandList() {
        assertTrue("reveng" in catalog.commands)
        assertEquals("reveng -g -v 11223344", line("reveng", "#0" to "-g -v 11223344").line)
    }

    @Test fun doubleVerboseCanBeSent() {
        assertEquals("hf mf ndefread -vv", line("hf mf ndefread", "-v" to "on", "-vv" to "on").line)
    }

    @Test fun aValueQuotedAsTheExamplesWriteItIsAccepted() {
        val built = line("hf mf eload", "-f" to "\"my card.bin\"")
        assertTrue(built.errors.toString(), built.runnable)
        assertEquals("hf mf eload -f \"my card.bin\"", built.line)
    }

    @Test fun sniffsThatReturnAtOnceSaySo() {
        for (command in listOf("hf thinfilm sniff", "hf secc sniff")) {
            assertEquals(CommandStop.READER_KEEPS_RUNNING, CommandStop.of(command))
            assertEquals(CommandStop.STOP, CommandStop.of(command, "$command -i"))
        }
    }

    @Test fun aScriptFromTheVaultIsAskedAbout() {
        val file = VaultFile(File("/tmp/wipe.lua"), DumpIdentity(DumpKind.SCRIPT, IdentitySource.FILE_FORMAT))
        val action = VaultActions.forFile(file).single()
        assertTrue(VaultActions.needsConfirmation(file, action))
    }
}
