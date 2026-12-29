package dev.proxmark.pocket

import dev.proxmark.pocket.firmware.FirmwareDiagnosis
import dev.proxmark.pocket.firmware.FlashBackups
import dev.proxmark.pocket.firmware.NextStep
import dev.proxmark.pocket.firmware.testElf
import dev.proxmark.pocket.nativebridge.Pm3FlashRequest
import dev.proxmark.pocket.nativebridge.Pm3OneShot
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.transport.ReconnectableSocketBridge
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The flasher, reboot and memory dump of the real client, started by the app's
 * engine against a small simulated bootloader on TCP.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativeFirmwareHostTest {
    private lateinit var root: File
    private lateinit var engine: ProcessPm3Engine

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pm3-firmware-test-").toFile()
        val launcher = HostPm3Launcher(root)
        launcher.prepare()
        // the simulated bootloader listens on TCP, which the app only flashes for a Proxmark5
        engine = ProcessPm3Engine(launcher, guardsWirelessFlashing = false)
    }

    @After
    fun tearDown() {
        engine.kill()
        root.deleteRecursively()
    }

    @Test
    fun backsUpTheFlash() {
        SimulatedBootloader().use { reader ->
            // the client swaps another file type's extension for .bin, so the name is read from its output
            val wanted = File(root, "backups/before.json")
            wanted.parentFile!!.mkdirs()
            val result = engine.oneShot(Pm3OneShot.DumpMemory(wanted.path, 0x2000, 4096), reader.port)
            assertEquals(result.output, 0, result.status)
            val (file, bytes) = FlashBackups.saved(result.output)!!
            assertEquals(File(root, "backups/before.bin"), file)
            assertEquals(4096L, bytes)
            assertArrayEquals(reader.flash.copyOfRange(0x2000, 0x3000), file.readBytes())

            val raw = engine.oneShot(
                Pm3OneShot.DumpMemory(File(root, "backups/raw.bin").path, 0x0010_0000, 512, raw = true), reader.port
            )
            assertEquals(raw.output, 0, raw.status)
            assertArrayEquals(reader.flash.copyOf(512), FlashBackups.saved(raw.output)!!.first.readBytes())
        }
    }

    @Test
    fun rebootsIntoTheBootloader() {
        SimulatedBootloader(inBootloader = false).use { reader ->
            val result = engine.oneShot(Pm3OneShot.RebootToBootloader, reader.port)
            assertEquals(result.output, 0, result.status)
            assertTrue(reader.commands.toString(), CMD_START_FLASH in reader.commands)
            assertTrue(reader.inBootloader)
        }
    }

    // verified after everything is written, so the last range printed is the full image's
    @Test
    fun aBootromThatLandedWrongIsSaidToBeAtRisk() {
        val images = listOf(
            image("bootrom.elf", firmwareElf(0x0010_0000L)),
            image("fullimage.elf", firmwareElf(0x0010_2000L))
        )
        // through the USB path: over TCP the client treats the link as wireless
        val manager = Pm3SessionManager(
            context = RuntimeEnvironment.getApplication(),
            nativeEngine = engine,
            resourceExtractor = { root },
            flashBridgeFactory = { provider ->
                ReconnectableSocketBridge(provider, "slop_risk_" + root.name, ::RelayBridgeServer, true)
            }
        )
        FlashableReader("""{"start_mode": "boot", "corrupt_write": 1, "pipeline": false}""").use { reader ->
            val output = StringBuffer()
            val request = Pm3FlashRequest("", images, unlockBootloader = true, force = true)
            val result = runBlocking { manager.flashOverUsb({ reader.open() }, request) { output.append(it) } }
            assertTrue(output.toString(), !result.ok)
            val advice = FirmwareDiagnosis.explain(result.output)!!
            assertTrue(result.output + advice.message, "Do not unplug" in advice.message)
        }
    }

    @Test
    fun aBootromIsOnlyWrittenWhenUnlocked() {
        val bootrom = image("bootrom.elf", firmwareElf(0x0010_0000L))
        SimulatedBootloader().use { reader ->
            val result = engine.flash(Pm3FlashRequest(reader.port, listOf(bootrom), force = true)) {}
            assertTrue(result.output, !result.ok)
            val advice = FirmwareDiagnosis.explain(result.output)
            assertEquals(result.output, listOf(NextStep.UNLOCK_BOOTLOADER), advice?.next)
            assertEquals(listOf<Long>(), reader.writes)
        }
    }

    @Test
    fun otherSourcesNeedForce() {
        val fullimage = image("fullimage.elf", firmwareElf(0x0010_2000L))
        val result = engine.flash(Pm3FlashRequest("tcp:127.0.0.1:1", listOf(fullimage))) {}
        assertTrue(result.output, !result.ok)
        assertEquals(result.output, listOf(NextStep.FLASH, NextStep.CHOOSE_IMAGE, NextStep.FORCE), FirmwareDiagnosis.explain(result.output)?.next)
    }

    @Test
    fun whatIsNotFirmwareIsRefusedBeforeConnecting() {
        for (content in listOf("not a firmware".toByteArray(), testElf(0x0010_2000L to 64))) {
            val result = engine.flash(Pm3FlashRequest("tcp:127.0.0.1:1", listOf(image("bad.elf", content)))) {}
            assertTrue(result.output, !result.ok)
            assertEquals(result.output, listOf(NextStep.CHOOSE_IMAGE), FirmwareDiagnosis.explain(result.output)?.next)
        }
    }

    private fun image(name: String, content: ByteArray): String =
        File(root, name).apply { writeBytes(content) }.absolutePath

    // testElf with the section the flasher reads an image's version from
    private fun firmwareElf(address: Long): ByteArray {
        val program = testElf(address to 256)
        val version = ByteBuffer.allocate(97).order(ByteOrder.LITTLE_ENDIAN)
        version.putInt(0x5633_4D50) // "PM3V"
        version.put(1).put(1).put(1) // structure version, present, clean
        version.put("Iceman/test".toByteArray())
        version.position(version.capacity() - 10)
        version.put("000000000".toByteArray()) // the source hash, unlike the client's
        val names = "\u0000.version_information\u0000.shstrtab\u0000".toByteArray()

        val versionAt = program.size
        val namesAt = versionAt + version.capacity()
        val sectionsAt = namesAt + names.size
        val elf = ByteBuffer.allocate(sectionsAt + 3 * 40).order(ByteOrder.LITTLE_ENDIAN)
        elf.put(program).put(version.array()).put(names)
        // section 1 and 2, after the empty one
        fun section(index: Int, name: Int, type: Int, offset: Int, size: Int) {
            val at = sectionsAt + 40 * index
            elf.putInt(at, name)
            elf.putInt(at + 4, type)
            elf.putInt(at + 16, offset)
            elf.putInt(at + 20, size)
        }
        section(1, 1, 1, versionAt, version.capacity())
        section(2, names.size - ".shstrtab\u0000".length, 3, namesAt, names.size)
        elf.putInt(32, sectionsAt)
        elf.putShort(46, 40)
        elf.putShort(48, 3)
        elf.putShort(50, 2)
        return elf.array()
    }

    private companion object {
        const val CMD_DEVICE_INFO = 0x0000L
        const val CMD_FINISH_WRITE = 0x0003L
        const val CMD_START_FLASH = 0x0005L
        const val CMD_CHIP_INFO = 0x0006L
        const val CMD_BL_VERSION = 0x0007L
        const val CMD_CHIP_TYPE = 0x0008L
        const val CMD_ACK = 0x00FFL
        const val CMD_READ_MEM_DOWNLOAD = 0x010AL
        const val CMD_READ_MEM_DOWNLOADED = 0x010BL
        const val OLD_FRAME = 8 + 3 * 8 + 512

        // bootrom.c's flags: what is present, the mode, and what it understands
        const val PRESENT = 0x001L or 0x002L
        const val IN_BOOTROM = PRESENT or 0x004L or 0x010L or 0x020L or 0x040L or 0x080L or 0x100L or 0x200L
        const val IN_OS = PRESENT or 0x008L
    }

    /**
     * An RDV4 bootloader, or its firmware until CMD_START_FLASH, on a TCP port.
     * It only speaks the fixed size frames that the flasher's modes use.
     */
    private class SimulatedBootloader(@Volatile var inBootloader: Boolean = true) : AutoCloseable {
        val flash = ByteArray(512 * 1024) { (it * 7 + it / 4096).toByte() }
        val commands = CopyOnWriteArrayList<Long>()
        val writes = CopyOnWriteArrayList<Long>()
        private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val port = "tcp:127.0.0.1:${server.localPort}"

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val socket = try {
                        server.accept()
                    } catch (_: IOException) {
                        break
                    }
                    try {
                        socket.use { serve(it) }
                    } catch (_: IOException) {
                        // the client closed its end
                    }
                }
            }
        }

        private fun serve(socket: Socket) {
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val frame = ByteArray(OLD_FRAME)
            while (true) {
                input.readFully(frame)
                val words = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
                val command = words.getLong(0)
                val arg0 = words.getLong(8) and 0xFFFF_FFFFL
                val arg1 = words.getLong(16) and 0xFFFF_FFFFL
                val arg2 = words.getLong(24)
                commands.add(command)
                when (command) {
                    CMD_DEVICE_INFO -> reply(output, command, if (inBootloader) IN_BOOTROM else IN_OS)
                    CMD_CHIP_INFO -> reply(output, command, 0x270B_0A40)
                    CMD_BL_VERSION -> reply(output, command, 1L shl 22)
                    CMD_CHIP_TYPE -> reply(output, command, 0)
                    CMD_START_FLASH -> if (inBootloader) {
                        reply(output, CMD_ACK, arg0)
                    } else {
                        // the reader resets: the connection goes, the bootloader answers the next one
                        inBootloader = true
                        return
                    }
                    CMD_FINISH_WRITE -> writes.add(arg0)
                    CMD_READ_MEM_DOWNLOAD -> {
                        val start = if (arg2 and 1L == 1L) arg0 - 0x0010_0000 else arg0
                        var sent = 0
                        while (sent < arg1) {
                            val size = minOf(512L, arg1 - sent).toInt()
                            val from = (start + sent).toInt()
                            reply(
                                output, CMD_READ_MEM_DOWNLOADED, sent.toLong(), size.toLong(),
                                flash.copyOfRange(from, from + size)
                            )
                            sent += size
                        }
                        reply(output, CMD_ACK, 1)
                    }
                }
            }
        }

        private fun reply(output: OutputStream, command: Long, arg0: Long, arg1: Long = 0, data: ByteArray = ByteArray(0)) {
            val frame = ByteBuffer.allocate(OLD_FRAME).order(ByteOrder.LITTLE_ENDIAN)
            frame.putLong(command).putLong(arg0).putLong(arg1).putLong(0).put(data)
            output.write(frame.array())
            output.flush()
        }

        override fun close() {
            server.close()
        }
    }
}
