package dev.proxmark.pocket.firmware

import dev.proxmark.pocket.FirmwareWarning
import dev.proxmark.pocket.LastConnection
import dev.proxmark.pocket.nativebridge.FirmwareMismatch
import dev.proxmark.pocket.transport.TransportKind
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The messages are flash.c's, with the addresses of an AT91 (bootrom below 0x102000) and an AT32. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FirmwareFindingsTest {
    private fun explain(vararg lines: String) = FirmwareDiagnosis.explain(lines.joinToString("\n"))!!

    @Test
    fun aFailedBootromWriteNeverSaysToReplug() {
        val bootrom = arrayOf(
            "[+] Writing segments for file: bootrom.elf", "[+]  0x00100000..0x00101b97 [0x1b98 / 14 blocks]",
            "[!!] Error writing block 3 of 14", "[!] Staying in the bootloader, rerun the flash",
            "[!] The flashing procedure failed, follow the suggested steps!")
        val pm5 = arrayOf(
            "[+]  0x08000000..0x08003fff [0x4000 / 4 blocks]", "[!!] Error writing block 1 of 4",
            "[!] Staying in the bootloader, rerun the flash")
        val lockFailed = arrayOf(
            "[+]  0x00100000..0x00101b97 [0x1b98 / 14 blocks]", "[!!] No ACK from bootloader (timeout)",
            "[!] Staying in the bootloader, rerun the flash")
        val verify = arrayOf(
            "[!!] Verify failed: CRC differs for 0x00100000..0x00101b97", "[!] Staying in the bootloader, rerun the flash")
        for (output in listOf(bootrom, pm5, lockFailed, verify)) {
            val advice = explain(*output)
            assertTrue(advice.message, "Do not unplug" in advice.message)
            assertFalse(advice.message, "Replug the reader first" in advice.message)
            assertEquals(listOf(NextStep.RETRY), advice.next)
        }
    }

    @Test
    fun aFailedImageWriteAfterTheBootromKeepsTheUsualAdvice() {
        val advice = explain(
            "[+]  0x00100000..0x00101b97 [0x1b98 / 14 blocks]", "[+]  0x00102000..0x001782db [0x762dc / 946 blocks]",
            "[!!] Error writing block 39 of 946", "[!] Staying in the bootloader, rerun the flash")
        assertFalse(advice.message, "Do not unplug" in advice.message)
        assertTrue(advice.message, "Writing failed partway" in advice.message)
    }

    @Test
    fun aVerifiedBootromThatWasOnlyNotResetIsNotAFailedWrite() {
        val advice = explain("[+]  0x00100000..0x00101b97 [0x1b98 / 14 blocks]", "[!!] Reset not sent")
        assertEquals(listOf(NextStep.PRESS_BUTTON), advice.next)
    }

    @Test
    fun aSilentWirelessBootloaderIsNotCalledUnflashable() {
        // flash.c prints this for any timeout over a wireless link
        val advice = explain("[!!] No reply from bootloader. Wireless bootrom is not talking BWM.")
        assertFalse(advice.message, "cannot be flashed" in advice.message)
        assertEquals(listOf(NextStep.RETRY, NextStep.USE_USB), advice.next)
    }

    private fun lastWifi(address: String) = FirmwareTargets.list(
        null, null, emptyList(), LastConnection(TransportKind.WIFI_TCP, "reader", address, 18888), emptyList(), null
    ).firstOrNull { it.key == "last" }

    @Test
    fun theSavedPortSpecIsNotDialledAsAHost() {
        assertEquals(FirmwareTarget.Tcp("192.168.4.1", 18888), lastWifi("tcp:192.168.4.1:18888")!!.target)
        assertEquals(FirmwareTarget.Tcp("192.168.4.1", 18888), lastWifi("192.168.4.1")!!.target)
        // the client cannot flash over these
        assertNull(lastWifi("udp:192.168.4.1:18888"))
        assertNull(lastWifi("ws://192.168.4.1"))
        assertNull(lastWifi("listen:18888"))
    }

    @Test
    fun aWirelessReaderRefusedForOldFirmwareIsToldItNeedsACable() {
        for (transport in listOf(TransportKind.BLUETOOTH_CLASSIC, TransportKind.BLE, TransportKind.WIFI_TCP)) {
            val message = FirmwareWarning(FirmwareMismatch.PROTOCOL, transport, "PM3").message
            assertTrue(message, "USB cable" in message)
        }
        assertFalse("USB cable" in FirmwareWarning(FirmwareMismatch.PROTOCOL, TransportKind.USB_OTG, "PM3").message)
    }

    @Test
    fun aNewPickNeverOverwritesTheImagesOfTheLastJob() {
        val root = Files.createTempDirectory("staging").toFile()
        val first = newStagingDirectory(root, emptyList())
        val image = File(first, "0/fullimage.elf").apply { parentFile!!.mkdirs(); writeText("old") }
        val second = newStagingDirectory(root, listOf(image))
        assertNotEquals(first, second)
        assertEquals("old", image.readText())
        // what no job refers to is cleared
        newStagingDirectory(root, emptyList())
        assertFalse(image.exists())
        root.deleteRecursively()
    }

    @Test
    fun theBuildsWarningsAboutModesAndTheDefaultModeAreRead() {
        val manifest = FirmwareManifest.parse("""{"version":"v1","platforms":[
            {"id":"rdv4","name":"RDV4","default_standalone":"LF_SAMYRUN",
             "standalone":[{"mode":"HF_MATTYRUN","warning":"Needs the RDV4 antenna."}]},
            {"id":"generic-256","name":"256K","default_standalone":null,"standalone":["LF_ICEHID"]},
            {"id":"generic","name":"Old manifest","standalone":["LF_ICEHID"]}]}""")
        assertEquals("Needs the RDV4 antenna.", manifest.platform("rdv4")!!.standalone.single().warning)
        assertEquals("LF_SAMYRUN", manifest.platform("rdv4")!!.defaultStandalone)
        assertNull(manifest.platform("generic-256")!!.defaultStandalone)
        assertEquals("LF_SAMYRUN", manifest.platform("generic")!!.defaultStandalone)
    }
}
