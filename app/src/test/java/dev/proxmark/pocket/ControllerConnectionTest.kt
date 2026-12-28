package dev.proxmark.pocket

import android.hardware.usb.UsbDevice
import android.net.ConnectivityManager
import android.os.Looper
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.transport.NetworkEndpoint
import dev.proxmark.pocket.transport.NetworkProtocol
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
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
import org.robolectric.shadow.api.Shadow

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

    private fun endpoint(link: FakeLink) = NetworkEndpoint(NetworkProtocol.TCP, "127.0.0.1", link.port)

    // connected, and past the version probe that follows
    private fun connectTo(link: FakeLink) {
        controller.connectNetwork(endpoint(link))
        awaitOnMain("the connection") { controller.connected && !controller.busy }
        awaitOnMain("the version probe") { "cmd 0x0107" in link.requests && !engine.isBusy }
    }

    @Test
    fun aReaderThatClosesTheConnectionEndsTheSession() {
        val link = FakeLink("tcp")
        connectTo(link)
        link.close()
        awaitOnMain("the loss to be noticed") { !controller.connected }
        assertTrue(controller.error.orEmpty(), "connection closed" in controller.error.orEmpty())
    }

    @Test
    fun aTypedConnectToAnotherReaderForgetsTheOldOne() {
        FakeLink("tcp").use { first ->
            FakeLink("tcp").use { second ->
                connectTo(first)
                // as left by a USB or Bluetooth connection
                controller.activeUsbDevice = Shadow.newInstanceOf(UsbDevice::class.java)
                controller.peer = Peer("PM3 RDV4", "00:11:22:33:44:55")
                controller.executeCommand("hw connect -p tcp:127.0.0.1:${second.port}")
                awaitOnMain("the move") { controller.networkEndpoint?.port == second.port && !controller.busy }
                assertNull(controller.activeUsbDevice)
                assertNull(controller.peer)
                assertTrue(controller.hardwareConnected)
            }
        }
    }

    @Test
    fun aConnectInTheMiddleOfAChainIsStillNoticed() {
        FakeLink("tcp").use { first ->
            FakeLink("tcp").use { second ->
                connectTo(first)
                controller.executeCommand("hw connect -p tcp:127.0.0.1:${second.port}; hw version")
                awaitOnMain("the move") { controller.networkEndpoint?.port == second.port && !controller.busy }
            }
        }
    }

    @Test
    fun aLostNetworkIsNoticedEvenWhenTheReaderJustStopsAnswering() {
        FakeLink("tcp").use { link ->
            connectTo(link)
            link.goSilent()
            val manager = RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java)
            val watching = shadowOf(manager).networkCallbacks
            assertEquals(1, watching.size)
            watching.first().onLost(manager.activeNetwork!!)
            awaitOnMain("the reader to be given up") { !controller.connected }
            assertTrue(controller.output, "stopped answering" in controller.output)
            assertNotNull(controller.error)
            // nothing is left watching
            assertEquals(0, shadowOf(manager).networkCallbacks.size)
        }
    }

    @Test
    fun aNetworkLostWhileAScreenHoldsTheReaderIsCheckedOnceItIsFree() {
        FakeLink("tcp").use { link ->
            connectTo(link)
            val release = CompletableDeferred<Unit>()
            controller.scope.launch { controller.holdReader("hf emrtd dump", {}) { release.await() } }
            awaitOnMain("the screen to take the reader") { controller.busy }
            link.goSilent()
            val manager = RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java)
            shadowOf(manager).networkCallbacks.first().onLost(manager.activeNetwork!!)
            shadowOf(Looper.getMainLooper()).idle()
            // the client is not asked anything while it is in use
            assertTrue(controller.connected)
            release.complete(Unit)
            awaitOnMain("the reader to be given up") { !controller.connected }
            assertTrue(controller.output, "stopped answering" in controller.output)
        }
    }

    // a simulation or sniff carries on in the reader, and anything sent to it ends that
    @Test
    fun anIdleReaderIsSentNothing() {
        FakeLink("tcp").use { link ->
            connectTo(link)
            controller.executeCommand("hf mf sim --1k -u 01020304")
            awaitOnMain("the simulation to start") { "cmd 0x0610" in link.requests && !controller.busy }
            val sent = link.requests
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MINUTES)
            // whatever was due is sent from other threads, which need real time to do it
            val settled = System.nanoTime() + 3_000_000_000
            awaitOnMain("anything sent meanwhile") { System.nanoTime() > settled }
            assertEquals(sent, link.requests)
            assertTrue(controller.connected)
        }
    }

    @Test
    fun theReasonForAFailedConnectSurvivesTheLinkClosing() {
        FakeLink("tcp", "--silent").use { link ->
            controller.connectNetwork(endpoint(link))
            awaitOnMain("the client to ask the reader") { "cmd 0x0109" in link.requests }
            // what a Bluetooth or USB link reports when it closes under the handshake
            controller.lostConnection()
            awaitOnMain("the attempt to fail") { !controller.connecting }
            val error = controller.error.orEmpty()
            assertTrue(error, error.startsWith("The reader link closed while connecting."))
            assertTrue(error, "Could not connect to 127.0.0.1:${link.port}" in error)
        }
    }

    @Test
    fun udpWebSocketAndABoundLocalEndReachAReader() {
        for ((protocol, server) in listOf(
            NetworkProtocol.UDP to "udp", NetworkProtocol.WEBSOCKET to "ws", NetworkProtocol.TCP to "tcp"
        )) {
            FakeLink(server).use { link ->
                val bind = if (protocol == NetworkProtocol.TCP) "127.0.0.1" else ""
                val path = if (protocol == NetworkProtocol.WEBSOCKET) "/reader" else ""
                val endpoint = NetworkEndpoint.parse(protocol, "127.0.0.1", link.port.toString(), path, bind)
                val opened = engine.open(endpoint.portSpec)
                assertTrue("${endpoint.portSpec}: ${opened.output}", opened.ok)
                val ping = engine.execute("hw ping")
                assertEquals(ping.output, 0, ping.status)
                if (protocol == NetworkProtocol.WEBSOCKET) {
                    assertTrue(link.requests, "GET /reader HTTP/1.1" in link.requests)
                }
                engine.close()
            }
        }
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
