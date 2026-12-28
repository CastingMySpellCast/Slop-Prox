package dev.proxmark.pocket.firmware

import dev.proxmark.pocket.LastConnection
import dev.proxmark.pocket.Peer
import dev.proxmark.pocket.nativebridge.Pm3OneShot
import dev.proxmark.pocket.transport.TransportKind
import java.io.File
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Backups, staged files, the running job's prompt and the ways to reach a reader. */
class FirmwareJobTest {
    private val workspace = File("/data/pm3")

    @Test
    fun byteCounts() {
        assertEquals(4096L, parseByteCount("4096"))
        assertEquals(4096L, parseByteCount(" 0x1000 "))
        assertEquals(512L * 1024, parseByteCount("512K"))
        assertEquals(2L * 1024 * 1024, parseByteCount("2m"))
        assertEquals(16L * 1024, parseByteCount("0x10k"))
        listOf("", "K", "-1", "1.5M", "0x", "12;id", "99999999999999999999", "9223372036854775807M").forEach {
            assertNull(it, parseByteCount(it))
        }
    }

    @Test
    fun checksTheBackupFields() {
        val good = FlashBackups.request(workspace, "before.bin", "0x0", "512K", false)
        assertEquals(
            Pm3OneShot.DumpMemory("/data/pm3/firmware-backups/before.bin", 0, 512 * 1024, false), good.operation
        )
        assertNull(good.addressError ?: good.lengthError ?: good.nameError)

        val bad = FlashBackups.request(workspace, " ", "0x100000000", "17M", true)
        assertNull(bad.operation)
        assertEquals("A number up to 0xFFFFFFFF.", bad.addressError)
        assertEquals("A number from 1 to 16M.", bad.lengthError)
        assertEquals("Name the backup file.", bad.nameError)
        assertNull(FlashBackups.request(workspace, "a", "0", "0", false).operation)
    }

    @Test
    fun aTypedNameStaysInTheBackupFolder() {
        val file = FlashBackups.file(workspace, "../../etc/x;reboot\nnow.bin")
        assertEquals(File(workspace, FlashBackups.FOLDER), file.parentFile)
        assertFalse(file.name.any { it == '/' || it == ';' || it == '\n' })
        assertTrue(FlashBackups.defaultName(Date(0)).matches(Regex("""flash-19(69|70)\d{4}-\d{6}\.bin""")))
    }

    @Test
    fun readsWhereTheClientSaved() {
        val output = "[=] Session log x\n[\u001B[32m+\u001B[0m] Saved 8192 bytes to binary file " +
            "`\u001B[33m/data/pm3/firmware-backups/a-001.bin\u001B[0m`\n[+] All done\n"
        assertEquals(File("/data/pm3/firmware-backups/a-001.bin") to 8192L, FlashBackups.saved(output))
        assertNull(FlashBackups.saved("[!!] error writing to file"))
    }

    @Test
    fun aSelectionWithABadFileFlashesNothing() {
        assertNull(StagedImages(emptyList(), emptyList()).error)
        assertEquals(
            "Nothing was flashed. Could not read, or larger than 8 MiB: a.elf. " +
                "Not a firmware image (a 32 bit ARM ELF file): b.txt, c.bin.",
            StagedImages(emptyList(), listOf("a.elf"), listOf("b.txt", "c.bin")).error
        )
    }

    @Test
    fun onlyTheLastLineIsAQuestion() {
        val status = FirmwareStatus()
        status.start("Flashing", oneShot = false)
        status.append("[=] Press ENTER to continue or CTRL-C to cancel...")
        assertTrue(status.waitingForEnter)
        status.answered()
        assertFalse(status.waitingForEnter)
        // redrawing the same question does not ask again, going on does not either
        status.append("\n[!!] Bootloader does not support CMD_CHIP_TYPE, assuming AT91 platform\n")
        assertFalse(status.waitingForEnter)
        status.finish(FirmwareStatus.Outcome(true, "done"))
        assertNull(status.title)
        assertEquals("done", status.outcome?.message)
        status.start("Again", oneShot = true)
        assertNull(status.outcome)
        assertTrue(status.lines.isEmpty())
    }

    @Test
    fun offersTheWaysToAReader() {
        val usb = UsbChoice(7, "Proxmark3", "9ac4:4b8f", FirmwareTarget.Current)
        val paired = listOf(Peer("PM3_RDV4.0", "AA"), Peer("Headphones", "BB"), Peer("Blue Shark", "CC"))
        val last = LastConnection(TransportKind.BLUETOOTH_CLASSIC, "PM3_RDV4.0", "AA")

        val offline = FirmwareTargets.list(null, null, listOf(usb), last, paired, null)
        assertEquals(
            listOf(FirmwareTargets.CURRENT, "usb:7", "last", "bt:CC", FirmwareTargets.TYPED),
            offline.map { it.key }
        )
        assertEquals("Automatic", offline.first().label)
        assertEquals(listOf(false, false, true, true, true), offline.map { it.wireless })
        assertNull(offline.last().target)

        val connected = FirmwareTargets.list("Proxmark3 · USB", 7, listOf(usb), last, paired, null)
        assertEquals("Connected reader", connected.first().label)
        assertEquals(listOf(FirmwareTargets.CURRENT, "bt:AA", "bt:CC", FirmwareTargets.TYPED), connected.map { it.key })

        val current = connected.first()
        assertTrue(FirmwareTargets.isWireless(current, false, TransportKind.BLE))
        assertFalse(FirmwareTargets.isWireless(current, true, TransportKind.BLE))
        assertFalse(FirmwareTargets.isWireless(current, false, TransportKind.USB_OTG))
    }
}
