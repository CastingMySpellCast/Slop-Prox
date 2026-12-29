package dev.proxmark.pocket

import android.os.Looper
import dev.proxmark.pocket.nativebridge.InputPrompts
import dev.proxmark.pocket.nativebridge.Pm3Key
import dev.proxmark.pocket.nativebridge.Pm3Observer
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.terminal.AnsiParser
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Input to a running command, against the real client where it matters. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConsoleInputTest {
    private lateinit var root: File
    private lateinit var launcher: HostPm3Launcher
    private lateinit var engine: ProcessPm3Engine
    private val exits = CopyOnWriteArrayList<Int>()

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pm3-input-test-").toFile()
        launcher = HostPm3Launcher(root)
        launcher.prepare()
        engine = ProcessPm3Engine(launcher)
        engine.observe(object : Pm3Observer {
            override fun onClientExit(code: Int) {
                exits.add(code)
            }
        })
    }

    @After
    fun tearDown() {
        engine.kill()
        root.deleteRecursively()
    }

    // drives the controller's coroutines, which run on the paused main looper
    private fun SessionController.awaitUntil(what: String, done: SessionController.() -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!done()) {
            assertTrue("never $what:\n$output", System.nanoTime() < deadline)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            Thread.sleep(10)
        }
    }

    private fun controller(): SessionController {
        val app = RuntimeEnvironment.getApplication()
        return SessionController(app, Pm3SessionManager(app, nativeEngine = engine, resourceExtractor = { launcher.homeDir }))
    }

    @Test
    fun theConsoleShowsTheQuestionAndTheAnswerAndClears() {
        script("ask", "local utils = require('utils')\nif utils.confirm('Write the card') then print('said yes') else print('said no') end\n")
        val controller = controller()
        controller.executeCommand("script run ask")
        controller.awaitUntil("asked") { inputPrompt != null }
        assertEquals("script run ask", controller.runningCommand)
        assertTrue(controller.takesText)
        assertTrue(controller.sendInput("y"))
        controller.awaitUntil("finished") { activeCommandLabel == null }
        val text = controller.lineBuffer.plainText()
        // the answer stands after the question, as on a terminal
        assertTrue(text, "[y/n] ?y\nsaid yes" in text)
        assertNull(controller.inputPrompt)
        assertNull(controller.runningCommand)
        assertFalse(controller.takesText)
        assertFalse(controller.sendInput("late"))

        // the client's own clear leaves the screen empty and the scrollback in place
        controller.executeCommand("clear")
        controller.awaitUntil("cleared") { activeCommandLabel == null }
        assertTrue(controller.terminalScreenStart > 0)
        assertTrue("said yes" in controller.lineBuffer.plainText())
        controller.shutdown()
    }

    @Test
    fun stoppingAtAQuestionSaysWhyTheClientEnded() {
        script("bulk", "print('Press enter to program card 1')\nio.read()\nprint('programmed')\n")
        val controller = controller()
        controller.executeCommand("script run bulk")
        controller.awaitUntil("asked") { inputPrompt != null }
        controller.cancel()
        controller.awaitUntil("stopped") { activeCommandLabel == null }
        assertTrue(controller.output, "without pressing Enter" in controller.output)
        assertFalse(controller.output, "programmed" in controller.output)
        controller.shutdown()
    }

    @Test
    fun aCommandTypedWhileTheAppStartsIsNotCutOffByTheStart() {
        script("bulk", "print('Press enter to program card 1')\nio.read()\nprint('programmed')\n")
        val controller = controller()
        controller.executeCommand("script run bulk")
        // long enough for the command to be running before the start-up gets its turn
        Thread.sleep(2_000)
        controller.awaitUntil("asked") { inputPrompt != null }
        assertTrue(controller.sendInput(""))
        controller.awaitUntil("finished") { activeCommandLabel == null }
        assertTrue(controller.output, "programmed" in controller.output)
        controller.shutdown()
    }

    @Test
    fun aStoppedScriptThatAsksIsNotEndedWhileItWaitsForTheAnswer() {
        // reads in a way the source check does not see, so Stop presses Enter and waits
        script("late", "local read = io['re' .. 'ad']\nprint('working')\nread()\n" +
            "io.write('Keep the backup? [y/n] ')\nio.flush()\nprint('got ' .. read())\n")
        val controller = controller()
        controller.executeCommand("script run late")
        controller.awaitUntil("working") { "working" in output }
        controller.cancel()
        controller.awaitUntil("asked") { inputPrompt != null }
        // well past the grace
        repeat(200) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            Thread.sleep(5)
        }
        assertTrue(controller.output, controller.sendInput("y"))
        controller.awaitUntil("finished") { activeCommandLabel == null }
        assertTrue(controller.output, "got y" in controller.output)
        controller.shutdown()
    }

    private fun answers(tail: String, command: String = "script run x") =
        InputPrompts.detect(tail, command)?.answers?.map { it.label to it.send }

    @Test
    fun promptsOfTheBundledScriptsAreRecognised() {
        // utils.confirm, and the legic command's own question
        assertEquals(listOf("Yes" to "y", "No" to "n"), answers("\r\nDo you wish to continue [y/n] ?"))
        assertEquals(
            listOf("Yes" to "y", "No" to "n"),
            answers("[!] # changing the DCF is irreversible  #\r\nDo you really want to continue? y(es)/n(o) : ", "hf legic wrbl")
        )
        // utils.input asks on the line above, lf_em4100_bulk defaults to yes
        val bulk = InputPrompts.detect("\r\nEM4100 ID \u001B[32m0100000001\u001B[0m (default: y )\r\n > ", "script run x")
        assertEquals("EM4100 ID 0100000001 (default: y )", bulk?.question)
        assertEquals(listOf("Yes" to "", "No" to "n"), bulk?.answers?.map { it.label to it.send })
        assertEquals(listOf("Use hf-mf.bin" to ""), answers("Select a filename to store to (default: hf-mf.bin )\r\n > "))
        // Enter means "go on" in these, so Stop must not press it
        assertEquals(listOf("Continue" to ""), answers("Press enter to program card 7:12 (hex: 2006e20018)\r\n"))
        assertEquals(listOf("Continue" to ""), answers("Place the T5577 tag on the coil and press ENTER to continue.."))
        assertEquals(listOf("Continue" to ""), answers("[!] Please power the token and press <ENTER>\r\n"))
        // the client's own waits
        assertEquals(
            listOf("Continue" to ""),
            answers("[!] Add-on uart settings changed, please turn BT add-on OFF and ON again, then press Enter.\r\n", "usart btfactory")
        )
        assertEquals(
            listOf("Continue" to ""),
            answers("[=] Place the FM11RF08S card back on the antenna and press Enter to continue\r\n", "hf mf sen")
        )
        assertEquals(
            listOf("Continue" to "", "Retry" to "r", "Quit" to "q"),
            answers("Press Enter to write the next card, type 'r' and press Enter to retry, or type 'q' and press Enter to quit.\r\n")
        )
        assertEquals(listOf("Yes" to "", "No" to "n"), answers("  Continue with this operation (Enter/n) ? > "))
        assertEquals(listOf("Hex" to "h", "Decimal" to "d"), answers("Choose format HEX or DEC (engraved ID) (h/d) "))
        // any other unfinished line of a script asks for text; so does des_talk.py
        assertEquals(emptyList<Pair<String, String>>(), answers("Select profile (1-3): "))
        assertEquals(emptyList<Pair<String, String>>(), answers("Enter AID to delete (6 hex characters): "))
    }

    @Test
    fun busyCommandsAreNotTakenForQuestions() {
        assertNull(answers("[=] Press <Enter> to exit\r\n", "hf 14a reader"))
        assertNull(answers("[=] Press pm3 button or <Enter> to abort simulation\r\n", "hf 14a sim -t 1"))
        assertNull(answers("Press <Enter> or the pm3 button to stop\r\n", "script run hf_14a_simapdu"))
        // Enter here would end the search, so it is not offered as an answer
        assertNull(answers("[=] Abort...... press Enter\r\n", "hf mfu ulcg"))
        // progress redrawn with CR
        assertNull(answers("[?] Reading:\r[=] 23800 mV / 23 V   \r", "script run x"))
        assertNull(answers("[=] Testing known keys:", "hf mf chk"))
        assertNull(answers("[=] Arrow keys: up/down = FC+/-\r\nFC: 1  CN: 2 ", "hf iclass tagsim --fc 1 --cn 2"))
        assertNull(answers("", "script run x"))
    }

    @Test
    fun stopKnowsWhichScriptsReadLines() {
        val share = launcher.shareDir
        fun reads(command: String) = InputPrompts.readsTypedLines(command, launcher.userDir, share)
        assertTrue(reads("script run lf_hid_bulkclone -x 1"))
        assertTrue(reads("scr r lf_t55xx_fix.lua"))
        assertTrue(reads("script run paxton_net"))
        // its question takes Enter as "yes, program the next card"
        assertTrue(reads("script run lf_em4100_bulk"))
        // these are stopped with Enter, as their own text says
        assertFalse(reads("script run hf_mf_keycheck"))
        assertFalse(reads("script run hf_14a_simapdu"))
        assertFalse(reads("script run nothing_here"))
        assertFalse(reads("hf 14a sim -t 1"))
    }

    private fun script(name: String, text: String) {
        File(launcher.userDir, "luascripts").mkdirs()
        File(launcher.userDir, "luascripts/$name.lua").writeText(text)
    }

    /** A command on its own thread, with its output as it arrives. */
    private inner class Running(command: String) {
        private val text = StringBuffer()
        @Volatile var status: Int? = null
        private val worker = thread { status = engine.execute(command) { text.append(it) }.status }
        val output: String get() = AnsiParser.stripAnsi(text.toString())

        fun await(marker: String): Running {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (marker !in output) {
                assertTrue("never printed '$marker':\n$output", System.nanoTime() < deadline && worker.isAlive)
                Thread.sleep(10)
            }
            return this
        }

        fun finish(): String {
            worker.join(TimeUnit.SECONDS.toMillis(30))
            assertFalse("did not finish:\n$output", worker.isAlive)
            return output
        }
    }

    @Test
    fun aScriptsQuestionIsAnsweredWithAButton() {
        script("ask", "local utils = require('utils')\nif utils.confirm('Write the card') then print('writing') else print('left alone') end\n")
        val running = Running("script run ask").await("[y/n] ?")
        val prompt = engine.inputPrompt
        assertNotNull(prompt)
        assertTrue(engine.takesText)
        assertTrue(engine.enterAnswers)
        assertTrue(engine.sendInput(prompt!!.answers.single { it.label == "No" }.send))
        assertTrue(running.finish(), "left alone" in running.output)
        assertEquals(0, running.status)
        assertNull(engine.inputPrompt)
        assertFalse(engine.takesText)
    }

    @Test
    fun stopNeverAnswersAQuestion() {
        script("bulk", "print('Press enter to program card 1')\nio.read()\nprint('programmed')\n")
        val running = Running("script run bulk").await("Press enter")
        engine.cancel()
        assertFalse(running.finish(), "programmed" in running.output)
        assertTrue("The client is ended instead", exits.isNotEmpty())
        assertTrue(engine.execute("wiegand list").output.contains("H10301"))
    }

    @Test
    fun stopNeverAnswersAQuestionWordedItsOwnWay() {
        script("own", "print('Put the card down, then carry on')\nio.read()\nprint('programmed')\n")
        val running = Running("script run own").await("carry on")
        assertNull("The text alone does not say it asks", engine.inputPrompt)
        assertTrue(engine.enterAnswers)
        engine.cancel()
        assertFalse(running.finish(), "programmed" in running.output)
        assertTrue(exits.isNotEmpty())
    }

    @Test
    fun stopAfterAnAnswerNeverQueuesAnEnter() {
        script(
            "cards",
            "for i = 1, 3 do\n  print('Press enter to program card ' .. i)\n  io.read()\n" +
                "  core.console('msleep -t 700')\n  print('programmed ' .. i)\nend\n"
        )
        val running = Running("script run cards").await("program card 1")
        assertTrue(engine.sendInput(""))
        // the next card is being written, no question shows: an Enter now would answer the next one
        Thread.sleep(100)
        engine.cancel()
        assertFalse(running.finish(), "program card 2" in running.output)
        assertTrue(exits.isNotEmpty())
    }

    @Test
    fun stopPressesEnterWhileAScriptIsOnlyHalfwayThroughALine() {
        // Lua's print writes its text before its end of line; here the line stays open
        script(
            "dots",
            "io.write('working') io.flush()\nwhile not core.kbd_enter_pressed() do\n  io.write('.') io.flush()\n" +
                "  local t = os.clock() while os.clock() - t < 0.02 do end\nend\nprint('stopped')\n"
        )
        val running = Running("script run dots").await("working...")
        engine.cancel()
        assertTrue(running.finish(), "stopped" in running.output)
        assertTrue("The client must not have been restarted", exits.isEmpty())
        assertCleanNext()
    }

    @Test
    fun stopEndsTheClientOnceAScriptRestsOnAnOpenLine() {
        // a read the source check does not see
        script("quiet", "local read = io.read\nio.write('Card in place ') io.flush()\nread()\nprint('programmed')\n")
        val running = Running("script run quiet").await("Card in place")
        Thread.sleep(3 * InputPrompts.SETTLE_MS)
        engine.cancel()
        assertFalse(running.finish(), "programmed" in running.output)
        assertTrue(exits.isNotEmpty())
    }

    private fun assertCleanNext() {
        val next = engine.execute("wiegand list")
        assertEquals(0, next.status)
        assertTrue(next.output.contains("H10301"))
        assertFalse(next.output.contains("pm3app-input"))
    }

    @Test
    fun unreadInputRunsAfterwardsAndStaysOutOfTheNextCommand() {
        script("wait", "print('working')\ncore.console('msleep -t 1200')\nprint('done')\n")
        val running = Running("script run wait").await("working")
        // nothing reads this, so the client runs it as a command once the script has ended
        assertTrue(engine.sendInput("rem typed while waiting"))
        val output = running.finish()
        assertEquals("The script's own status:\n$output", 0, running.status)
        assertTrue("What was typed ran after the script:\n$output",
            output.indexOf("remark: typed while waiting") > output.indexOf("done"))
        assertFalse(output, "pm3app-input" in output)
        assertCleanNext()
    }

    @Test
    fun aTypedCommandThatReadsEnterIsStoppedByStop() {
        script("loop", "print('looping')\nwhile not core.kbd_enter_pressed() do end\nprint('loop ended')\n")
        script("wait", "print('working')\ncore.console('msleep -t 1200')\nprint('done')\n")
        val running = Running("script run wait").await("working")
        assertTrue(engine.sendInput("script run loop"))
        running.await("looping")
        Thread.sleep(800)
        assertEquals("Still running what was typed", null, running.status)
        engine.cancel()
        val output = running.finish()
        assertTrue(output, "loop ended" in output)
        assertEquals(output, 0, running.status)
        assertFalse(output, "pm3app-input" in output)
        assertTrue("The client must not have been restarted", exits.isEmpty())
        assertCleanNext()
    }

    @Test
    fun aTypedCommandThatAsksCanBeAnswered() {
        script("ask", "local utils = require('utils')\nif utils.confirm('Sure') then print('said yes') else print('said no') end\n")
        script("wait", "print('working')\ncore.console('msleep -t 1200')\nprint('done')\n")
        val running = Running("script run wait").await("working")
        assertTrue(engine.sendInput("script run ask"))
        running.await("[y/n] ?")
        Thread.sleep(800)
        assertTrue("The question is still open", "said" !in running.output)
        assertNotNull(engine.inputPrompt)
        assertTrue(engine.sendInput("y"))
        val output = running.finish()
        assertTrue(output, "said yes" in output)
        assertFalse(output, "pm3app-input" in output)
        assertCleanNext()
    }

    @Test
    fun aClientCommandThatAsksNothingTakesOnlyEnter() {
        val running = Running("msleep -t 1500;rem never").await("")
        Thread.sleep(300)
        assertFalse(engine.takesText)
        assertFalse(engine.sendInput("hw version"))
        assertFalse(engine.sendKey(Pm3Key.UP))
        assertFalse(engine.sendKey(Pm3Key.ESCAPE))
        assertTrue(engine.sendKey(Pm3Key.ENTER))
        running.finish()
        assertCleanNext()
    }
}
