package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.Pm3Client
import dev.proxmark.pocket.nativebridge.Pm3Engine
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.transport.NetworkEndpoint
import dev.proxmark.pocket.transport.NetworkProtocol
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Things a user can do in quick succession, after which the app must still be usable. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StuckControllerTest {
    private lateinit var root: File
    private lateinit var real: ProcessPm3Engine
    private lateinit var engine: SlowListenEngine
    private lateinit var session: Pm3SessionManager
    private lateinit var controller: SessionController

    /** Holds [listen] back before it reaches the client, as a busy phone can. */
    private class SlowListenEngine(private val real: ProcessPm3Engine) : Pm3Engine by real {
        @Volatile var hold: CountDownLatch? = null
        val entered = CountDownLatch(1)
        @Volatile var closedWhileHeld = false

        override fun listen(port: String, onChunk: (String) -> Unit): Pm3Result {
            hold?.let {
                entered.countDown()
                check(it.await(60, TimeUnit.SECONDS))
            }
            return real.listen(port, onChunk)
        }

        override fun close() {
            real.close()
            if (entered.count == 0L) closedWhileHeld = true
        }
    }

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pm3-stuck-").toFile()
        val launcher = HostPm3Launcher(root)
        real = ProcessPm3Engine(launcher)
        engine = SlowListenEngine(real)
        val context = RuntimeEnvironment.getApplication()
        session = Pm3SessionManager(
            context = context,
            nativeEngine = engine,
            resourceExtractor = { launcher.homeDir.apply { mkdirs() } }
        )
        controller = SessionController(context, session)
        awaitOnMain("the client to start") { controller.resourcesReady }
    }

    @After
    fun tearDown() {
        engine.hold?.countDown()
        controller.shutdown()
        real.kill()
        root.deleteRecursively()
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private fun endpoint(link: FakeLink) = NetworkEndpoint(NetworkProtocol.TCP, "127.0.0.1", link.port)

    private fun assertStillConnects(after: String) {
        FakeLink("tcp").use { link ->
            controller.connectNetwork(endpoint(link))
            awaitOnMain("a connection after $after", 45_000) { controller.connected && !controller.busy }
            controller.disconnect()
        }
    }

    @Test
    fun aListenCancelledBeforeItReachedTheClientDoesNotBlockTheNextConnect() {
        val gate = CountDownLatch(1)
        engine.hold = gate
        controller.listenForReader(freePort())
        awaitOnMain("the listen to start") { engine.entered.count == 0L }

        controller.cancelListen()
        // the disconnect has asked the client to close, and waits for the link
        awaitOnMain("the close") { engine.closedWhileHeld }
        engine.hold = null
        gate.countDown()

        assertStillConnects("a cancelled listen")
    }

    @Test
    fun aCommandStillWaitingItsTurnIsNotSentAfterADisconnect() {
        val running = thread { runBlocking { session.execute("msleep -t 1500") {} } }
        awaitOnMain("the first command") { real.client.isBusy }
        var queued: Pm3Result? = null
        val second = thread { queued = runBlocking { session.execute("rem queued") {} } }
        // both are inside the client now, one of them waiting
        Thread.sleep(300)

        session.abortBridgeNonBlocking()
        running.join(20_000)
        second.join(20_000)

        assertEquals(Pm3Client.ABORTED, queued?.status)
    }

    @Test
    fun randomActionsNeverLeaveTheAppBusyOrUnableToConnect() {
        val seeds = System.getProperty("pm3.chaos.seeds")?.split(",")?.map { it.toLong() } ?: listOf(1L, 2L, 3L)
        for (seed in seeds) {
            val random = Random(seed)
            val log = mutableListOf<String>()
            var link = FakeLink("tcp")
            try {
                repeat(40) {
                    val (name, action) = when (random.nextInt(16)) {
                        0, 1 -> "connect" to { controller.connectNetwork(endpoint(link)) }
                        2 -> "connect to nothing" to { controller.connectTcp("127.0.0.1", freePort()) }
                        3 -> "listen" to { controller.listenForReader(freePort()) }
                        4 -> "cancel listen" to { controller.cancelListen() }
                        5 -> "disconnect" to { controller.disconnect() }
                        6 -> "stop" to { controller.cancel() }
                        7 -> "force reset" to { controller.forceReset() }
                        8 -> "hw version" to { run("hw version") }
                        9 -> "sleep" to { run("msleep -t 400; hw ping") }
                        10 -> "hw connect" to { run("hw connect -p tcp:127.0.0.1:${link.port}") }
                        11 -> "hw disconnect" to { run("hw disconnect") }
                        12 -> "demo" to { controller.startDemo() }
                        13 -> "preferences" to { controller.loadClientPreferences(); Unit }
                        14 -> "restart client" to { controller.restartClient() }
                        else -> "reader gone" to {
                            link.close()
                            link = FakeLink("tcp")
                        }
                    }
                    val pause = if (random.nextBoolean()) 0L else random.nextLong(1, 250)
                    log += "$name +${pause}ms"
                    action()
                    val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(pause)
                    awaitOnMain("a pause") { System.nanoTime() >= until }
                }
                controller.disconnect()
                awaitOnMain("busy to clear", 45_000) { !controller.busy && !controller.preferencesBusy }
                assertStillConnects("the actions")
                awaitOnMain("busy to clear again", 45_000) { !controller.busy }
            } catch (e: Throwable) {
                throw AssertionError("seed $seed: ${e.message}\n${log.joinToString("\n")}", e)
            } finally {
                link.close()
            }
        }
    }

    // as the model does it, only while nothing else runs
    private fun run(command: String) {
        if (!controller.busy) controller.executeCommand(command)
    }
}
