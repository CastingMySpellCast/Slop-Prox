package dev.proxmark.pocket.commands

import androidx.test.core.app.ApplicationProvider
import dev.proxmark.pocket.FakeReader
import dev.proxmark.pocket.HostPm3Launcher
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the browser reads from a running client: availability, category names and help. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CommandBrowserStateTest {
    @Test fun theClientSaysWhatTheReaderHasAndWhatEachCommandTakes() = runBlocking {
        val root = Files.createTempDirectory("pm3-browser-").toFile()
        val launcher = HostPm3Launcher(root)
        launcher.prepare()
        val session = Pm3SessionManager(
            ApplicationProvider.getApplicationContext(),
            nativeEngine = ProcessPm3Engine(launcher),
            resourceExtractor = { launcher.homeDir.apply { mkdirs() } }
        )
        val reader = FakeReader()
        val state = CommandBrowserState()
        try {
            state.load(session)
            assertTrue(state.catalog!!.commands.size > 1000)

            // the client lists its commands without a reader too
            state.refreshDevice(session, connected = false, pm5 = false, demo = false)
            assertEquals(Availability.NEEDS_READER, state.availability("hf mf rdbl", connected = false))
            assertEquals(Availability.AVAILABLE, state.availability("trace list", connected = false))
            assertTrue(state.catalog!!.node("hf mfdes")!!.title.contains("Desfire"))

            session.openTcp("127.0.0.1", reader.port) {}
            state.refreshDevice(session, connected = true, pm5 = false, demo = false)
            assertEquals(Availability.AVAILABLE, state.availability("hf mf rdbl", connected = true))
            assertEquals(Availability.UNSUPPORTED, state.availability("pm5 qc", connected = true))
            assertNotNull(state.catalog!!.commands["hf mf gdmload"])

            state.loadHelp(session, "hf mf csetuid", demo = false)
            assertTrue(state.helpLoaded("hf mf csetuid"))
            val form = CommandFormParser.parse(state.doc("hf mf csetuid")!!)
            assertEquals(emptyList<String>(), form.problems)
            state.setValue(form, "-u", listOf("01020304"))
            assertEquals("hf mf csetuid -u 01020304", state.line(form).line)
            assertTrue(state.notes("hf mf csetuid").any { it.runnable })

            // neither takes -h: asking would end the client
            state.loadHelp(session, "quit", demo = false)
            state.loadHelp(session, "exit", demo = false)
            assertFalse(state.helpLoaded("quit"))
            assertTrue(session.execute("hw ping") {}.ok)
        } finally {
            session.killClient()
            reader.close()
            root.deleteRecursively()
        }
    }
}
