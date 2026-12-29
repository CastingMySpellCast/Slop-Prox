package dev.proxmark.pocket.commands

import dev.proxmark.pocket.tools.ProxTool
import dev.proxmark.pocket.tools.TagParser
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.ToolCatalog
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The quick tools against commands.json; [CommandLineParsesTest] runs their lines past the client. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ToolCatalogCommandsTest {
    private val catalog by lazy {
        val host = File(System.getProperty("pm3.host") ?: "build/pm3-host")
        CommandCatalog.parse(File(host, "commands.json").readText())
    }

    private fun tool(id: String) = ToolCatalog.tools.first { it.id == id }

    // a write typed short counts as a write, so no command that only reads may be taken for one
    @Test fun noReadCommandIsTakenForAShortWrite() {
        val taken = catalog.commands.keys.filter {
            TagParser.mayBeShortWrite(it) && !TagParser.isWriteCommand(it) && !CommandRisk.needsConfirmation(it)
        }
        assertEquals(emptyList<String>(), taken)
    }

    // a misspelt name here would leave a script judged the other way
    @Test fun theScriptsJudgedByNameAreBundled() {
        val client = File("../third_party/proxmark3/client")
        val missing = TagWorkflowEngine.scriptsThatWriteNoCard.filterNot {
            File(client, "luascripts/$it.lua").isFile || File(client, "pyscripts/$it.py").isFile ||
                File(client, "cmdscripts/$it.cmd").isFile
        }
        assertEquals(emptyList<String>(), missing)
    }

    private fun form(tool: ProxTool) = CommandFormParser.parse(catalog.commands.getValue(tool.name))

    @Test fun everyCommandAndFlagIsInTheCommandList() {
        val failures = ToolCatalog.tools.flatMap { tool ->
            if (tool.name !in catalog.commands) return@flatMap listOf("${tool.id}: no command \"${tool.name}\"")
            val known = form(tool).options.flatMap { it.flags }.toSet()
            val used = tool.command.removePrefix(tool.name).split(' ') +
                tool.params.map { it.flag } + tool.params.flatMap { it.choices + it.defaultValue }
            used.filter { it.startsWith("-") && it !in known }.map { "${tool.id}: \"${tool.name}\" has no $it" }
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test fun everyOptionTheClientRequiresIsAskedForOrAlwaysGiven() {
        val failures = ToolCatalog.tools.flatMap { tool ->
            val given = tool.command.split(' ') + tool.params.filter { it.required || it.defaultValue.isNotBlank() }.map { it.flag }
            form(tool).options.filter { it.required && it.flags.none { flag -> flag in given } }
                .map { "${tool.id}: ${it.label.ifEmpty { it.key }}" }
        }
        assertEquals(emptyList<String>(), failures)
        // the client also refuses these without a card size, although its usage shows one as optional
        assertEquals("--1k", tool("hf_mf_sim").params.first { it.id == "size" }.defaultValue)
    }

    @Test fun toolsSendTheLinesTheClientNeeds() {
        fun line(id: String, vararg values: Pair<String, String>) = tool(id).buildCommand(mapOf(*values))
        assertEquals("hf 14a sniff -i", line("hf_14a_sniff"))
        assertEquals("piv scan -s", line("piv_scan"))
        assertEquals("lf search -1", line("lf_search_samples"))
        assertEquals("hf mf sim -i --4k", line("hf_mf_sim", "size" to "--4k"))
        assertEquals("hf mf dump --4k -k hf-mf-01020304-key.bin", line("hf_mf_dump", "size" to "--4k", "keys" to "hf-mf-01020304-key.bin"))
        assertEquals("hf mf eload --mini -f \"my card.bin\"", line("hf_mf_eload", "size" to "--mini", "file" to " my card.bin "))
        assertEquals("hf mf cload --2k -f \"my card.bin\"", line("hf_mf_cload", "size" to "--2k", "file" to "\"my card.bin\""))
        assertEquals("trace list -t mf -1", line("trace_list", "proto" to "mf", "buffer" to "true"))
        // without a size the client takes 1K, as it does when typed
        assertEquals("hf mf cload -f a.bin", line("hf_mf_cload", "file" to "a.bin"))
        assertEquals("lf t55xx wipe", line("lf_t55xx_wipe"))
        assertEquals("lf t55xx wipe -p 51243648", line("lf_t55xx_wipe_locked", "pwd" to "51243648"))
        assertEquals(listOf("Password of the tag is required"), tool("lf_t55xx_wipe_locked").problems(emptyMap()))
        assertEquals("hf iclass loclass -f iclass_mac_attack.bin", line("hf_iclass_loclass", "file" to "iclass_mac_attack.bin"))
        assertTrue(tool("hf_iclass_loclass").params.single().required)
        assertTrue(tool("hf_mf_restore").params.first { it.id == "keys" }.required)
        assertEquals(listOf("Key file of the dump is required"), tool("hf_mf_restore").problems(mapOf("file" to "a.bin")))
        assertTrue("trace list has no hitag", "hitag" !in tool("trace_list").params.first().choices)
    }

    @Test fun aToolTheBrowserWouldConfirmAsksFirstToo() {
        val unasked = ToolCatalog.tools.filter { CommandRisk.needsConfirmation(it.name, it.command) && !it.destructive }
        assertEquals(emptyList<String>(), unasked.map { it.id })
    }

    @Test fun noValueCanEndTheLineOrStartACommand() {
        val hostile = listOf("a;hw reset", "a\nhw reset", "a\r\nb", "x\u001b[A", "x\u0003y", "a \"b;\"", "a b'c")
        for (tool in ToolCatalog.tools) {
            for (param in tool.params.filterNot { it.isFlagOnly }) {
                for (value in hostile) {
                    val values = mapOf(param.id to value)
                    assertEquals("${tool.id} ${param.id} $value", "", tool.buildCommand(values))
                    assertTrue("${tool.id} ${param.id} $value", tool.problems(values).isNotEmpty())
                }
            }
        }
    }
}
