package dev.proxmark.pocket

import dev.proxmark.pocket.commands.CommandRisk
import dev.proxmark.pocket.tools.DumpInspector
import dev.proxmark.pocket.tools.DumpType
import dev.proxmark.pocket.tools.ToolCatalog
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.VaultActions
import dev.proxmark.pocket.tools.VaultFile
import dev.proxmark.pocket.tools.WorkflowContext
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Whatever can damage a card asks first, wherever it is offered. */
class WriteSafetyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun riskyGuidedStepsAskFirst() {
        val outputs = File("src/test/resources/pm3").walkTopDown().filter { it.isFile }.toList()
        var risky = 0
        outputs.forEach { file ->
            val text = file.readText()
            listOf(text, text.replace("Password set...... No", "Password set...... Yes")).forEach { output ->
                listOf("hf search", "lf search", "lf t55xx detect", "lf em 4x05 info").forEach { command ->
                    TagWorkflowEngine.ingest(WorkflowContext(), command, output).nextSteps()
                        .filter { it.phoneNfcKind == null }
                        .forEach { step ->
                            val name = ToolCatalog.tools.map { it.name }.filter { step.command.startsWith("$it ") || step.command == it }
                                .maxByOrNull { it.length } ?: step.command.substringBefore(" -")
                            if (CommandRisk.needsConfirmation(name, step.command)) {
                                risky++
                                assertTrue(step.command, step.isDestructive)
                            }
                        }
                }
            }
        }
        assertTrue(risky > 0)
    }

    @Test fun riskyCatalogToolsAskFirst() {
        ToolCatalog.tools.filter { CommandRisk.needsConfirmation(it.name, it.command) }.forEach { tool ->
            assertTrue(tool.command, tool.destructive)
        }
    }

    private fun warnings(block0: String, action: String): List<String> {
        val bytes = ByteArray(1024)
        DumpInspector.parseHexBytes(block0, 16)!!.copyInto(bytes)
        for (sector in 0 until 16) {
            DumpInspector.parseHexBytes("FFFFFFFFFFFFFF078069FFFFFFFFFFFF", 16)!!.copyInto(bytes, sector * 64 + 48)
        }
        val file = temp.newFile("hf-mf-DEADBEEF-dump-${temp.root.list()!!.size}.bin").apply { writeBytes(bytes) }
        val vault = VaultFile(file, DumpType.identify(file), bytes)
        return VaultActions.warnings(vault, VaultActions.forFile(vault).first { it.id == action })
    }

    @Test fun writingABadBccIsSaidBeforehand() {
        for (action in listOf("restore", "cload", "gload")) {
            assertEquals(action, emptyList<String>(), warnings("DEADBEEF220804006263646566676869", action))
            assertTrue(action, warnings("DEADBEEF000804006263646566676869", action).any { "BCC" in it })
        }
    }
}
