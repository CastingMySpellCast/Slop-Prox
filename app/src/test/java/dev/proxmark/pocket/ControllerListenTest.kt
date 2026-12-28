package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.Pm3Engine
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.transport.LocalAddressKind
import dev.proxmark.pocket.transport.LocalAddresses
import dev.proxmark.pocket.transport.TransportKind
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
import org.robolectric.annotation.Config

/** Listen mode: the reader connects to the phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ControllerListenTest {
    private lateinit var root: File
    private lateinit var real: ProcessPm3Engine
    private lateinit var engine: WaitingEngine
    private lateinit var controller: SessionController
    private var saved: List<Any>? = null

    /**
     * The unpatched client has no `hw connect --wait`, so the wait is played
     * here: [arrive] stands for a reader that connects, and is then reached
     * through the real client.
     */
    private class WaitingEngine(private val real: ProcessPm3Engine) : Pm3Engine by real {
        @Volatile var waiting: String? = null
        @Volatile private var gate = CountDownLatch(1)
        @Volatile private var reader: Int? = null
        val kills = AtomicInteger()

        override fun listen(port: String, onChunk: (String) -> Unit): Pm3Result {
            gate = CountDownLatch(1)
            reader = null
            waiting = port
            check(gate.await(60, TimeUnit.SECONDS))
            waiting = null
            val from = reader ?: return Pm3Result(-1, "", "No reader connected.")
            return real.open("tcp:127.0.0.1:$from", onChunk)
        }

        fun arrive(port: Int) {
            reader = port
            gate.countDown()
        }

        override fun kill() {
            kills.incrementAndGet()
            gate.countDown()
            real.kill()
        }
    }

    /** Stands in for a client build with no `hw connect --wait` at all (ProcessPm3Engine.listen()'s own fallback). */
    private class NoWaitEngine(private val real: ProcessPm3Engine) : Pm3Engine by real {
        override fun listen(port: String, onChunk: (String) -> Unit): Pm3Result =
            Pm3Result(-1, "", "This version of the client cannot wait for a reader. Connect to the reader's address instead.")
    }

    private fun startController(wrap: (ProcessPm3Engine) -> Pm3Engine) {
        val launcher = HostPm3Launcher(root)
        real = ProcessPm3Engine(launcher)
        val context = RuntimeEnvironment.getApplication()
        val session = Pm3SessionManager(
            context = context,
            nativeEngine = wrap(real),
            resourceExtractor = { launcher.homeDir.apply { mkdirs() } }
        )
        controller = SessionController(context, session)
        controller.onLastConnectionSaved = { kind, label, address, port -> saved = listOf(kind, label, address, port) }
        awaitOnMain("the client to start") { controller.resourcesReady }
    }

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pm3-listen-").toFile()
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) {
            controller.shutdown()
            real.kill()
        }
        root.deleteRecursively()
    }

    private fun waitingController() {
        startController { WaitingEngine(it).also { wrapped -> engine = wrapped } }
    }

    @Test
    fun aReaderThatConnectsBecomesTheSession() {
        waitingController()
        FakeLink("tcp").use { link ->
            controller.listenForReader(18999)
            assertEquals(18999, controller.listening?.port)
            assertTrue(controller.connecting)
            awaitOnMain("the client to wait") { engine.waiting != null }
            assertEquals("tcp:0.0.0.0:18999", engine.waiting)

            engine.arrive(link.port)
            awaitOnMain("the reader") { controller.connected }
            assertNull(controller.listening)
            assertEquals("Reader on port 18999", controller.deviceName)
            assertEquals(TransportKind.WIFI_TCP, controller.transport)
            assertNull(controller.networkEndpoint)
            assertEquals(
                listOf(TransportKind.WIFI_TCP, "Listening on port 18999", "listen:18999", 18999),
                saved
            )
            val kills = engine.kills.get()
            controller.disconnect()
            // the client would look for the reader that left, so it is stopped
            assertTrue(engine.kills.get() > kills)
            assertFalse(controller.connected)
            awaitOnMain("the offline client") { real.execute("help").status == 0 }
        }
    }

    @Test
    fun theWaitCanBeGivenUp() {
        waitingController()
        controller.listenForReader()
        awaitOnMain("the client to wait") { engine.waiting != null }
        controller.cancel()
        assertNull(controller.listening)
        assertFalse(controller.connecting)
        awaitOnMain("the wait to end") { engine.waiting == null }
        awaitOnMain("the controller to settle") { !controller.busy }
        assertNull(controller.error)
        assertFalse(controller.connected)
    }

    @Test
    fun aClientWithoutTheWaitOptionSaysSo() {
        startController { NoWaitEngine(it) }
        controller.listenForReader()
        awaitOnMain("the attempt") { !controller.connecting }
        assertNull(controller.listening)
        assertTrue(controller.error.orEmpty(), "cannot wait for a reader" in controller.error.orEmpty())
        assertFalse(controller.connected)
    }

    @Test
    fun aPortThatCannotBeUsedIsRefused() {
        startController { it }
        controller.listenForReader(70_000)
        assertNull(controller.listening)
        assertNotNull(controller.error)
    }

    @Test
    fun addressesAReaderCanUseAreOfferedInOrder() {
        fun at(name: String, host: String) = name to InetAddress.getByName(host)
        val found = LocalAddresses.select(
            listOf(
                at("rmnet_data0", "10.20.30.40"),
                at("lo", "127.0.0.1"),
                at("wlan0", "fe80::1"),
                at("wlan0", "2001:db8::7"),
                at("wlan0", "192.168.1.23"),
                at("tun0", "10.8.0.2"),
                at("ap0", "192.168.43.1"),
                at("rndis0", "192.168.42.129"),
                at("wlan0", "169.254.3.4")
            )
        )
        assertEquals(
            listOf("192.168.1.23", "192.168.43.1", "192.168.42.129", "10.8.0.2", "10.20.30.40"),
            found.map { it.host }
        )
        assertEquals(LocalAddressKind.WIFI, found.first().kind)
        assertEquals("tcp:192.168.1.23:18888", found.first().portSpec(18888))
        assertEquals(LocalAddressKind.MOBILE, LocalAddressKind.of("v4-rmnet0"))
    }
}
