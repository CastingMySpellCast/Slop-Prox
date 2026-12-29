package dev.proxmark.pocket

import android.os.Looper
import dev.proxmark.pocket.firmware.ElfImage
import dev.proxmark.pocket.firmware.FirmwareDiagnosis
import dev.proxmark.pocket.firmware.FirmwarePlanner
import dev.proxmark.pocket.firmware.FirmwarePreferences
import dev.proxmark.pocket.firmware.FlashParts
import dev.proxmark.pocket.firmware.FirmwareStatus
import dev.proxmark.pocket.firmware.FirmwareTarget
import dev.proxmark.pocket.firmware.FlashJob
import dev.proxmark.pocket.firmware.FlashOptions
import dev.proxmark.pocket.firmware.FlashSource
import dev.proxmark.pocket.firmware.NextStep
import dev.proxmark.pocket.firmware.StagedImage
import dev.proxmark.pocket.nativebridge.FIRMWARE_MISMATCH
import dev.proxmark.pocket.nativebridge.Pm3Engine
import dev.proxmark.pocket.nativebridge.Pm3FlashRequest
import dev.proxmark.pocket.nativebridge.Pm3OneShot
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.Pm3Result
import android.hardware.usb.UsbManager
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.transport.TransportKind
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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

/** The controller's flash and backup runs, with a scripted client. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionFirmwareTest {
    private val context = RuntimeEnvironment.getApplication()
    private val client = ScriptedClient()
    private lateinit var controller: SessionController

    @Before
    fun setUp() {
        val session = Pm3SessionManager(
            context,
            nativeEngine = client,
            resourceExtractor = { Pm3Resources.homeDir(it).apply { mkdirs() } }
        )
        controller = SessionController(context, session)
        await("start up") { controller.resourcesReady && !controller.busy }
    }

    private val network = FirmwareTarget.Tcp("10.0.0.5", 4321)
    private val image get() = StagedImage(File(context.cacheDir, "my.elf"), ElfImage(ElfImage.Chip.AT91, false))

    private fun finished(): FirmwareStatus.Outcome {
        await("the job to finish") { controller.firmware.outcome != null && !controller.flashing }
        return controller.firmware.outcome!!
    }

    @Test
    fun flashesTheConfirmedJobAndOffersToConnect() {
        val job = FlashJob(
            FlashSource.Files(listOf(image)),
            FlashOptions(unlockBootloader = true, force = true, skipFpga = true),
            network
        )
        controller.flashFirmware(job)
        val outcome = finished()
        assertTrue(outcome.message, outcome.ok)
        assertEquals(listOf(NextStep.CONNECT), outcome.next)
        assertEquals(job, controller.firmware.job)
        val request = client.flashes.single()
        assertEquals("tcp:10.0.0.5:4321", request.port)
        assertEquals(listOf(image.file.absolutePath), request.images)
        assertTrue(request.unlockBootloader && request.force && request.skipFpga && !request.skipBwm)
    }

    @Test
    fun aFailureSaysWhyAndWhatIsNext() {
        client.output = "[!!] Attempted to write bootloader but bootloader writes are not enabled\n" +
            "[!] The flashing procedure failed, follow the suggested steps!\n[!!] Aborted on error\n"
        client.status = 1
        controller.flashFirmware(FlashJob(FlashSource.Files(listOf(image)), target = network))
        val outcome = finished()
        assertTrue(!outcome.ok && outcome.message.contains("Allow bootrom writes"))
        assertEquals(listOf(NextStep.UNLOCK_BOOTLOADER), outcome.next)
        assertNotNull(controller.firmware.job?.after(NextStep.UNLOCK_BOOTLOADER))
    }

    @Test
    fun aBuildWithoutTheFirmwareSaysSoAndKeepsThePlatform() {
        // CI bundles firmware and a local build may not, so ask for a board no build has
        controller.flashFirmware(FlashJob(FlashSource.Bundled("no-such-board"), target = network))
        val outcome = finished()
        assertTrue(outcome.message, outcome.message.startsWith("This build has no "))
        assertEquals("no-such-board", FirmwarePreferences.lastPlatform(context))
        assertTrue(client.flashes.isEmpty())
    }

    @Test
    fun stoppingAtTheQuestionWritesNothing() {
        client.asksFirst = true
        controller.flashFirmware(FlashJob(FlashSource.Files(listOf(image)), target = network))
        await("the question") { controller.firmware.waitingForEnter }
        controller.cancel()
        val outcome = finished()
        assertTrue(outcome.message, outcome.message.startsWith("Stopped before anything was written."))
        // the same images again, never the bundled full image in their place
        assertEquals(listOf(NextStep.RETRY), outcome.next)
    }

    private fun connectAndLeave() {
        controller.connectTcp("10.0.0.5", 4321)
        await("the connect") { controller.hardwareConnected }
        controller.disconnect()
    }

    @Test
    fun automaticNeverGoesBackToANetworkReaderThatWasLeft() {
        connectAndLeave()
        controller.runOneShot(Pm3OneShot.RebootToBootloader, FirmwareTarget.Current, "", 0)
        val outcome = finished()
        assertFalse(outcome.message, outcome.ok)
        assertTrue(client.ports.isEmpty())
    }

    @Test
    fun aFailedNetworkJobCanBeTriedAgainAndNoOtherJobGoesThere() {
        controller.connectTcp("10.0.0.5", 4321)
        await("the connect") { controller.hardwareConnected }
        client.status = 1
        val backup = Pm3OneShot.DumpMemory(File(context.cacheDir, "b.bin").path, 0, 16)
        controller.runOneShot(backup, FirmwareTarget.Current, "", 0)
        assertFalse(finished().ok)
        client.status = 0
        await("the disconnect") { !controller.hardwareConnected }
        controller.runOneShot(Pm3OneShot.RebootToBootloader, FirmwareTarget.Current, "", 0)
        assertFalse(finished().ok)
        assertEquals(1, client.ports.size)
        controller.runOneShot(backup, FirmwareTarget.Current, "", 0)
        finished()
        assertEquals(listOf("tcp:10.0.0.5:4321", "tcp:10.0.0.5:4321"), client.ports.toList())
    }

    @Test
    fun aBackupThatDisconnectsSaysSoAndOffersToConnect() {
        controller.connectTcp("10.0.0.5", 4321)
        await("the connect") { controller.hardwareConnected }
        val saved = File(context.cacheDir, "b.bin")
        client.output = "[+] Saved 16 bytes to binary file `${saved.path}`\n"
        controller.runOneShot(Pm3OneShot.DumpMemory(saved.path, 0, 16), FirmwareTarget.Current, "", 0)
        val outcome = finished()
        assertFalse(controller.hardwareConnected)
        assertTrue(outcome.message, "disconnected" in outcome.message)
        assertTrue(NextStep.CONNECT in outcome.next)
    }

    @Test
    fun aJobForAReaderThatCameBackFindsIt() {
        val manager = context.getSystemService(UsbManager::class.java)
        fun reader(id: Int) = usbDevice(id, 0x9AC4, 0x4B8F, interfaces = 2, productName = "proxmark3")
        // aimed at a reader that has since restarted and is a new device now
        val before = reader(1)
        shadowOf(manager).addOrUpdateUsbDevice(reader(7), true)
        controller.runOneShot(Pm3OneShot.RebootToBootloader, FirmwareTarget.Usb(before), "", 0)
        val outcome = finished()
        assertTrue(outcome.message, outcome.ok)
        assertEquals(1, client.ports.size)
    }

    @Test
    fun aHalfWrittenBootromStaysSaidUntilAFlashGoesThrough() {
        val manager = context.getSystemService(UsbManager::class.java)
        fun reader(id: Int) = usbDevice(id, 0x9AC4, 0x4B8F, interfaces = 2, productName = "proxmark3")
        val first = reader(1)
        shadowOf(manager).addOrUpdateUsbDevice(first, true)
        val job = FlashJob(FlashSource.Files(listOf(image)), FlashOptions(unlockBootloader = true), FirmwareTarget.Current)
        fun run(): FirmwareStatus.Outcome {
            controller.flashFirmware(job)
            return finished()
        }
        client.output = "[+]  0x00100000..0x001001ff [0x200 / 1 blocks]\n[!!] Error writing block 0 of 1\n"
        client.status = 1
        assertTrue(run().message.contains("Do not unplug"))

        // no reader found: still not a reason to pull the cable
        shadowOf(manager).removeUsbDevice(first)
        val gone = run()
        assertTrue(gone.message, "Do not unplug" in gone.message && "Plug the reader in" in gone.message)
        assertEquals(listOf(NextStep.RETRY), gone.next)

        // it is a new device to Android now, and one that says nothing
        shadowOf(manager).addOrUpdateUsbDevice(reader(2), true)
        client.output = "[!!] Could not get device info\n"
        val silent = run()
        assertTrue(silent.message, "Do not unplug" in silent.message && "Replug it" !in silent.message)

        client.output = "[+]  0x00100000..0x001001ff [0x200 / 1 blocks]\n[+] All done\n"
        client.status = 0
        val done = run()
        assertTrue(done.message, done.ok)
        // it may have been another reader, so the user is asked before the warning goes
        controller.answerBootromQuestion(true)
        client.output = "[!!] Could not get device info\n"
        client.status = 1
        assertFalse(run().message.contains("Do not unplug"))
    }

    @Test
    fun anUnfinishedBootromIsStillSaidAfterARestart() {
        client.output = "[+]  0x00100000..0x001001ff [0x200 / 1 blocks]\n[!!] Error writing block 0 of 1\n"
        client.status = 1
        controller.flashFirmware(FlashJob(FlashSource.Files(listOf(image)), target = network))
        finished()
        val restarted = SessionController(context, Pm3SessionManager(
            context, nativeEngine = client,
            resourceExtractor = { Pm3Resources.homeDir(it).apply { mkdirs() } }
        ))
        assertTrue(restarted.unfinishedBootrom && restarted.bootromAtRisk)
        client.status = 0
        restarted.connectTcp("10.0.0.5", 4321)
        await("the connect") { restarted.hardwareConnected }
        // it may be any reader that answered: only the repair or the user drops the warning
        assertTrue(restarted.bootromAtRisk)
        assertTrue(FirmwarePreferences.bootromAtRisk(context))
    }

    @Test
    fun aBootromOnlyFlashSaysTheFirmwareIsStillToBeWritten() {
        val bootrom = StagedImage(File(context.cacheDir, "bootrom.elf"), ElfImage(ElfImage.Chip.AT91, true))
        controller.flashFirmware(FlashJob(FlashSource.Files(listOf(bootrom)), FlashOptions(true), network))
        val outcome = finished()
        assertTrue(outcome.message, "firmware itself has not been" in outcome.message)
        assertEquals(NextStep.CHOOSE_IMAGE, outcome.next.first())
        val bundled = FlashJob(FlashSource.Bundled("rdv4", FlashParts.BOOTROM), FlashOptions(true), network, "rdv4")
        val full = bundled.after(NextStep.FLASH_FULLIMAGE)!!
        assertEquals(FlashSource.Bundled("rdv4", FlashParts.FULLIMAGE), full.source)
        assertFalse(full.options.unlockBootloader)
    }

    @Test
    fun aReaderThatDoesNotShowUpIsSaidToNeedItsButtonHeld() {
        controller.flashFirmware(FlashJob(FlashSource.Files(listOf(image))))
        val outcome = finished()
        assertTrue(outcome.message, "hold its button" in outcome.message)
    }

    private fun halfWritten() {
        client.output = "[+]  0x00100000..0x001001ff [0x200 / 1 blocks]\n[!!] Error writing block 0 of 1\n"
        client.status = 1
        controller.flashFirmware(FlashJob(FlashSource.Files(listOf(image)), target = network))
        finished()
        assertTrue(controller.bootromAtRisk)
    }

    @Test
    fun noLaterFailureSendsAHalfWrittenReaderToItsCableOrButton() {
        halfWritten()
        val cable = Regex("replug|unplug|button|plug (it|the reader) back", RegexOption.IGNORE_CASE)
        for (mark in listOf(
            "No reply from bootloader", "No ACK from bootloader", "Staying in the bootloader",
            "Could not get device info", "Could not find Proxmark3", "Reset not sent"
        )) {
            client.output = "[!!] $mark\n"
            controller.flashFirmware(FlashJob(FlashSource.Files(listOf(image)), target = network))
            val said = finished().message.substringAfter("The last try:")
            assertFalse("$mark: $said", cable.containsMatchIn(said))
        }
    }

    @Test
    fun aTypedConnectIsNotRunWhileTheBootromIsHalfWritten() {
        halfWritten()
        controller.executeCommand("hw con -p /dev/ttyACM0")
        assertEquals(FirmwarePlanner.BOOTROM_UNFINISHED_BLOCKER, controller.error)
    }

    private fun flashBootrom(output: String, status: Int = 0): FirmwareStatus.Outcome {
        client.output = "[+]  0x00100000..0x001001ff [0x200 / 1 blocks]\n$output"
        client.status = status
        controller.flashFirmware(FlashJob(FlashSource.Files(listOf(image)), target = network))
        return finished()
    }

    @Test
    fun aSecondFailedBootromWriteDoesNotRepeatTheWarning() {
        halfWritten()
        val again = flashBootrom("[!!] Error writing block 0 of 1\n", status = 1)
        assertTrue(again.message, "Do not unplug" in again.message)
        assertFalse(again.message, "The last try: Writing the bootrom failed" in again.message)
    }

    @Test
    fun anotherReadersBootromDoesNotClearTheWarningUnasked() {
        halfWritten()
        flashBootrom("[+] Verified 8192 bytes (CRC32)\n")
        assertTrue(controller.bootromAtRisk)
        assertEquals("", controller.bootromQuestion)
        // connecting stays off until it is answered, and says to answer rather than to repair
        controller.executeCommand("hw connect")
        assertTrue(controller.error.orEmpty(), "answer the question" in controller.error.orEmpty())
        controller.answerBootromQuestion(false)
        assertTrue(controller.bootromAtRisk)
        flashBootrom("[+] Verified 8192 bytes (CRC32)\n")
        controller.answerBootromQuestion(true)
        assertFalse(controller.bootromAtRisk)
    }

    @Test
    fun anUncheckedBootromIsNotCalledWritten() {
        val outcome = flashBootrom("[!] Not verified: this bootloader can't read its flash back, update it\n")
        assertTrue(outcome.message, "not checked" in outcome.message)
        assertNull(controller.bootromQuestion)
        halfWritten()
        flashBootrom("[!] Not verified: this bootloader can't read its flash back, update it\n")
        assertTrue(controller.bootromAtRisk)
        assertTrue(controller.bootromQuestion!!.contains("could not check"))
    }

    @Test
    fun aFailureAfterTheBootromWasCheckedKeepsItsOwnAdvice() {
        halfWritten()
        for (mark in listOf("Main firmware verified, but the FPGA check or update failed", "Reset not sent")) {
            val outcome = flashBootrom("[+] Verified 8192 bytes (CRC32)\n[!] $mark\n", 1)
            assertFalse(outcome.message, "Writing the bootrom failed" in outcome.message)
            // read back before the failure, so what to do about the rest is still said
            val remedy = FirmwareDiagnosis.explain(client.output)!!.remedy
            assertTrue(outcome.message, remedy in outcome.message)
            assertEquals("", controller.bootromQuestion)
        }
        controller.answerBootromQuestion(true)
        assertFalse(controller.bootromAtRisk)
    }

    @Test
    fun aRepairUsesTheClientThatWasWriting() {
        halfWritten()
        flashBootrom("[!!] Error writing block 0 of 1\n", 1)
        assertNull(client.flashes.last().platform)
        FirmwarePreferences.setBootromClient(context, true)
        flashBootrom("[!!] Error writing block 0 of 1\n", 1)
        assertEquals("icopyx", client.flashes.last().platform)
    }

    @Test
    fun aShortenedTypedConnectIsRefusedToo() {
        halfWritten()
        for (command in listOf("hw c", "hw co -p x")) {
            controller.error = null
            controller.executeCommand(command)
            assertEquals(command, FirmwarePlanner.BOOTROM_UNFINISHED_BLOCKER, controller.error)
        }
    }

    @Test
    fun theSameReaderQuestionOutlivesTheApp() {
        halfWritten()
        flashBootrom("[+] Verified 8192 bytes (CRC32)\n")
        fun restarted() = SessionController(context, Pm3SessionManager(
            context, nativeEngine = client,
            resourceExtractor = { Pm3Resources.homeDir(it).apply { mkdirs() } }
        ))
        assertEquals("", restarted().bootromQuestion)
        controller.answerBootromQuestion(false)
        assertNull(restarted().bootromQuestion)
    }

    @Test
    fun anIpv6ReaderIsBracketed() {
        controller.runOneShot(Pm3OneShot.RebootToBootloader, FirmwareTarget.Tcp("::1", 4321), "", 0)
        finished()
        assertEquals(listOf("tcp:[::1]:4321"), client.ports.toList())
    }

    @Test
    fun theDemoSaysHostToolsAreNotPartOfIt() {
        controller.startDemo()
        await("the demo") { !controller.busy }
        controller.runHostTool("mfkey32v2", emptyList())
        await("the tool") { !controller.busy }
        assertTrue(controller.output, "not part of the demo" in controller.output)
    }

    @Test
    fun aNewConnectionForgetsTheLastError() {
        client.connectError = "No answer."
        controller.connectTcp("10.0.0.5", 4321)
        await("the refusal") { controller.error != null && !controller.busy }
        client.connectError = null
        controller.connectTcp("10.0.0.5", 4321)
        await("the connect") { controller.hardwareConnected }
        assertNull(controller.error)
        assertNull(controller.connectError)
    }

    @Test
    fun stopWithNothingRunningKeepsTheReader() {
        controller.connectTcp("10.0.0.5", 4321)
        await("the connect") { controller.hardwareConnected && !controller.busy }
        controller.cancel()
        assertTrue(controller.hardwareConnected)
    }

    @Test
    fun aJobThatHadNoConnectionIsNotOneThatEnded() {
        controller.runOneShot(Pm3OneShot.RebootToBootloader, FirmwareTarget.Current, "", 0)
        finished()
        assertNotNull(controller.error)
        assertEquals(controller.error, controller.unlinkedError)
    }

    @Test
    fun aTypedHwVersionIsRemembered() {
        client.output = "unused"
        controller.executeCommand("hw version")
        await("the command") { !controller.busy }
        assertNotNull(controller.hwVersionText)
    }

    @Test
    fun aLinkDroppedUnderTheFlasherIsNotReportedAsLost() {
        client.asksFirst = true
        controller.activeDeviceLabel = "PM3"
        controller.flashFirmware(FlashJob(FlashSource.Files(listOf(image)), target = network))
        await("the question") { controller.firmware.waitingForEnter }
        controller.lostConnection()
        assertNull(controller.error)
        assertTrue(controller.output, "Wait for it to finish" !in controller.output)
        controller.cancel()
        finished()
    }

    @Test
    fun aStopBeforeTheClientRunsStillStopsAReboot() {
        val gate = CountDownLatch(1)
        client.closeGate = gate
        // leaves a disconnect for the run to wait out
        controller.disconnect()
        controller.runOneShot(Pm3OneShot.RebootToBootloader, network, "", 0)
        controller.cancel()
        gate.countDown()
        val outcome = finished()
        assertEquals("Stopped before it finished.", outcome.message)
        assertTrue(client.ports.isEmpty())
    }

    @Test
    fun leavingTheDemoBeforeItOpensDoesNotLeaveItRunning() {
        val gate = CountDownLatch(1)
        val session = Pm3SessionManager(
            context,
            nativeEngine = ScriptedClient(),
            resourceExtractor = {
                gate.await(20, TimeUnit.SECONDS)
                Pm3Resources.homeDir(it).apply { mkdirs() }
            }
        )
        val starting = SessionController(context, session)
        starting.startDemo()
        assertTrue(starting.demo)
        starting.disconnect()
        gate.countDown()
        await("start up") { starting.resourcesReady }
        // anything still queued has had its turn once this returns
        val settled = java.util.concurrent.atomic.AtomicBoolean()
        CoroutineScope(Dispatchers.Main).launch {
            starting.awaitPendingDisconnect()
            settled.set(true)
        }
        await("the disconnect") { settled.get() }
        assertFalse(session.isDemoActive)
    }

    @Test
    fun aBackupIsReportedWithItsFile() {
        val saved = File(Pm3Resources.pm3Dir(context), "firmware-backups/b.bin")
        client.output = "[+] Saved 4096 bytes to binary file `${saved.path}`\n[+] All done\n"
        controller.runOneShot(Pm3OneShot.DumpMemory(saved.path, 0, 4096), network, "", 0)
        val outcome = finished()
        assertEquals("Saved 4096 bytes to b.bin.", outcome.message)
        assertEquals(saved, outcome.file)
        assertEquals(listOf(NextStep.SHARE_BACKUP), outcome.next)
        assertTrue(saved.parentFile!!.isDirectory)
        // kept for "try again"
        assertEquals(Pm3OneShot.DumpMemory(saved.path, 0, 4096), controller.firmware.operation)

        controller.runOneShot(Pm3OneShot.RebootToBootloader, network, "", 0)
        assertEquals(listOf(NextStep.FLASH), finished().next)
        assertEquals("tcp:10.0.0.5:4321", client.ports.last())
    }

    @Test
    fun aReaderWithOtherFirmwareCanStillBeFlashedWhereItWasTried() {
        client.connectError = "$FIRMWARE_MISMATCH Flash it."
        controller.connectTcp("10.0.0.5", 4321)
        await("the refusal") { controller.error != null && !controller.busy }
        assertTrue(controller.error!!, FirmwareDiagnosis.needsFlash(controller.error))
        assertEquals(
            LastConnection(TransportKind.WIFI_TCP, "10.0.0.5:4321", "10.0.0.5", 4321), controller.attemptedConnection
        )
    }

    @Test
    fun theConnectedNetworkReaderIsReachedWhereItIsNotWhereLastTyped() {
        controller.connectTcp("10.0.0.5", 4321)
        await("the connect") { controller.hardwareConnected }
        controller.runOneShot(Pm3OneShot.RebootToBootloader, FirmwareTarget.Current, "10.9.9.9", 1)
        finished()
        assertEquals(listOf("tcp:10.0.0.5:4321"), client.ports.toList())
    }

    @Test
    fun aWirelessReaderPickedByItselfMustHaveBeenConnectedFirst() {
        val other = FirmwareTarget.Ble("AA:BB:CC:DD:EE:FF", "Other PM5")
        controller.flashFirmware(FlashJob(FlashSource.Files(listOf(image)), target = other))
        val outcome = finished()
        assertFalse(outcome.ok)
        assertTrue(outcome.message, outcome.message.startsWith("Connect to that reader first"))
        assertTrue(client.flashes.isEmpty())
    }

    @Test
    fun aYesGivenForOneReaderDoesNotHoldForAnother() {
        val asked = controller.readerKey
        assertEquals(asked, controller.readerKey)
        controller.connectTcp("10.0.0.5", 4321)
        await("the connect") { controller.hardwareConnected }
        assertTrue(asked != controller.readerKey)
    }

    @Test
    fun theNotificationOnlyOffersStopWhileItDoesSomething() {
        fun offered(): Boolean? {
            var last: Boolean? = null
            while (true) {
                val intent = shadowOf(context).nextStartedService ?: return last
                last = intent.getBooleanExtra("stoppable", false)
            }
        }
        val gate = CountDownLatch(1)
        client.writing = gate
        controller.flashFirmware(FlashJob(FlashSource.Files(listOf(image)), target = network))
        await("the flasher") { client.flashes.isNotEmpty() }
        assertEquals(false, offered())
        gate.countDown()
        finished()

        client.asksFirst = true
        offered()
        controller.flashFirmware(FlashJob(FlashSource.Files(listOf(image)), target = network))
        await("the question") { controller.firmware.waitingForEnter }
        assertEquals(true, offered())
        controller.cancel()
        finished()
    }

    // the engine's jobs run on other threads, their results arrive on the main looper
    private fun await(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(20)
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(5)
        }
    }

    /** Answers flash and one-shot runs with [output] and [status]. */
    private class ScriptedClient : Pm3Engine {
        @Volatile var output = "[+] All done\n"
        @Volatile var status = 0
        /** Waits at the outdated bootloader's question until cancelled. */
        @Volatile var asksFirst = false
        @Volatile var connectError: String? = null
        @Volatile var closeGate: CountDownLatch? = null
        /** Holds a flash in the middle of writing. */
        @Volatile var writing: CountDownLatch? = null
        val flashes = CopyOnWriteArrayList<Pm3FlashRequest>()
        val ports = CopyOnWriteArrayList<String>()
        private val stopped = CountDownLatch(1)

        override val isNativeAvailable = true
        override fun ensureInitialized(homeDir: File) {}
        override fun open(port: String?, onChunk: (String) -> Unit) =
            connectError?.takeIf { port != null }?.let { Pm3Result(-1, "", it) } ?: Pm3Result(0, "")
        override fun close() {
            closeGate?.await(20, TimeUnit.SECONDS)
        }
        override fun isConnected() = false
        override fun isPm5() = false
        override fun clientVersion() = "Iceman/pocket/test"
        override fun execute(command: String, onChunk: (String) -> Unit) =
            Pm3Result(0, if (command == "hw version") "OS......... test" else "")
        override fun sendInput(text: String) = true
        override fun vocabulary(onlyAvailable: Boolean) = emptyList<String>()

        override fun cancel() = stopped.countDown()
        // closing the link interrupts a command of the interactive client, never a flash
        override fun interrupt() {}

        override fun flash(
            port: String,
            imagePaths: List<String>,
            unlockBootloader: Boolean,
            force: Boolean,
            onChunk: (String) -> Unit
        ) = flash(Pm3FlashRequest(port, imagePaths, unlockBootloader, force), onChunk)

        override fun flash(request: Pm3FlashRequest, onChunk: (String) -> Unit): Pm3Result {
            flashes.add(request)
            writing?.await(20, TimeUnit.SECONDS)
            if (asksFirst) {
                onChunk("[=] Press ENTER to continue or CTRL-C to cancel...")
                val cancelled = stopped.await(20, TimeUnit.SECONDS)
                return Pm3Result(if (cancelled) 143 else 0, "")
            }
            return answer(onChunk)
        }

        override fun oneShot(
            operation: Pm3OneShot,
            port: String,
            wireless: Boolean,
            onChunk: (String) -> Unit
        ): Pm3Result {
            ports.add(port)
            return answer(onChunk)
        }

        private fun answer(onChunk: (String) -> Unit): Pm3Result {
            onChunk(output)
            return Pm3Result(status, output, if (status == 0) null else "failed")
        }
    }
}
