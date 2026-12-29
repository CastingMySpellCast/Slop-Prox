package dev.proxmark.pocket.commands

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The command browser's reading of commands.json and help texts, and the lines it builds. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CommandBrowserTest {
    private val catalog by lazy {
        val host = File(System.getProperty("pm3.host") ?: "build/pm3-host")
        CommandCatalog.parse(File(host, "commands.json").readText())
    }

    private fun form(name: String) = CommandFormParser.parse(catalog.commands.getValue(name))

    private fun option(name: String, key: String) = form(name).options.first { it.key == key }

    private fun line(name: String, vararg values: Pair<String, String>) =
        CommandLineBuilder.build(form(name), values.groupBy({ it.first }, { it.second }))

    @Test fun everyListedCommandBecomesAForm() {
        assertTrue("Only ${catalog.commands.size} commands", catalog.commands.size > 1000)
        val problems = catalog.commands.values.flatMap { doc ->
            val form = CommandFormParser.parse(doc)
            val listed = doc.options.count { it.isNotBlank() && !it.trim().startsWith("-h, --help") }
            // a positional the usage names but the options do not is added
            val missing = if (form.options.size < listed) listOf("lost ${listed - form.options.size} options") else emptyList()
            (form.problems + missing).map { "${doc.name}: $it" }
        }
        assertEquals(problems.joinToString("\n"), emptyList<String>(), problems)
    }

    @Test fun formsReadRequiredRepeatedAndPositionalArguments() {
        val key = option("hf mf autopwn", "-k")
        assertEquals(OptionKind.VALUE, key.kind)
        assertTrue(key.repeatable)
        assertFalse(key.required)
        assertEquals(ValueType.HEX, key.type)
        assertEquals("--key", key.flags.last())

        assertTrue(option("hf mf eload", "-f").required)
        assertEquals(OptionKind.FLAG, option("hf mf eload", "--4k").kind)

        val raw = form("hf 14a raw").options.single { it.kind == OptionKind.POSITIONAL }
        assertTrue(raw.required && raw.repeatable)
        assertEquals(OptionKind.FLAG, option("hf 14a raw", "-3").kind)

        val rights = option("hf mfdes createfile", "--rrights")
        assertEquals(listOf("key0", "key1"), rights.choices.take(2))
        assertEquals("deny", rights.choices.last())
        assertEquals(16, rights.choices.size)
        assertEquals(listOf("plain", "mac", "encrypt"), option("hf mfdes createfile", "--amode").choices)
        assertEquals(1L..15L, option("hf 14a sim", "-t").range)
        assertEquals("95", CommandOption(OptionKind.VALUE, help = "threshold (def 95)").default)
        assertEquals("mfdes_default_keys", option("hf mfdes chk", "-f").default)
        assertEquals("5", CommandOption(OptionKind.VALUE, help = "retries, default: 5").default)
        assertNull(CommandOption(OptionKind.VALUE, help = "default key for NDEF").default)
        assertTrue(option("hf mf autopwn", "-a").isDefaultFlag)

        assertEquals(listOf("Card size"), form("hf mf cload").groups.map { it.title })
        assertEquals(listOf("Key type"), form("hf mf rdbl").groups.map { it.title })
        assertEquals(mapOf("-i" to listOf("on")), form("hf 14a sniff").initialValues)
    }

    @Test fun linesQuoteValuesAndKeepArgumentOrder() {
        assertEquals(
            "hf mf autopwn -k FFFFFFFFFFFF -k A0A1A2A3A4A5 --1k",
            line("hf mf autopwn", "--1k" to "on", "-k" to "FFFFFFFFFFFF", "-k" to "A0A1A2A3A4A5").line
        )
        assertEquals("hf mf eload -f \"my card.bin\" --4k", line("hf mf eload", "-f" to " my card.bin ", "--4k" to "on").line)
        assertEquals("hf 14a raw -c -s 30 00", line("hf 14a raw", "-s" to "on", "-c" to "on", "#0" to "30 00").line)
        assertEquals("script run hf_mf_autopwn -d -k \"a b\"", line("script run", "#0" to "hf_mf_autopwn", "#1" to "-d -k \"a b\"").line)
        assertEquals("data rawdemod --fs -i -c 64", line("data rawdemod", "--fs" to "on", "#0" to "-i -c 64").line)
        assertEquals("rem -- -x", line("rem", "#0" to "-x").line)
        assertEquals("hf 14a sim -t 1 -u \"01 02 03 04\"", line("hf 14a sim", "-t" to "1", "-u" to "01 02 03 04").line)
    }

    @Test fun linesThatCannotBeWrittenAreRefused() {
        assertFalse(line("hf mf eload").runnable)
        assertTrue(line("hf mf eload").errors.single().contains("-f is required"))
        assertFalse(line("hf mf eload", "-f" to "a;hw reset").runnable)
        assertFalse(line("hf mf eload", "-f" to "a\nb").runnable)
        assertFalse(line("hf mf eload", "-f" to "a\u001b[Ab").runnable)
        assertFalse(line("hf mf eload", "-f" to "é".repeat(2100)).runnable)
        assertFalse(line("hf mf eload", "-f" to "it's here.bin").runnable)
        assertTrue(line("hf mf eload", "-f" to "it's.bin").runnable)
        assertFalse(line("script run", "#0" to "my script").runnable)
        assertFalse(line("data rawdemod").runnable)
        assertFalse(line("data rawdemod", "--fs" to "on", "--ab" to "on").runnable)
        assertFalse(line("hf mf cload", "--1k" to "on", "--4k" to "on").runnable)
        // the client has no default size for these two, unlike for the others
        assertEquals(listOf("Pick a card size"), line("hf mf sim").errors)
        assertFalse(line("hf mf staticnested", "-k" to "FFFFFFFFFFFF").runnable)
        assertTrue(line("hf mf dump").runnable)

        val typed = line("hf mf autopwn", "-k" to "FFF", "-s" to "x")
        assertTrue(typed.runnable)
        assertEquals(2, typed.warnings.size)
        assertTrue(line("hf 14a sim", "-t" to "16").warnings.single().contains("1-15"))
    }

    @Test fun helpOfTheClientIsReadWithItsWrappedLines() {
        val help = """
            [usb] pm3 --> trace list -h

            Annotate trace buffer with selected protocol data

            usage:
                trace list [-h1crux] [--frame] [-t <str>]
                                [-f <fn>]

            options:
                -h, --help                     This help
                -1, --buffer                   use data from trace buffer
                --frame                        show frame delay times
                -c                             mark CRC bytes
                -r                             show relative times
                -u                             display times in microseconds
                -x                             show hexdump to convert to pcap(ng)
                                               or to import into Wireshark
                -t, --type <str>               protocol to annotate the trace
                -f, --file <fn>                filename of dictionary

            examples/notes:
                trace list -t raw              -> just show raw data

        """.trimIndent().replace("\n", "\r\n")
        val read = CommandFormParser.parseHelp("trace list", help)
        assertNotNull(read)
        assertEquals("trace list [-h1crux] [--frame] [-t <str>] [-f <fn>]", read!!.usage)
        assertEquals("Annotate trace buffer with selected protocol data", read.description)
        assertEquals(listOf("trace list -t raw              -> just show raw data"), read.notes)
        val form = CommandFormParser.parse(read)
        assertEquals(emptyList<String>(), form.problems)
        assertEquals(8, form.options.size)
        assertEquals("show hexdump to convert to pcap(ng) or to import into Wireshark", form.options.first { it.key == "-x" }.help)
        assertNull(CommandFormParser.parseHelp("x", "[!] This command is not available"))
    }

    @Test fun theDumpTellsAvailabilityCategoriesAndUnlistedCommands() {
        // "hf mf notarealcmd" stands in for a command the running client reports that this build's
        // commands.json predates -- a real such gap can't be pinned to one literal name, since
        // the client and the bundled catalog both change over time.
        val dump = CommandDump.parse(
            "help                     |Y       |Use `<command> help` for details of a command\n" +
                "\n### hf 14a\n\n { ISO14443A RFIDs...                  }\n\n" +
                "command                  |offline |description\n" +
                "-------                  |------- |-----------\n" +
                "hf 14a help              |Y       |This help\n" +
                "hf 14a list              |Y       |List ISO 14443-a history\n" +
                "hf 14a sniff             |N       |Sniff ISO 14443-a traffic\n" +
                "hf mf notarealcmd        |N       |Load dump file to card\n"
        )
        assertEquals(true, dump.available["hf 14a list"])
        assertEquals(false, dump.available["hf 14a sniff"])
        assertEquals("ISO14443A RFIDs", dump.categories["hf 14a"])
        assertEquals(listOf("hf mf notarealcmd"), dump.missingFrom(catalog).map { it.name })
        val extended = catalog.plus(dump.missingFrom(catalog))
        assertNotNull(extended.commands["hf mf notarealcmd"])
        assertNotNull(extended.node("hf mf")?.get("notarealcmd"))
    }

    @Test fun theTreeAndSearchReachEveryCommand() {
        assertEquals(catalog.commands.size, catalog.root.size)
        assertNotNull(catalog.node("hf mf")?.get("autopwn")?.command)
        assertNull(catalog.node("hf nothing"))
        assertTrue(catalog.root["hf"]!!.isCategory)
        assertEquals("hf mf autopwn", catalog.search("hf mf autopwn").first().name)
        assertEquals("hf mf autopwn", catalog.search("autopwn mf").first().name)
        // found through what the category is known as, and through the client's title for it
        assertTrue(catalog.search("desfire").size > 20)
        assertTrue(catalog.search("iso14443a sniff").any { it.name == "hf 14a sniff" })
        assertTrue(catalog.search("t5577 wipe").any { it.name == "lf t55xx wipe" })
        assertTrue(catalog.search("  ").isEmpty())
        val titled = catalog.plus(emptyList(), mapOf("lf pac" to "PAC/Stanley RFIDs"))
        assertTrue(titled.search("stanley clone").any { it.name == "lf pac clone" })
        assertEquals("PAC/Stanley RFIDs", titled.node("lf pac")!!.title)
    }

    @Test fun examplesAreToldFromRemarks() {
        val notes = CommandNotes.parse(
            listOf(
                "hf mf rdbl --blk 0 -k FFFFFFFFFFFF   -> read block 0",
                "hf iclass sim -t 2                  --> execute loclass attack online part",
                "data qrcode -f <filename>",
                "lf em 4x70 calc --rnd 45F54ADA252AAC (pm3 test key)",
                "Card must be on the antenna",
                "",
                "clear the buffer first"
            ),
            catalog.commands.keys
        )
        assertEquals(CommandNote("hf mf rdbl --blk 0 -k FFFFFFFFFFFF", "read block 0", true, true), notes[0])
        assertEquals(CommandNote("hf iclass sim -t 2", "execute loclass attack online part", true, true), notes[1])
        assertEquals(CommandNote("data qrcode -f <filename>", isExample = true), notes[2])
        assertEquals(CommandNote("lf em 4x70 calc --rnd 45F54ADA252AAC", "pm3 test key", true, true), notes[3])
        assertEquals(listOf(false, false), notes.drop(4).map { it.isExample })
        val all = catalog.commands.values.flatMap { CommandNotes.parse(it.notes, catalog.commands.keys) }
        assertTrue(all.count { it.runnable } > 2000)
        assertTrue(all.none { it.runnable && '<' in it.text })
    }

    @Test fun eachWayOfStoppingIsToldApart() {
        val named = CommandStop.buttonOnly + CommandStop.detached + CommandStop.interactive.keys + CommandStop.live +
            CommandStop.finite
        assertEquals(emptyList<String>(), named.filter { it !in catalog.commands })
        for ((name, flags) in CommandStop.interactive) {
            val known = form(name).options.flatMap { it.flags }
            assertEquals(name, emptyList<String>(), flags.filter { it !in known })
        }
        fun stop(name: String, line: String = name) = CommandStop.of(name, line)
        assertEquals(CommandStop.STOP, stop("hf 14a sniff", "hf 14a sniff -i"))
        assertEquals(CommandStop.READER_KEEPS_RUNNING, stop("hf 14a sniff"))
        assertEquals(CommandStop.STOP, stop("hf mf sim", "hf mf sim -e -x --1k"))
        assertEquals(CommandStop.BUTTON, stop("hf iclass sniff"))
        assertEquals(CommandStop.STOP, stop("lf hid sim"))
        assertEquals(CommandStop.READER_KEEPS_RUNNING, stop("lf hitag sim"))
        assertEquals(CommandStop.STOP, stop("lf em 410x reader", "lf em 410x reader -@"))
        assertEquals(CommandStop.ON_ITS_OWN, stop("lf sniff", "lf sniff -s 3000"))
        assertEquals(CommandStop.STOP, stop("lf sniff", "lf sniff -@"))
        assertEquals(CommandStop.ON_ITS_OWN, stop("lf t55xx sniff"))
        assertEquals(CommandStop.ON_ITS_OWN, stop("hf texkom sim", "hf texkom sim --raw FFFF --timeout 1000"))
        assertEquals(CommandStop.READER_KEEPS_RUNNING, stop("hf texkom sim", "hf texkom sim --raw FFFF"))
        assertEquals(CommandStop.ON_ITS_OWN, stop("hf mf rdbl"))
        assertEquals(CommandStop.BUTTON, stop("smart ccid"))
        assertEquals(CommandStop.STOP, stop("smart pcsc"))
        assertEquals(CommandStop.STOP, stop("mqtt receive"))
    }

    @Test fun writingCommandsAreConfirmed() {
        for (command in listOf(
            "hf mf wrbl", "hf mf restore", "hf mf cload", "lf t55xx wipe", "lf em 410x clone", "hf mfu setuid",
            "mem load", "mem spiffs wipe", "smart upgrade", "pm5 fpga upgrade", "hf iclass encode",
            "hf mfdes formatpicc", "hw bootloader", "hf 15 cfinalize", "lf t55xx chk", "hf mfp chconf", "script run",
            "hf iclass legrec"
        )) {
            assertTrue(command, CommandRisk.needsConfirmation(command))
        }
        // whatever warns of damage in its help is among them
        val warns = Regex("brick|irreversib|DANGER!", RegexOption.IGNORE_CASE)
        val flagged = catalog.commands.values.filter { warns.containsMatchIn(it.description) }
        assertTrue(flagged.size >= 5)
        assertEquals(emptyList<String>(), flagged.map { it.name }.filterNot { CommandRisk.needsConfirmation(it) })
        assertTrue(CommandRisk.needsConfirmation("lf t55xx read", "lf t55xx read -b 0 -o"))
        assertFalse(CommandRisk.needsConfirmation("lf t55xx read", "lf t55xx read -b 0"))
        // as the form writes them, so that the flags named are ones the command has
        for ((command, flags) in CommandRisk.flagged) {
            val options = form(command).options
            for (flag in flags.filter { it.startsWith("-") }) {
                assertTrue("$command $flag", options.any { flag in it.flags })
            }
            val chosen = options.first { option -> option.flags.any { it in flags } }
            val line = CommandLineBuilder.build(form(command), mapOf(chosen.key to listOf("on"))).line
            assertTrue(line, CommandRisk.needsConfirmation(command, line))
            assertFalse(command, CommandRisk.needsConfirmation(command))
        }
        for (command in listOf(
            "hf mf rdbl", "hf search", "lf search", "trace list", "trace load", "data load", "wiegand encode",
            "hf mf eload", "hf 14a sniff", "hw version"
        )) {
            assertFalse(command, CommandRisk.needsConfirmation(command))
        }
    }

    @Test fun filePickersOfferTheMatchingFilesForInputsOnly() {
        fun kind(command: String, key: String) = CommandFiles.inputKind(command, option(command, key))
        assertEquals(FileKind.DICTIONARY, kind("hf mf autopwn", "-f"))
        assertEquals(FileKind.KEY, kind("hf mf restore", "-k"))
        assertEquals(FileKind.DUMP, kind("hf mf restore", "-f"))
        assertEquals(FileKind.DUMP, kind("hf mf eload", "-f"))
        assertEquals(FileKind.KEY, kind("hf mf dump", "-k"))
        assertNull(kind("hf mf dump", "-f"))
        assertNull(kind("trace save", "-f"))
        assertNull(kind("data save", "-f"))
        assertEquals(FileKind.TRACE, kind("trace load", "-f"))
        assertEquals(FileKind.SIGNAL, kind("data load", "-f"))
        assertEquals(FileKind.SCRIPT, kind("script run", "#0"))
        assertNull(kind("mem spiffs remove", "-f"))
        assertNotNull(kind("mem spiffs upload", "-s"))
        assertNull(kind("mem spiffs upload", "-d"))
        assertNull(kind("hf emrtd dump", "--dir"))
        assertNull(kind("prefs set savepaths", "--dump"))
        assertEquals(FileKind.DICTIONARY, kind("lf t55xx chk", "-f"))
        assertNull(kind("hf mf isen", "-f"))
        assertEquals(FileKind.ANY, kind("lf nedap sim", "-f"))

        val root = Files.createTempDirectory("pm3-files-").toFile()
        try {
            val user = File(root, "user").apply { mkdirs() }
            val share = File(root, "share")
            File(user, "hf-mf-01020304-dump.bin").writeText("x")
            File(user, "hf-mf-01020304-key.bin").writeText("x")
            File(user, "preferences.json").writeText("{}")
            File(user, "notes.txt").writeText("x")
            File(user, "logs").mkdirs()
            File(user, "logs/log.json").writeText("x")
            File(share, "dictionaries").mkdirs()
            File(share, "dictionaries/mfc_default_keys.dic").writeText("x")
            File(share, "luascripts").mkdirs()
            File(share, "luascripts/hf_read.lua").writeText("x")
            File(user, "cmdscripts").mkdirs()
            File(user, "cmdscripts/mine.cmd").writeText("x")

            fun names(kind: FileKind, everything: Boolean = false) =
                CommandFiles.list(user, share, kind, everything).map { it.argument }.sorted()

            assertEquals(listOf("hf-mf-01020304-dump.bin", "hf-mf-01020304-key.bin"), names(FileKind.DUMP))
            fun first(kind: FileKind) = CommandFiles.list(user, share, kind).first().argument
            assertEquals("hf-mf-01020304-dump.bin", first(FileKind.DUMP))
            assertEquals("hf-mf-01020304-key.bin", first(FileKind.KEY))
            assertTrue("notes.txt" in names(FileKind.DUMP, everything = true))
            assertFalse("preferences.json" in names(FileKind.DUMP, everything = true))
            assertEquals(listOf("mfc_default_keys.dic"), names(FileKind.DICTIONARY))
            assertEquals(listOf("hf_read.lua", "mine.cmd"), CommandFiles.list(user, share, FileKind.SCRIPT).map { it.label })
        } finally {
            root.deleteRecursively()
        }
    }
}
