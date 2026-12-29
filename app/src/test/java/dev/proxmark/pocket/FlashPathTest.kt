package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.Pm3Event
import dev.proxmark.pocket.nativebridge.Pm3FlashRequest
import dev.proxmark.pocket.nativebridge.Pm3Launcher
import dev.proxmark.pocket.nativebridge.Pm3Observer
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.transport.AbstractSocketBridge
import dev.proxmark.pocket.transport.HardwareLink
import dev.proxmark.pocket.transport.ReconnectableSocketBridge
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import dev.proxmark.pocket.nativebridge.Pm3OneShot
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The app's flashing path end to end: session manager, engine, the real client
 * built for this computer and the reconnecting bridge, down to a fake reader
 * that leaves and comes back as a bootloader.
 *
 * Needs the firmware of `python3 native/build.py --abis "" --firmware default`.
 * The fake bootloader does not offer write pipelining, because the client built
 * for Android never uses it and the computer's one would.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FlashPathTest {
    private val firmware = File(
        System.getProperty("pm3.repository") ?: "..",
        "app/build/pm3/assets/pm3/firmware"
    ).absoluteFile
    private val bootrom = File(firmware, "rdv4/bootrom.elf")
    private val fullimage = File(firmware, "rdv4/fullimage.elf")

    private lateinit var root: File
    private lateinit var launcher: HostPm3Launcher
    private lateinit var engine: ProcessPm3Engine
    private lateinit var manager: Pm3SessionManager
    private var reader: FlashableReader? = null
    private val percents = CopyOnWriteArrayList<Int>()
    private val output = StringBuffer()

    @Before
    fun setUp() {
        // CI builds the firmware first and passes -Ppm3.requireFirmware: there, skipping would hide a failure
        if (System.getProperty("pm3.requireFirmware") == "true") {
            assertTrue("No firmware in $firmware", fullimage.isFile)
        }
        assumeTrue("No firmware in $firmware", fullimage.isFile)
        root = Files.createTempDirectory("pm3-flash-path-").toFile()
        launcher = HostPm3Launcher(root)
        launcher.prepare()
        engine = ProcessPm3Engine(launcher)
        val bridges = AtomicInteger()
        manager = Pm3SessionManager(
            context = RuntimeEnvironment.getApplication(),
            nativeEngine = engine,
            resourceExtractor = { launcher.homeDir },
            bridgeFactory = { link, onDisconnect ->
                val name = "slop_link_${root.name}_${bridges.incrementAndGet()}"
                val bridge = AbstractSocketBridge(link, onDisconnect, name, RelayBridgeServer(name))
                bridge.start()
                bridge.pm3PortSpec to bridge
            },
            flashBridgeFactory = { provider ->
                ReconnectableSocketBridge(provider, "slop_test_" + root.name, ::RelayBridgeServer, true)
            }
        )
        manager.observe(object : Pm3Observer {
            override fun onEvent(event: Pm3Event) {
                if (event is Pm3Event.Flash) percents.add(event.percent)
            }

            override fun onClientExit(code: Int) = Unit
        })
    }

    @After
    fun tearDown() {
        if (::engine.isInitialized) {
            engine.kill()
            root.deleteRecursively()
        }
        reader?.close()
    }

    private fun reader(vararg options: Pair<String, Any>): FlashableReader {
        val all = mapOf<String, Any>("pipeline" to false, "reboot_ms" to 1200) + options
        val profile = all.entries.joinToString(",", "{", "}") { (key, value) -> "\"$key\": $value" }
        return FlashableReader(profile).also { reader = it }
    }

    private fun request(vararg images: File, unlock: Boolean = false) =
        Pm3FlashRequest(port = "", images = images.map { it.path }, unlockBootloader = unlock)

    private fun flash(
        request: Pm3FlashRequest,
        provider: (attempt: Int) -> HardwareLink? = { reader!!.open() }
    ): Pm3Result = runBlocking {
        manager.flashOverUsb(provider, request) { output.append(it) }
    }

    private fun text() = AnsiParser.stripAnsi(output.toString())

    private fun assertFlashed(flash: ByteArray, image: File) {
        val elf = ByteBuffer.wrap(image.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val headers = elf.getInt(28)
        repeat(elf.getShort(44).toInt()) { i ->
            val at = headers + i * elf.getShort(42)
            val type = elf.getInt(at)
            val length = elf.getInt(at + 16)
            if (type == 1 && length > 0) {
                val start = elf.getInt(at + 12)
                // AT32 flash on the Proxmark5, AT91 before it
                val address = start - if (start >= 0x08000000) 0x08000000 else 0x00100000
                assertArrayEquals(
                    "${image.name} at $address",
                    elf.array().copyOfRange(elf.getInt(at + 4), elf.getInt(at + 4) + length),
                    flash.copyOfRange(address, address + length)
                )
            }
        }
    }

    /** The bootloader drops what follows a command in the same USB packet. */
    private fun assertOneCommandPerWrite() {
        reader!!.writes.forEach { write ->
            val head = ByteBuffer.wrap(write).order(ByteOrder.LITTLE_ENDIAN)
            val expected = if (head.getInt(0) == 0x61334d50) 8 + (head.getShort(4).toInt() and 0x7fff) + 2 else 544
            assertEquals("A write of more or less than one command", expected, write.size)
        }
    }

    @Test
    fun bootromAndFullimageAcrossTheReboot() {
        val reader = reader()
        val attempts = CopyOnWriteArrayList<Int>()
        val result = flash(request(bootrom, fullimage, unlock = true)) { attempt ->
            attempts.add(attempt)
            reader.open()
        }

        assertTrue(text(), result.ok)
        val flash = reader.flash()
        assertFlashed(flash, bootrom)
        assertFlashed(flash, fullimage)
        assertTrue("Never reopened: $attempts", 1 in attempts)
        assertEquals("os", reader.events.last().getString("mode"))
        assertOneCommandPerWrite()
        assertEquals(0, percents.first())
        assertEquals(100, percents.last())
        assertEquals(percents.sorted(), percents.toList())
        assertFalse(manager.isFlashing)
    }

    @Test
    fun aDeviceThatLingersWhileRestartingIsGivenUpOn() {
        val reader = reader()
        val stale = AtomicBoolean(true)
        val result = flash(request(fullimage)) { attempt ->
            if (attempt == 1 && stale.getAndSet(false)) GoneLink() else reader.open()
        }

        assertTrue(text(), result.ok)
        assertFalse(stale.get())
        assertFlashed(reader.flash(), fullimage)
    }

    @Test
    fun aPulledCableFailsAndTheNextFlashRecovers() {
        val reader = reader("drop_write" to 300)
        val failed = flash(request(fullimage))

        assertFalse(text(), failed.ok)
        assertFalse(manager.isFlashing)
        assertTrue(text(), "Aborted" in text())

        output.setLength(0)
        val again = flash(request(fullimage))
        assertTrue(text(), again.ok)
        assertFlashed(reader.flash(), fullimage)
    }

    @Test
    fun aWriteErrorIsReported() {
        reader("nack_write" to 50)
        val result = flash(request(fullimage))

        assertFalse(result.ok)
        assertTrue(text(), "Staying in the bootloader" in text())
        assertEquals("boot", reader!!.events.last().getString("mode"))
    }

    @Test
    fun nothingStopsAWrite() {
        val reader = reader("write_ms" to 3)
        var result: Pm3Result? = null
        val flashing = thread { result = flash(request(fullimage)) }
        while (percents.none { it >= 5 } && flashing.isAlive) Thread.sleep(20)

        assertTrue(manager.isFlashing)
        manager.cancel()
        engine.cancel()
        manager.killClient()
        engine.kill()
        engine.interrupt()
        engine.close()
        manager.sendInput("\u0003")
        manager.abortBridgeNonBlocking()
        manager.close()
        runBlocking { manager.closeAsync() }
        val refused = runCatching { runBlocking { manager.openDemo() } }.exceptionOrNull()
        assertTrue("$refused", refused is IOException)
        assertTrue("Stopped before the end of the write", percents.last() < 100)

        flashing.join(120_000)
        assertTrue(text(), result!!.ok)
        assertFlashed(reader.flash(), fullimage)
    }

    private fun flashOutdatedBootloader(whileWaiting: () -> Unit = {}, act: () -> Unit): Pm3Result {
        val image = File(firmware, "generic-256/fullimage.elf")
        var result: Pm3Result? = null
        val flashing = thread { result = flash(request(image)) }
        val deadline = System.nanoTime() + 60_000_000_000L
        while ("CTRL-C to cancel" !in text() && flashing.isAlive && System.nanoTime() < deadline) {
            whileWaiting()
            Thread.sleep(20)
        }
        assertTrue(text(), "CTRL-C to cancel" in text())
        Thread.sleep(300)
        assertTrue(reader!!.named("write").isEmpty())
        act()
        flashing.join(60_000)
        assertFalse("Still waiting:\n${text()}", flashing.isAlive)
        return result!!
    }

    @Test
    fun anOutdatedBootloaderGoesOnAfterEnter() {
        reader("old_bootloader" to true, "flash_kb" to 256)
        val result = flashOutdatedBootloader { assertTrue(manager.sendInput("")) }

        assertTrue(text(), result.ok)
        assertFlashed(reader!!.flash(), File(firmware, "generic-256/fullimage.elf"))
    }

    @Test
    fun enterPressedBeforeTheQuestionDoesNotAnswerIt() {
        reader("old_bootloader" to true, "flash_kb" to 256)
        // the helper fails if anything is written before the answer to the question
        val result = flashOutdatedBootloader(whileWaiting = { manager.sendInput("") }) {
            assertTrue(manager.sendInput(""))
        }

        assertTrue(text(), result.ok)
    }

    @Test
    fun noAnswerButEnterConfirmsTheFlash() {
        reader("old_bootloader" to true, "flash_kb" to 256)
        val result = flashOutdatedBootloader {
            for (no in listOf("n", "no", "cancel")) assertFalse(no, manager.sendInput(no))
            Thread.sleep(500)
            assertTrue(reader!!.named("write").isEmpty())
            manager.cancel()
        }

        assertFalse(result.ok)
        assertTrue(reader!!.named("write").isEmpty())
    }

    @Test
    fun stopAtThePromptWritesNothing() {
        reader("old_bootloader" to true, "flash_kb" to 256)
        val result = flashOutdatedBootloader { manager.cancel() }

        assertFalse(result.ok)
        assertTrue(reader!!.named("write").isEmpty())
    }

    @Test
    fun aHostToolRunMeanwhileDoesNotTakeThePromptAway() {
        reader("old_bootloader" to true, "flash_kb" to 256)
        val result = flashOutdatedBootloader {
            engine.runTool("proxmark3", listOf("-v")) {}
            manager.cancel()
        }

        assertFalse(result.ok)
    }

    private fun pm5Image(name: String, platform: String = "pm5-bwm") = File(firmware, "$platform/$name.elf")

    /** A Proxmark5 with the wireless module, whose bootloader listens to it. */
    private fun pm5(): FlashableReader {
        val module = File(launcher.shareDir, "resources/proxmark5_ble_wifi_module.bin").readBytes()
        val version = module.copyOfRange(0x30, 0x50).takeWhile { it != 0.toByte() }.toByteArray().decodeToString()
        return reader(
            "chip" to "\"at32\"", "bwm" to true, "bwm_bootrom" to true, "bwm_new_version" to "\"$version\""
        )
    }

    // as the app does before it flashes without a cable: connect, then give the link up
    private fun connect(overWifi: Boolean = false) = runBlocking {
        if (overWifi) manager.openTcp("127.0.0.1", reader!!.port) {}
        else manager.openHardwareLink(reader!!.open()!!, {}) {}
        manager.closeAsync()
    }

    private fun flashWireless(request: Pm3FlashRequest) =
        runBlocking { manager.flashWireless({ reader!!.open() }, request) { output.append(it) } }

    private fun flashOverWifi(request: Pm3FlashRequest) =
        runBlocking { manager.flashOverTcp("127.0.0.1", reader!!.port, request) { output.append(it) } }

    @Test
    fun wireless() {
        val reader = pm5()
        connect()
        assertNull(manager.wirelessFlashBlock)
        val result = flashWireless(request(pm5Image("fullimage")))

        assertTrue(text() + "\nstatus=${result.status} error=${result.error}", result.ok)
        assertFlashed(reader.flash(), pm5Image("fullimage"))
        assertTrue(reader.named("ota_end").isNotEmpty())
        assertOneCommandPerWrite()
    }

    @Test
    fun overWifi() {
        val reader = pm5()
        connect(overWifi = true)
        val result = flashOverWifi(request(pm5Image("fullimage")))

        assertTrue(text(), result.ok)
        assertFlashed(reader.flash(), pm5Image("fullimage"))
        assertFalse(manager.isFlashing)
    }

    private fun assertRefused(result: Pm3Result, why: String) {
        assertFalse(text(), result.ok)
        assertTrue("${result.error}", why in result.error.orEmpty())
        assertTrue("the reader was touched", reader!!.named("os_start_flash").isEmpty())
        assertTrue(reader!!.named("write").isEmpty())
    }

    @Test
    fun otherReadersAreNotFlashedWithoutACable() {
        val image = request(pm5Image("fullimage"))
        // a Proxmark3, then a Proxmark5 without the module
        for (options in listOf(emptyArray(), arrayOf<Pair<String, Any>>("chip" to "\"at32\""))) {
            reader?.close()
            reader(*options)
            assertRefused(flashWireless(image), "Only a Proxmark5")
            connect()
            assertNotNull(manager.wirelessFlashBlock)
            assertRefused(flashWireless(image), "Only a Proxmark5")
            connect(overWifi = true)
            assertRefused(flashOverWifi(image), "Only a Proxmark5")
        }
    }

    @Test
    fun wirelessBuildsAreRecognisedWithoutTheLogTag() {
        pm5()
        connect()
        // some builds store the log tag compressed; the failure reason stays readable
        fun image(name: String, text: String) = File(launcher.shareDir, name).apply { writeText(text) }.path
        fun refusal(path: String) = manager.flashRefusal(Pm3FlashRequest("", listOf(path), wireless = true))

        assertNull(refusal(image("reason.elf", "network not found, BWM is 2.4 GHz only")))
        assertNull(refusal(image("tag.elf", "[bwm-wifi] join timed out")))
        assertNotNull(refusal(image("neither.elf", "[bwm-wi\u0001jo]")))
    }

    @Test
    fun aWirelessRebootDoesNotForgetWhatTheReaderIs() {
        pm5()
        connect()
        runBlocking { manager.oneShotOverBridge({ null }, Pm3OneShot.RebootToBootloader, true) {} }
        // the app goes offline after the job, and again whenever it is left
        runBlocking { manager.openOffline() }
        runBlocking { manager.openOffline() }

        assertNull(manager.flashRefusal(request(pm5Image("fullimage")).copy(wireless = true)))
        // a cable needs none of this
        assertNull(manager.flashRefusal(request(pm5Image("fullimage"))))
    }

    @Test
    fun aReaderDisconnectedSinceDoesNotCount() {
        pm5()
        connect()
        runBlocking { manager.openOffline() }

        assertRefused(flashWireless(request(pm5Image("fullimage"))), "Only a Proxmark5")
    }

    @Test
    fun aFailedWirelessFlashCanBeTriedAgain() {
        pm5()
        connect()
        val again = request(pm5Image("fullimage"))
        val failed = runBlocking { manager.flashWireless({ null }, again) { output.append(it) } }
        assertFalse(failed.ok)
        // the app goes offline after a flash, whatever came of it
        runBlocking { manager.openOffline() }

        assertNull(manager.flashRefusal(again.copy(wireless = true)))
    }

    @Test
    fun theBootloaderAndOtherBuildsNeedACable() {
        pm5()
        connect()
        val both = request(pm5Image("bootrom"), pm5Image("fullimage"), unlock = true)
        assertRefused(flashWireless(both), "bootloader")
        assertRefused(flashWireless(request(pm5Image("fullimage", "pm5"))), "not firmware for")
        assertRefused(flashWireless(request(fullimage)), "not firmware for")
        assertEquals(manager.flashRefusal(both.copy(wireless = true)), flashWireless(both).error)
        assertNull("USB takes them", manager.flashRefusal(both))

        // the engine refuses on its own, whoever calls it
        val started = launcher.launched.size
        val direct = engine.flash(both.copy(port = "socket:none", wireless = true)) {}
        assertRefused(direct, "bootloader")
        assertEquals("a flasher was started", started, launcher.launched.size)
    }

    @Test
    fun aWifiAddressOtherThanTheConnectedOneIsRefused() {
        pm5()
        connect(overWifi = true)
        val elsewhere = request(pm5Image("fullimage")).copy(port = "tcp:192.0.2.1:18888")

        assertRefused(engine.flash(elsewhere) {}, "Connect to the reader")
    }

    @Test
    fun aSlowLinkAfterTheProxmark5FlashIsWaitedFor() {
        val reader = pm5()
        var back = 0L
        val result = flash(request(pm5Image("fullimage"))) { _ ->
            // the restarted reader needs a USB permission, given after 15 s
            val restarted = reader.named("reboot").any { it.optString("into") == "os" }
            if (restarted && back == 0L) back = System.nanoTime() + 15_000_000_000L
            if (restarted && System.nanoTime() < back) null else reader.open()
        }

        assertTrue(text(), result.ok)
        assertTrue(reader.named("fpga_finish").isNotEmpty())
        assertTrue(reader.named("ota_end").isNotEmpty())
    }

    private fun iCopyXImage(name: String) = File(firmware, "icopyx/$name.elf")

    @Test
    fun bundledICopyXImagesAreWrittenByTheICopyXClient() {
        val reader = reader("icopyx" to true)
        val images = arrayOf(iCopyXImage("bootrom"), iCopyXImage("fullimage"))
        val result = flash(request(*images, unlock = true).copy(platform = "icopyx"))

        assertTrue(text(), result.ok)
        val flash = reader.flash()
        images.forEach { assertFlashed(flash, it) }
        assertTrue(reader.named("write_ignored").isEmpty())
        assertEquals("proxmark3-icopyx", launcher.launched.last())
    }

    @Test
    fun ownFilesForAnICopyXNeedTheSetting() {
        val reader = reader("icopyx" to true)
        val own = request(iCopyXImage("fullimage"))

        val without = flash(own)
        assertFalse(text(), without.ok)
        assertTrue(text(), "Verify failed" in text())
        assertTrue(reader.named("write_ignored").isNotEmpty())

        runBlocking { manager.setICopyX(true) }
        output.setLength(0)
        val with = flash(own)
        assertTrue(text(), with.ok)
        assertFlashed(reader.flash(), iCopyXImage("fullimage"))
    }

    /** With the setting left on for a second reader, or the wrong firmware picked for an iCopy-X. */
    @Test
    fun theSettingDoesNotOverrideTheImagesPlatform() {
        val reader = reader("icopyx" to true)
        runBlocking { manager.setICopyX(true) }
        val result = flash(request(fullimage).copy(platform = "rdv4"))

        assertFalse(text(), result.ok)
        assertEquals("proxmark3", launcher.launched.last())
        assertTrue(reader.named("write_ignored").isNotEmpty())
    }

    @Test
    fun theSettingPicksTheClientOfTheSession() {
        fun lastStarted(): String {
            runBlocking { assertTrue(manager.execute("msleep -t 1") {}.ok) }
            return launcher.launched.last()
        }

        assertEquals("proxmark3", lastStarted())
        runBlocking { manager.setICopyX(true) }
        assertTrue(manager.iCopyX)
        assertFalse("the other build still runs", engine.client.isRunning)
        assertEquals("proxmark3-icopyx", lastStarted())
        val starts = launcher.launched.size
        runBlocking { manager.setICopyX(true) }
        assertEquals("proxmark3-icopyx", lastStarted())
        assertEquals("an unchanged setting restarted the client", starts, launcher.launched.size)
        runBlocking { manager.setICopyX(false) }
        assertEquals("proxmark3", lastStarted())
    }

    @Test
    fun theSettingCannotChangeDuringAWrite() {
        reader("write_ms" to 3)
        var result: Pm3Result? = null
        val flashing = thread { result = flash(request(fullimage)) }
        while (percents.none { it >= 5 } && flashing.isAlive) Thread.sleep(20)

        val refused = runCatching { runBlocking { manager.setICopyX(true) } }.exceptionOrNull()
        assertTrue("$refused", refused is IOException)

        flashing.join(120_000)
        assertTrue(text(), result!!.ok)
        assertFalse(manager.iCopyX)
    }

    /** The prompt may reach the app in pieces; Stop has to work all the same. */
    @Test
    fun aPromptSplitInTwoCanStillBeCancelled() {
        val split = object : Pm3Launcher by HostPm3Launcher(root) {
            override fun startTool(name: String, args: List<String>, columns: Int, extra: Map<String, String>): Process =
                ProcessBuilder(
                    "sh", "-c",
                    "printf 'Press ENTER to continue or CTRL-'; sleep 1; printf 'C to cancel...\\n'; exec sleep 30"
                ).start()
        }
        val engine = ProcessPm3Engine(split)
        val seen = StringBuffer()
        var result: Pm3Result? = null
        val flashing = thread {
            result = engine.flash(Pm3FlashRequest("socket:none", listOf("x.elf"))) { seen.append(it) }
        }
        while ("to cancel..." !in seen && flashing.isAlive) Thread.sleep(20)
        engine.cancel()
        flashing.join(10_000)
        assertFalse("Stop did nothing at the prompt", flashing.isAlive)
        assertFalse(result!!.ok)
    }
}
