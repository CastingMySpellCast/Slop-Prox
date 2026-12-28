package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.transport.NetworkEndpoint
import dev.proxmark.pocket.transport.NetworkProtocol
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The controller's network links, against the real client and a test reader. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ControllerConnectionTest {
    private lateinit var root: File
    private lateinit var engine: ProcessPm3Engine
    private lateinit var controller: SessionController

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pm3-connection-").toFile()
        val launcher = HostPm3Launcher(root)
        engine = ProcessPm3Engine(launcher)
        val context = RuntimeEnvironment.getApplication()
        val session = Pm3SessionManager(
            context = context,
            nativeEngine = engine,
            resourceExtractor = { launcher.homeDir.apply { mkdirs() } }
        )
        controller = SessionController(context, session)
        awaitOnMain("the client to start") { controller.resourcesReady }
    }

    @After
    fun tearDown() {
        controller.shutdown()
        engine.kill()
        root.deleteRecursively()
    }

    @Test
    fun givingUpOnAConnectReportsNothingLater() {
        FakeLink("tcp", "--silent").use { link ->
            controller.connectNetwork(NetworkEndpoint(NetworkProtocol.TCP, "127.0.0.1", link.port))
            awaitOnMain("the client to ask the reader") { "cmd 0x0109" in link.requests }
            controller.cancel()
            assertFalse(controller.connecting)
            // the attempt goes on failing in the background, then the client is offline again
            awaitOnMain("the client to give up") { !engine.isBusy && !engine.isConnected() }
            // its failure comes back to the main thread a moment later
            val settled = System.nanoTime() + 2_000_000_000
            awaitOnMain("late failures") { System.nanoTime() > settled }
            assertNull(controller.error)
            assertFalse(controller.connected)
        }
    }
}
