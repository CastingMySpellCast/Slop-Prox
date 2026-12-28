package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.PM3_APP_SECRET
import dev.proxmark.pocket.nativebridge.Pm3FlashRequest
import dev.proxmark.pocket.nativebridge.Pm3Launcher
import dev.proxmark.pocket.nativebridge.Pm3OneShot
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The command line each firmware job gives the client. */
class FirmwareArgumentsTest {
    private data class Start(val program: String, val args: List<String>, val environment: Map<String, String>)

    private val started = mutableListOf<Start>()

    // every launch carries a random per-process marker secret (PM3_APP_SECRET); check it is there,
    // then compare the rest of the environment as the test originally expected it, in full.
    private fun assertEnvironment(expected: Map<String, String>, start: Start) {
        assertTrue("${start.program} has a marker secret", start.environment.containsKey(PM3_APP_SECRET))
        assertTrue(start.environment.getValue(PM3_APP_SECRET).isNotBlank())
        assertEquals(expected, start.environment - PM3_APP_SECRET)
    }

    // the wireless rule has its own tests; here every option reaches the command line
    private val engine = ProcessPm3Engine(guardsWirelessFlashing = false, launcher = object : Pm3Launcher {
        override val unavailableReason: String? = null
        override val version = "Iceman/pocket/test"
        override val guiDir = File("gui")
        override val homeDir = File("home")
        override val shareDir = File("share")
        override val commandsFile = File("commands.json")
        override fun prepare(onProgress: ((Int) -> Unit)?) {}
        override fun start(columns: Int, extra: Map<String, String>): Process =
            error("the interactive client is not used")
        override fun toolNames(): List<String> = emptyList()
        override fun startTool(name: String, args: List<String>, columns: Int, extra: Map<String, String>): Process {
            started.add(Start(name, args, extra))
            return Finished()
        }
    })

    private class Finished : Process() {
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor() = 0
        override fun exitValue() = 0
        override fun destroy() {}
    }

    @Test
    fun flashOptionsBecomeFlags() {
        engine.flash(Pm3FlashRequest("socket:a", listOf("/c/bootrom.elf", "/c/full image;x.elf"))) {}
        engine.flash(
            Pm3FlashRequest(
                "tcp:10.0.0.5:18888", listOf("/c/fullimage.elf"), unlockBootloader = true, force = true,
                skipFpga = true, skipBwm = true, wireless = true, platform = "icopyx"
            )
        ) {}
        // a named platform other than "icopyx" always means the standard client, whatever iCopyX says
        engine.flash(Pm3FlashRequest("socket:a", listOf("/c/fullimage.elf"), platform = "rdv4")) {}
        assertEquals("proxmark3", started[0].program)
        assertEquals(
            // one argument each: nothing in a file name is read as a command
            listOf("-p", "socket:a", "--flash", "--image", "/c/bootrom.elf", "--image", "/c/full image;x.elf"),
            started[0].args
        )
        assertEnvironment(emptyMap(), started[0])
        assertEquals(Pm3Launcher.ICOPYX_CLIENT, started[1].program)
        assertEquals(
            listOf(
                "-p", "tcp:10.0.0.5:18888", "--flash", "--unlock-bootloader", "--force", "--no-fpga", "--no-bwm",
                "--image", "/c/fullimage.elf"
            ),
            started[1].args
        )
        assertEnvironment(mapOf("PM3_WIRELESS_LINK" to "1"), started[1])
        assertEquals("proxmark3", started[2].program)
    }

    @Test
    fun rebootAndBackupHaveTheirOwnModes() {
        engine.oneShot(Pm3OneShot.RebootToBootloader, "socket:a")
        engine.oneShot(Pm3OneShot.DumpMemory("/w/b.bin"), "socket:a", wireless = true)
        engine.oneShot(Pm3OneShot.DumpMemory("/w/raw.bin", 0x0800_0000, 4096, raw = true), "socket:a")
        assertEquals(listOf("-p", "socket:a", "--reboot-to-bootloader"), started[0].args)
        assertEquals(
            listOf("-p", "socket:a", "--dumpmem", "/w/b.bin", "--dumpaddr", "0x00000000", "--dumplen", "524288"),
            started[1].args
        )
        assertEnvironment(mapOf("PM3_WIRELESS_LINK" to "1"), started[1])
        assertEquals(
            listOf(
                "-p", "socket:a", "--dumpmem", "/w/raw.bin", "--dumpaddr", "0x08000000", "--dumplen", "4096", "--dumpraw"
            ),
            started[2].args
        )
    }
}
