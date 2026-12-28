package dev.proxmark.pocket

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.terminal.CommandCompleter
import dev.proxmark.pocket.terminal.CommandHistory
import dev.proxmark.pocket.terminal.Completion
import dev.proxmark.pocket.terminal.CompletionFiles
import dev.proxmark.pocket.terminal.CompletionIndex
import dev.proxmark.pocket.terminal.CompletionOption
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

/** History and completion against the client's own command list, files checked by the client. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConsoleCompletionTest {
    private lateinit var root: File
    private lateinit var launcher: HostPm3Launcher
    private lateinit var engine: ProcessPm3Engine

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pm3-complete-test-").toFile()
        launcher = HostPm3Launcher(root)
        launcher.prepare()
        engine = ProcessPm3Engine(launcher)
    }

    @After
    fun tearDown() {
        engine.kill()
        root.deleteRecursively()
    }

    private val index by lazy { CompletionIndex.parse(launcher.commandsFile.readText()) }
    private val asked = mutableListOf<Pair<String, CompletionOption?>>()

    private fun complete(line: String, available: List<String> = engine.vocabulary(onlyAvailable = false)): Completion {
        val files = CompletionFiles(launcher.userDir, launcher.shareDir)
        return CommandCompleter(available, index) { command, option ->
            asked += command to option
            files.list(command, option)
        }.complete(line)
    }

    private fun Completion.labels() = candidates.map { it.label }

    private fun loads(line: String) {
        val output = engine.execute(line).output
        assertTrue("$line\n$output", output.contains("loaded", ignoreCase = true))
    }

    @Test
    fun theWholeCommandListIsUnderstood() {
        assertEquals(engine.vocabulary(onlyAvailable = false).toSet(), index.keys)
        assertTrue(index.values.all { command -> command.options.all { it.flags.isNotEmpty() || it.value != null } })
        val autopwn = index.getValue("hf mf autopwn").options
        assertEquals("<fn>", autopwn.first { "--file" in it.flags }.value)
        assertEquals(null, autopwn.first { "--1k" in it.flags }.value)
    }

    @Test
    fun commandWordsCompleteLikeTheDesktop() {
        assertTrue(complete("").labels().containsAll(listOf("hf", "lf", "data", "trace")))
        val mf = complete("hf m")
        assertTrue(mf.labels().containsAll(listOf("mf", "mfdes", "mfu")))
        assertEquals("hf mf", mf.tab)
        assertEquals("hf mf autopwn ", complete("hf mf auto").tab)
        // "auth4" and "autopwn" agree that far
        assertEquals("hf mf aut", complete("hf mf au").tab)
        assertEquals("HF MF autopwn ", complete("HF MF AUTO").tab)
        // only the last command of a chain, the rest stays
        assertEquals("hw ping; hf mf autopwn ", complete("hw ping; hf mf auto").tab)
        assertTrue("help" in complete("hf mf ").labels())
        assertEquals("hf zz", complete("hf zz").tab)
    }

    @Test
    fun optionsAndChoicesAreOffered() {
        val flags = complete("hf mf autopwn --1k --").labels()
        assertTrue("--file" in flags && "--2k" in flags)
        assertTrue("A used flag is not offered again: $flags", "--1k" !in flags)
        assertEquals(listOf("DES", "2TDEA", "3TDEA", "AES"), complete("hf mfdes getaids -t ").labels())
        assertEquals("hf mfdes getaids -t 3TDEA ", complete("hf mfdes getaids -t 3").tab)
        val key = complete("hf mfdes getaids -k ")
        assertEquals(emptyList<String>(), key.labels())
        assertTrue(key.hint!!.startsWith("<hex>"))
    }

    @Test
    fun whenDisconnectedOnlyOfflineCommandsAreOffered() {
        val offline = engine.vocabulary(onlyAvailable = true)
        assertTrue("mf" in complete("hf ", offline).labels())
        assertTrue("autopwn" !in complete("hf mf ", offline).labels())
    }

    @Test
    fun bundledFilesAreWrittenSoThatTheClientOpensThem() {
        val trace = complete("trace load -f ").candidates.first { "14a" in it.label }
        assertTrue(trace.label, File(trace.label).isAbsolute)
        loads(trace.line)
        loads(complete("data load -f lf_EM4102").candidates.first().line)

        val script = complete("script run hf_mf_autop")
        assertEquals("script run hf_mf_autopwn ", script.tab)
        assertTrue(engine.execute(script.tab + "-h").output.contains("autopwn", ignoreCase = true))

        val dictionaries = complete("hf mf fchk -f ").labels()
        assertTrue(dictionaries.toString(), "mfc_default_keys.dic" in dictionaries)
    }

    @Test
    fun savedFilesAreQuotedOrLeftOut() {
        val bundled = File(launcher.shareDir, "traces").listFiles()!!.first { it.name.endsWith(".pm3") }
        bundled.copyTo(File(launcher.userDir, "my signal.pm3"))
        bundled.copyTo(File(launcher.userDir, "bob's.pm3"))
        bundled.copyTo(File(launcher.userDir, "a;b.pm3"))
        val offered = complete("data load -f ")
        assertTrue(offered.labels().contains("my signal.pm3"))
        assertTrue(offered.labels().none { it.startsWith("bob") || it.startsWith("a;") })

        val mine = complete("data load -f my")
        assertEquals("data load -f \"my signal.pm3\" ", mine.tab)
        loads(mine.tab)
        // completing inside the quote the user opened
        assertEquals(mine.tab, complete("data load -f \"my sig").tab)
    }

    @Test
    fun historySurvivesARestartAndReturnsTheDraft() {
        val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("history", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val history = CommandHistory(prefs)
        history.record("hw version")
        history.record("  hf search  ")
        history.record("")
        history.record("hw version")
        assertEquals(listOf("hw version", "hf search"), history.entries)

        assertEquals("hw version", history.older("lf sea"))
        assertEquals("hf search", history.older("hw version"))
        assertEquals("hf search", history.older("hf search"))
        assertEquals("hw version", history.newer("hf search"))
        assertEquals("lf sea", history.newer("hw version"))
        assertEquals("lf sea", history.newer("lf sea"))
        // an edited line is kept as the draft
        assertEquals("hw version", history.older("hf search -v"))
        assertEquals("hf search -v", history.newer("hw version"))

        assertEquals(history.entries, CommandHistory(prefs).entries)
        assertEquals(listOf("hf search"), history.matching("SEA"))
        repeat(CommandHistory.LIMIT + 5) { history.record("msleep -t $it") }
        assertEquals(CommandHistory.LIMIT, CommandHistory(prefs).entries.size)
    }
}
