package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.FirmwareMismatch
import dev.proxmark.pocket.nativebridge.Pm3Engine
import dev.proxmark.pocket.nativebridge.Pm3FlashRequest
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.transport.NetworkEndpoint
import dev.proxmark.pocket.transport.NetworkProtocol
import dev.proxmark.pocket.transport.TransportKind
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The warning for firmware that does not match the client, against the real client. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ControllerFirmwareTest {
    private lateinit var root: File
    private lateinit var engine: ProcessPm3Engine
    private lateinit var controller: SessionController
    @Volatile private var flashedPort: String? = null

    // records where a flash would go instead of running the flasher
    private inner class NoFlasher(real: ProcessPm3Engine) : Pm3Engine by real {
        override fun flash(request: Pm3FlashRequest, onChunk: (String) -> Unit): Pm3Result {
            flashedPort = request.port
            return Pm3Result(0, "")
        }
    }

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pm3-firmware-").toFile()
        val launcher = HostPm3Launcher(root)
        engine = ProcessPm3Engine(launcher)
        val context = RuntimeEnvironment.getApplication()
        val session = Pm3SessionManager(
            context = context,
            nativeEngine = NoFlasher(engine),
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

    private fun settled() = awaitOnMain("the reader") { !controller.busy && controller.activeCommandLabel == null }

    @Test
    fun theClientsTwoMessagesAreRecognised() {
        assertEquals(
            FirmwareMismatch.PROTOCOL,
            FirmwareMismatch.inspect(
                "[\u001B[31m!!\u001B[0m] \u001B[31mCapabilities structure version sent by Proxmark3 is not " +
                    "the one expected by this client! (v9 != v14)\u001B[0m\n"
            )
        )
        assertEquals(
            FirmwareMismatch.SOURCE,
            FirmwareMismatch.inspect(
                "[\u001B[33m!\u001B[0m]  --> \u001B[31mARM firmware does not match the source at the time " +
                    "the client was compiled\u001B[0m\n"
            )
        )
        assertNull(FirmwareMismatch.inspect("[+] Proxmark3 RFID instrument\n"))
    }

    @Test
    fun aRefusedReaderCanStillBeFlashedOverTheSameLink() {
        FakeLink("tcp", "--caps-version", "9").use { link ->
            controller.connectNetwork(endpoint(link))
            awaitOnMain("the connect attempt") { !controller.connecting }
            assertEquals(false, controller.connected)
            val warning = controller.firmwareWarning
            assertNotNull(controller.error, warning)
            assertEquals(FirmwareMismatch.PROTOCOL, warning!!.mismatch)
            assertEquals(TransportKind.WIFI_TCP, warning.transport)
            assertEquals(endpoint(link), warning.endpoint)
            assertTrue(warning.message, "Flash" in warning.message)
            assertTrue(controller.error.orEmpty(), "flash" in controller.error.orEmpty())
        }
        controller.dismissFirmwareWarning()
        assertNull(controller.firmwareWarning)
    }

    @Test
    fun theWarningFlashesTheReaderItIsAbout() {
        FakeLink("tcp", "--caps-version", "9").use { link ->
            controller.connectNetwork(endpoint(link))
            awaitOnMain("the connect attempt") { !controller.connecting }
            val warning = controller.firmwareWarning
            assertNotNull(warning)
            for (over in listOf(warning, null)) {
                flashedPort = null
                controller.flashFirmware(
                    imagePaths = listOf(File(root, "fullimage.elf").path),
                    unlockBootloader = false,
                    force = false,
                    tcpHost = "10.9.9.9",
                    tcpPort = 1,
                    over = over
                )
                awaitOnMain("the flash") { !controller.flashing }
                assertEquals(endpoint(link).portSpec, flashedPort)
                if (over == null) break
                // flashing settled the mismatch
                assertNull(controller.firmwareWarning)
                controller.connectNetwork(endpoint(link))
                awaitOnMain("the second attempt") { !controller.connecting }
            }
        }
    }

    @Test
    fun olderSourcesAreReportedAfterConnecting() {
        FakeLink("tcp", "--arm-source", "000000000").use { link ->
            controller.connectNetwork(endpoint(link))
            awaitOnMain("the version probe") { controller.firmwareWarning != null }
            assertTrue(controller.connected)
            assertEquals(FirmwareMismatch.SOURCE, controller.firmwareWarning?.mismatch)
            assertEquals(endpoint(link), controller.firmwareWarning?.endpoint)
            settled()
            controller.disconnect()
            assertNull(controller.firmwareWarning)
        }
    }

    @Test
    fun matchingFirmwareRaisesNothingAndATypedConnectIsChecked() {
        FakeLink("tcp").use { good ->
            controller.connectNetwork(endpoint(good))
            settled()
            controller.executeCommand("hw version")
            settled()
            assertNull(controller.firmwareWarning)
        }
        awaitOnMain("the first reader to be gone") { !controller.connected }
        FakeLink("tcp", "--caps-version", "9").use { other ->
            controller.executeCommand("hw connect -p tcp:127.0.0.1:${other.port}")
            settled()
            assertEquals(FirmwareMismatch.PROTOCOL, controller.firmwareWarning?.mismatch)
            assertEquals(endpoint(other), controller.firmwareWarning?.endpoint)
        }
    }
}
