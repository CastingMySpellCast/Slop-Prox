package dev.proxmark.pocket

import dev.proxmark.pocket.commands.CommandCatalog
import dev.proxmark.pocket.commands.CommandFiles
import dev.proxmark.pocket.commands.FileKind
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
import java.nio.file.Files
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

    @Test fun aPickedOrTypedScriptIsTheOneThatRuns() {
        val root = Files.createTempDirectory("scripts").toFile()
        val user = File(root, "user")
        val share = File(root, "share")
        fun file(path: String) = File(root, path).apply { parentFile!!.mkdirs(); writeText("x") }
        val own = file("user/luascripts/wipe.lua")
        file("share/luascripts/wipe.lua")
        val bundled = file("share/cmdscripts/clone.cmd")
        file("user/wipe.lua")

        val choices = CommandFiles.list(user, share, FileKind.SCRIPT)
        assertEquals(listOf("clone.cmd", "wipe.lua"), choices.map { it.label })
        assertEquals(listOf(bundled.absolutePath, own.absolutePath), choices.map { it.argument })
        fun run(line: String) = CommandFiles.withScriptPath(line, user, share)
        assertEquals("script run ${own.absolutePath} -k \"a  b\"", run("script run wipe -k \"a  b\""))
        assertEquals("script run ${own.absolutePath}", run("script run wipe.lua"))
        assertEquals("script run ${bundled.absolutePath}", run("script run clone"))
        assertEquals("script run nothing", run("script run nothing"))
        root.deleteRecursively()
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
