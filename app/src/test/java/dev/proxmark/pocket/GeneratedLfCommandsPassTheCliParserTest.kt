package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.terminal.AnsiParser
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Validates every clone/sim/follow-up command [dev.proxmark.pocket.tools.TagParser] and
 * [dev.proxmark.pocket.tools.TagWorkflowEngine] can emit for the LF families and bug fixes added
 * on top of the original nine, against the real host client's argtable3 parser.
 *
 * Running `<command> -h` alone offline only proves the base command path exists; it does not
 * check flag names, because the offline-availability gate runs before argument parsing unless
 * `-h` is the command's only argument. Connected to even the minimal [FakeReader], a full command
 * with a bad flag prints an immediate argtable3 error ("invalid option ...", "... requires an
 * argument", "Try '... --help' for more information.") and returns to the prompt; a command with
 * valid flags instead proceeds into real logic and blocks waiting for a hardware reply the fake
 * reader never sends, which this test treats as a pass and then cancels.
 *
 * Each command gets its own fresh client process and fake reader connection. A command that
 * doesn't respond to a plain cancel (Enter) within [CANCEL_TIMEOUT_MS] needs [kill], which tears
 * down the whole client process; reusing one shared client/connection across many commands would
 * then silently run every later command disconnected (offline), where a bad flag is masked by the
 * generic "not available in this mode" gate instead of a real parser error.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GeneratedLfCommandsPassTheCliParserTest {
    private val errorMarkers = listOf("invalid option", "requires an argument", "for more information")

    /** Starts a fresh client, connects it to a fresh [FakeReader], runs [command], and tears both down. */
    private fun assertAcceptedByParser(command: String) {
        val root = Files.createTempDirectory("pm3-lf-cmd-test-").toFile()
        val launcher = HostPm3Launcher(root)
        launcher.prepare()
        val engine = ProcessPm3Engine(launcher)
        FakeReader().use { reader ->
            try {
                val opened = engine.open("tcp:127.0.0.1:${reader.port}")
                assertTrue("could not connect before `$command`: ${opened.error}\n${opened.output}", opened.ok)
                assertTrue("not connected before `$command`", engine.isConnected())

                val output = StringBuffer()
                val worker = thread {
                    runCatching { engine.execute(command) { output.append(it) } }
                }
                val deadlineMs = System.currentTimeMillis() + 2000
                while (System.currentTimeMillis() < deadlineMs && worker.isAlive) {
                    if (errorMarkers.any { it in output.toString() }) break
                    Thread.sleep(40)
                }
                val text = AnsiParser.stripAnsi(output.toString())
                val rejected = errorMarkers.any { it in text }
                if (worker.isAlive) {
                    engine.cancel()
                    worker.join(TimeUnit.SECONDS.toMillis(10))
                    if (worker.isAlive) {
                        engine.kill()
                        worker.join(TimeUnit.SECONDS.toMillis(10))
                    }
                } else {
                    worker.join(TimeUnit.SECONDS.toMillis(10))
                }
                assertFalse("`$command` was rejected by the CLI parser:\n$text", rejected)
            } finally {
                engine.kill()
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun newLfFamilyCloneAndSimCommandsAreAccepted() {
        val commands = listOf(
            "lf avid clone --id 046*794*110",
            "lf avid sim --id 046*794*110",
            "lf destron clone --uid A02B03C04D",
            "lf destron sim --uid A02B03C04D",
            "lf electra clone --id 0011223344",
            "lf electra sim --id 0011223344",
            "lf gallagher clone --rc 0 --fc 9876 --cn 1234 --il 1",
            "lf gallagher sim --rc 0 --fc 9876 --cn 1234 --il 1",
            "lf gproxii clone --xor 141 --fmt 26 --fc 123 --cn 1337",
            "lf gproxii sim --xor 141 --fmt 26 --fc 123 --cn 1337",
            "lf ict clone --raw 11111111222222223333333344444444555555556666666677777777",
            "lf ict sim --raw 11111111222222223333333344444444555555556666666677777777",
            "lf idteck clone --raw 4944544B351FBE4B",
            "lf idteck sim --raw 4944544B351FBE4B",
            "lf jablotron clone --cn 0000112233",
            "lf jablotron sim --cn 0000112233",
            "lf keri clone -t m --fc 123 --cn 4567",
            "lf keri sim -t m --fc 123 --cn 4567",
            "lf keri clone -t i --cn 112233",
            "lf keri sim -t i --cn 112233",
            "lf keri clone -t n --raw 11111111222222223333333344444444",
            "lf keri sim -t n --raw 11111111222222223333333344444444",
            "lf motorola clone --raw 1234ABCD5678EF90",
            "lf motorola sim",
            "lf nedap clone --st 1 --cc 101 --id 1337 --long",
            "lf nedap sim --st 1 --cc 101 --id 1337 --long",
            "lf nedap clone --st 5 --cc 9 --id 1337",
            "lf noralsy clone --cn 112233 --year 2010",
            "lf noralsy sim --cn 112233 --year 2010",
            "lf pac clone --raw 1122334455667788990011223344AABB",
            "lf pac sim --raw 1122334455667788990011223344AABB",
            "lf paxton clone --id 12345678",
            "lf paxton sim --id 12345678",
            "lf presco clone -c 01234567",
            "lf presco sim -c 01234567",
            "lf securakey clone --raw 1122334455667788",
            "lf securakey clone --raw 112233445566778899001122",
            "lf securakey sim --raw 1122334455667788",
            "lf visa2000 clone --cn 112233",
            "lf visa2000 sim --cn 112233",
            "lf watchnet clone --fc 10 --cn 1234",
            "lf watchnet sim --fc 10 --cn 1234",
            "lf trovan clone --id 1A2B3C4D5E"
        )
        for (command in commands) assertAcceptedByParser(command)
    }

    @Test
    fun newLfFamilyReaderCommandsAreAccepted() {
        val families = listOf(
            "avid", "destron", "electra", "gallagher", "gproxii", "ict", "idteck", "jablotron", "keri",
            "motorola", "nedap", "nexwatch", "noralsy", "pac", "paxton", "presco", "securakey", "visa2000",
            "watchnet", "trovan"
        )
        for (family in families) assertAcceptedByParser("lf $family reader")
    }

    @Test
    fun bugFixCommandsAreAccepted() {
        val commands = listOf(
            // hf mf restore --uid fallback when no key filename was parsed (restore-without-key bug).
            "hf mf restore --1k -f nonexistent-dump.bin --uid 04A1B2C3",
            // hf mf eload needs the same size flag as the dump, or it silently truncates to --1k.
            "hf mf eload --4k -f nonexistent-dump.bin",
            // lf t55xx wipe needs -p once chk has recovered the chip's password.
            "lf t55xx wipe -p DEADBEEF",
            // hf 14a sniff needs -i for Stop to interrupt anything.
            "hf 14a sniff -i",
            // the loclass online attack and its matching offline crack.
            "hf iclass sim -t 2",
            "hf iclass loclass -f iclass_mac_attack.bin",
            // lf search -1 reads the already-captured graph buffer; -u re-triggers a live antenna read.
            "lf search -1"
        )
        for (command in commands) assertAcceptedByParser(command)
    }

    @Test
    fun em4x05AndGen4MagicCommandsAreAccepted() {
        val commands = listOf(
            // Gen4 GTU/GDM full-dump write, added alongside the existing Gen1A cload/Gen2 restore paths.
            "hf mf gload --1k -f nonexistent-dump.bin",
            // The bare EM4305/4469/4205/4369 chip as its own family (TagFamily.EM4X05).
            "lf em 4x05 info",
            "lf em 4x05 dump",
            "lf em 4x05 restore -f nonexistent-dump.bin",
            "lf em 4x05 wipe"
        )
        for (command in commands) assertAcceptedByParser(command)
    }

    @Test
    fun aBadFlagIsActuallyCaught() {
        // Negative control: proves assertAcceptedByParser really distinguishes a rejected
        // command from a merely-blocked one, instead of passing vacuously.
        var threw = false
        try {
            assertAcceptedByParser("lf avid clone --bogusflag 1")
        } catch (e: AssertionError) {
            threw = true
        }
        assertTrue("a bad flag must fail assertAcceptedByParser", threw)
    }
}
