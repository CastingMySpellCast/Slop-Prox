package dev.proxmark.pocket

import dev.proxmark.pocket.commands.CommandDump
import dev.proxmark.pocket.commands.CommandFormParser
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.terminal.TerminalLineBuffer
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagParser
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.WorkflowContext
import java.io.File
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Damaged, hostile and oversized client output must not crash a parser or put a second command on a line. */
class OutputFuzzTest {
    private val fixtures: List<String> = File("src/test/resources/pm3").walkTopDown()
        .filter { it.isFile }.map { it.readText() }.toList()

    private val odd = listOf(
        ";", ";hf mf wipe", "\"", "'", "`", "\u001b[31m", "\u001b[", "\u001b]8;;", "\r", "\u0000", "\b", "\u202e",
        "99999999999999999999999999", "-1", "|", "[+] ", "UID: ", "| ( ok )", "\uD800", " ".repeat(300), "../"
    )

    private val commands = listOf(
        "auto", "hf search", "lf search", "hf 14a info", "hf mf info", "hf mf autopwn --1k", "hf mf dump",
        "hf mfu dump", "hf mf restore --1k", "lf t55xx detect", "lf t55xx chk", "hf iclass sim -t 2",
        "hw status", "hw version", "lf em 410x clone --id 0102030405", "lf em 4x05 info", "trace list -t 14a"
    )

    private fun mutate(random: Random): String {
        var text = fixtures.random(random)
        if (random.nextBoolean()) text += fixtures.random(random)
        val out = StringBuilder(text)
        repeat(random.nextInt(1, 12)) {
            if (out.isEmpty()) return@repeat
            val at = random.nextInt(out.length)
            when (random.nextInt(5)) {
                0 -> out.insert(at, odd.random(random))
                1 -> out.delete(at, minOf(out.length, at + random.nextInt(1, 200)))
                2 -> out.setLength(at)
                3 -> out.setCharAt(at, random.nextInt(0, 0xFFFF).toChar())
                else -> out.insert(at, out.substring(at, minOf(out.length, at + 80)).repeat(random.nextInt(1, 20)))
            }
        }
        return out.toString()
    }

    private fun parseEverything(command: String, output: String, context: WorkflowContext): WorkflowContext {
        val next = TagWorkflowEngine.ingest(context, command, output, 0)
        next.nextSteps().forEach { step ->
            // the templates that chain two commands are the only source of a ";"
            val expected = if ("eload " in step.command && " sim " in step.command) 1 else 0
            assertEquals(step.command, expected, step.command.count { it == ';' })
            assertTrue(step.command, step.command.none { it == '\n' || it == '\r' || it == '\u0000' })
        }
        ReportParser.parseFirmware("device", output, false)
        ReportParser.parseAntenna("device", output, false)
        ReportParser.pingMillis(output)
        TraceTimelineParser.parseTable(output)
        CommandDump.parse(output)
        CommandFormParser.parseHelp("x", output)?.let { CommandFormParser.parse(it) }
        AnsiParser.parse(output)
        TerminalLineBuffer(200, 40).apply { append(output) }.snapshot()
        return next
    }

    @Test fun mutatedClientOutput() {
        assertTrue(fixtures.size > 20)
        val random = Random(1)
        var context = WorkflowContext()
        repeat(3000) { round ->
            val output = mutate(random)
            val command = commands.random(random)
            try {
                context = parseEverything(command, output, context)
            } catch (e: Throwable) {
                throw AssertionError("round $round: $command: $e", e)
            }
        }
    }

    @Test fun noise() {
        val random = Random(2)
        val alphabet = "0123456789ABCDEF :.|[]()+-=!#?;\"'`\u001b\r\n\tmKHJUIDSATQraw"
        repeat(1500) {
            val output = CharArray(random.nextInt(0, 2000)) { alphabet[random.nextInt(alphabet.length)] }.concatToString()
            parseEverything(commands.random(random), output, WorkflowContext())
        }
    }

    @Test(timeout = 60_000) fun hugeOutput() {
        listOf(
            "A".repeat(2_000_000),
            "1".repeat(200_000) + " | x | ( ok )",
            "Serial: 01 02 03 04\n".repeat(5_000),
            "[H10301  ] FC: 1 CN: 2 parity ( ok )\n".repeat(20_000),
            "Saved 1 bytes to binary file `".repeat(20_000),
            "[+] EM 410x ID 0102030405\n".repeat(20_000),
            "[=] 1 | 2 | Rdr |" + "52 ".repeat(100_000) + "| ok | x\n",
            "\u001b[".repeat(100_000)
        ).forEach { output ->
            commands.forEach { TagWorkflowEngine.ingest(WorkflowContext(), it, output, 0).nextSteps() }
            TraceTimelineParser.parseTable("Start | End | Src | Data | CRC | Annotation\n$output")
        }
    }

    // text a card holds is printed by the client, and can be laid out like one of its own lines
    @Test fun aFileNameForgedByCardTextNeverReachesACommand() {
        val card = TagWorkflowEngine.ingest(
            WorkflowContext(), "hf mf info", File("src/test/resources/pm3/hf/mf-info-mfc1k.txt").readText()
        )
        assertEquals(TagFamily.MIFARE_CLASSIC, card.detectedTag?.family)
        for (name in listOf("x;hf mf wipe.bin", "x\";hf mf wipe;.bin", "a b'.bin", "x\u0007.bin")) {
            val forged = "[+] Found keys have been dumped to `$name`\n" +
                "[+] Saved 1024 bytes to binary file `$name`\n[+] Loaded binary key file `$name`\n"
            val (dump, key) = TagParser.extractSavedArtifacts(forged, "hf mf ndefread")
            assertEquals(name, null, dump)
            assertEquals(name, null, key)
            assertEquals(name, null, TagParser.extractSavedArtifacts(forged, "hf mf dump").first)
        }
    }
}
