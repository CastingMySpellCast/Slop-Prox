package dev.proxmark.pocket.commands

import dev.proxmark.pocket.FakeReader
import dev.proxmark.pocket.HostPm3Launcher
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.tools.ParamFileKind
import dev.proxmark.pocket.tools.ToolCatalog
import dev.proxmark.pocket.tools.ToolParam
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Lines the command browser builds, checked by the argument parser of the real client. Each
 * gets an option no command has, so the parser reports every problem of the line and the
 * command is never run: a line is good when that option is the only thing reported.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CommandLineParsesTest {
    private lateinit var root: File
    private lateinit var engine: ProcessPm3Engine
    private lateinit var launcher: HostPm3Launcher
    private lateinit var reader: FakeReader

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pm3-lines-").toFile()
        launcher = HostPm3Launcher(root)
        launcher.prepare()
        engine = ProcessPm3Engine(launcher)
        reader = FakeReader()
        assertTrue(engine.open("tcp:127.0.0.1:${reader.port}").ok)
    }

    @After
    fun tearDown() {
        engine.kill()
        reader.close()
        root.deleteRecursively()
    }

    private fun run(line: String) = AnsiParser.stripAnsi(engine.execute(line).output).replace("\r", "")

    @Test
    fun everyFormBuildsLinesTheClientAccepts() {
        var catalog = CommandCatalog.parse(launcher.commandsFile.readText())
        val dump = CommandDump.parse(run(CommandDump.COMMAND))
        assertTrue("The dump lists only ${dump.available.size} commands", dump.available.size > 1000)
        catalog = catalog.plus(dump.missingFrom(catalog))

        val problems = mutableListOf<String>()
        val absent = mutableListOf<String>()
        var lines = 0
        for (name in catalog.commands.keys) {
            // reveng reads its own command line and has no help the form could be read from;
            // the line the browser sends for it is run instead
            if (name == "reveng") {
                val form = CommandFormParser.parse(catalog.commands.getValue(name))
                val built = CommandLineBuilder.build(form, mapOf(form.options.single().key to listOf("-D")))
                if (!run(built.line).contains("CRC-", ignoreCase = true)) problems += "$name: ${built.line} listed no models"
                continue
            }
            // as the browser does it: the client's own help is what the form is made of
            val read = CommandFormParser.parseHelp(name, run("$name -h"))
            if (read == null) {
                problems += "$name: no help"
                continue
            }
            val form = CommandFormParser.parse(CommandFormParser.merge(catalog.commands[name], read))
            problems += form.problems.map { "$name: $it" }
            // a script reads its own arguments
            if (name == "script run") continue
            // the simulated reader is an RDV4, so it has no PM5 or USART commands
            if (dump.available[name] == false) {
                absent += name
                continue
            }
            for ((variant, values) in variants(form)) {
                val built = CommandLineBuilder.build(variant, values)
                if (!built.runnable) {
                    problems += "$name: ${built.errors} for $values"
                    continue
                }
                lines++
                refusal(built.line, name)?.let { problems += it }
            }
        }
        println("Checked $lines lines; ${absent.size} commands the reader lacks")
        assertEquals(problems.take(40).joinToString("\n"), 0, problems.size)
        assertTrue("Only $lines lines", lines > 3000)
        assertTrue("Unchecked: $absent", absent.size < 70 && absent.all { it.startsWith("pm5 ") || it.startsWith("usart ") || it in rdv4Lacks })
    }

    /** What the client's parser says against [line], a line of the command [name]; null when nothing. */
    private fun refusal(line: String, name: String): String? {
        // data rawdemod reads its first four characters itself and passes the rest on
        val probe = if (name == "data rawdemod") "$line $UNKNOWN" else line.replaceFirst(name, "$name $UNKNOWN")
        val output = run(probe)
        val refused = output.split('\n').filter { problem.containsMatchIn(it) && UNKNOWN !in it }
        return if ("invalid option \"$UNKNOWN\"" in output && refused.isEmpty()) null
        else "$probe\n    ${output.trim().lines().takeLast(4).joinToString("\n    ")}"
    }

    @Test
    fun everyQuickToolBuildsLinesTheClientAccepts() {
        val dump = CommandDump.parse(run(CommandDump.COMMAND))
        var lines = 0
        val problems = ToolCatalog.tools.flatMap { tool ->
            if (dump.available[tool.name] == false) return@flatMap emptyList()
            fun sample(param: ToolParam) = when {
                param.isFlagOnly -> "true"
                param.fileKind != ParamFileKind.NONE -> "my file.bin"
                else -> param.placeholder.ifBlank { param.defaultValue }.ifBlank { "1" }
            }
            val needed = tool.params.filter { it.required || it.defaultValue.isNotBlank() }
                .associate { it.id to it.defaultValue.ifBlank { sample(it) } }
            val everything = tool.params.associate { it.id to (it.choices.firstOrNull(String::isNotBlank) ?: sample(it)) }
            val choices = tool.params.flatMap { param -> param.choices.map { everything + (param.id to it) } }
            (listOf(needed, everything) + choices).distinct().mapNotNull { values ->
                lines++
                refusal(tool.buildCommand(values), tool.name)
            }
        }
        assertEquals(problems.joinToString("\n"), 0, problems.size)
        assertTrue("Only $lines lines", lines > 100)
    }

    @Test
    fun examplesOfferedAsRunnableAreAcceptedByTheClient() {
        val catalog = CommandCatalog.parse(launcher.commandsFile.readText())
        val dump = CommandDump.parse(run(CommandDump.COMMAND))
        var lines = 0
        val problems = mutableListOf<String>()
        for (doc in catalog.commands.values) {
            for (note in CommandNotes.parse(doc.notes, catalog.commands.keys).filter { it.runnable }) {
                // only the first command of a chain could be probed, the rest would run
                if (';' in note.text) continue
                val words = note.text.split(' ').filter { it.isNotEmpty() }
                val name = (minOf(words.size, 5) downTo 1).map { words.take(it).joinToString(" ") }
                    .first { it in catalog.commands }
                if (name == "script run" || dump.available[name] == false) continue
                lines++
                val line = (listOf(name) + words.drop(name.split(' ').size)).joinToString(" ")
                if (name !in wrongExamples) refusal(line, name)?.let { problems += "${note.text}\n$it" }
            }
        }
        println("Checked $lines examples")
        assertEquals(problems.joinToString("\n"), 0, problems.size)
        assertTrue("Only $lines examples", lines > 2000)
    }

    /** Every option at once, only the required ones, and each option alone after those. */
    private fun variants(form: CommandForm): List<Pair<CommandForm, Map<String, List<String>>>> {
        val settable = form.options.filter { it.kind != OptionKind.NOTE }
        val required = settable.filter { it.required } +
            form.groups.filter { it.required }.map { group -> settable.first { it.key == group.keys.first() } }
        val excluded = form.groups.flatMap { it.keys.drop(1) }.toSet()

        fun values(options: List<CommandOption>) = options.associate { it.key to sample(form.command, it) }

        val everything = form to values(settable.filter { it.key !in excluded })
        val needed = form to values(required)
        val each = settable.filter { it !in required }.map { option ->
            // another option of a required group takes the place of the one picked for it
            val others = form.groups.firstOrNull { option.key in it.keys }?.keys.orEmpty()
            val options = required.filter { it.key !in others } + option
            // listed last, so that a value it lacks is noticed
            form.copy(options = options) to values(options)
        }
        return listOf(everything, needed) + each
    }

    private fun sample(command: String, option: CommandOption): List<String> {
        val value = when {
            option.kind == OptionKind.FLAG -> "on"
            command == "data rawdemod" -> "-i"
            option.choices.isNotEmpty() -> option.choices.last()
            option.range != null -> option.range!!.first.toString()
            option.type == ValueType.HEX -> "01020304"
            CommandFiles.inputKind(command, option) != null -> "my file.bin"
            else -> "1"
        }
        return if (option.repeatable && option.kind == OptionKind.VALUE) listOf(value, value) else listOf(value)
    }

    private companion object {
        const val UNKNOWN = "--pm3parsecheck"
        // the client's own help has an example its parser refuses
        val wrongExamples = setOf(
            "data setgraphmarkers", "hf 14a apdu", "hf 15 slixprotectpage", "hf epa sim", "hf felica auth2",
            "hf fmcos tidcreatedf", "hf fudan rdbl", "hf mfdes mad", "hf secc sniff"
        )
        val rdv4Lacks = setOf(
            "data gensignal", "data test_ss8", "data test_ss32", "data test_ss32s", "hf seos sim", "hw lcd",
            "hw lcdreset", "prefs get beep", "prefs set beep"
        )
        // what argtable and the client say about arguments they cannot take
        val problem = Regex(
            "invalid option|invalid argument|missing option|excess option|unexpected argument|requires an argument|" +
                "extraneous option|ambiguous option|not available in this mode"
        )
    }
}
