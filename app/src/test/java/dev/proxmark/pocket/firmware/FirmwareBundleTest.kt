package dev.proxmark.pocket.firmware

import java.io.File
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The manifest of native/build.py and the images it describes. Robolectric provides org.json. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FirmwareBundleTest {
    @get:Rule val temp = TemporaryFolder()

    private val manifest = """
        {"version": "Iceman/pocket/4f1fe428", "platforms": [
          {"id": "rdv4", "name": "Proxmark3 RDV4", "standalone": []},
          {"id": "rdv4-bt", "name": "Proxmark3 RDV4 with Blueshark", "standalone": [
            {"mode": "LF_SAMYRUN", "description": "HID26 read/clone/sim"},
            {"mode": "HF_BOG", "description": "14a sniff with ULC/ULEV1/NTAG auth"}]},
          {"id": "generic-256", "name": "256K", "standalone": []},
          {"id": "pm5", "name": "Proxmark5", "standalone": []}
        ]}
    """

    @Test
    fun readsPlatformsAndModes() {
        val parsed = FirmwareManifest.parse(manifest)
        assertEquals("Iceman/pocket/4f1fe428", parsed.version)
        assertEquals(listOf("rdv4", "rdv4-bt", "generic-256", "pm5"), parsed.platforms.map { it.id })
        val blueshark = parsed.platform("rdv4-bt")!!
        assertEquals(
            listOf(
                StandaloneMode("LF_SAMYRUN", "HID26 read/clone/sim", "LF_SAMYRUN.elf"),
                StandaloneMode("HF_BOG", "14a sniff with ULC/ULEV1/NTAG auth", "HF_BOG.elf")
            ),
            blueshark.standalone
        )
        // without the newer facts they follow from the names build.py uses
        assertTrue(blueshark.isRdv4 && blueshark.hasBtAddon && blueshark.hasSpiFlash && !blueshark.isPm5)
        assertFalse(parsed.platform("rdv4")!!.hasBtAddon)
        assertEquals(256, parsed.platform("generic-256")!!.flashKb)
        assertEquals(512, blueshark.flashKb)
        assertTrue(parsed.platform("pm5")!!.isPm5)
        assertEquals(1024, parsed.platform("pm5")!!.flashKb)
        assertNull(parsed.platform("easy"))
    }

    @Test
    fun readsTheFactsOfNewerBuilds() {
        val parsed = FirmwareManifest.parse(
            """
            {"format": 2, "version": "v", "upstream": "abc", "platforms": [{
              "id": "easy-flash", "name": "Easy with flash", "chip": "AT91", "fpga": "xc2s30",
              "min_flash_kb": 512, "rdv4": false, "spi_flash": true, "smartcard": false, "bluetooth": false,
              "features": ["FLASH", "LF"], "bootrom": "boot.elf", "fullimage": "os.elf",
              "default_standalone": "LF_SAMYRUN",
              "standalone": [{"mode": "HF_BOG", "description": "sniff", "file": "bog.elf", "bytes": 1}],
              "standalone_unavailable": [{"mode": "HF_REBLAY", "reason": "needs the Bluetooth add-on"}],
              "fullimage_bytes": 64, "standalone_archive": "modes.tar.xz"}]}
            """
        )
        val platform = parsed.platforms.single()
        assertEquals(ElfImage.Chip.AT91, platform.chip)
        assertTrue(platform.hasSpiFlash)
        assertFalse(platform.hasSmartcard || platform.isRdv4 || platform.hasBtAddon)
        assertEquals("bog.elf", platform.standalone.single().file)
        assertEquals(UnavailableMode("HF_REBLAY", "needs the Bluetooth add-on"), platform.unavailable.single())
        assertEquals("modes.tar.xz", platform.standaloneArchive)
        assertEquals(mapOf(FirmwareImage.BOOTROM to "boot.elf", FirmwareImage.FULLIMAGE to "os.elf"), platform.files)
    }

    @Test
    fun keepsOutNamesThatWouldLeaveTheirDirectory() {
        val parsed = FirmwareManifest.parse(
            """
            {"platforms": [
              {"id": "../rdv4"}, {"id": "a/b"}, {"id": ""},
              {"id": "ok", "bootrom": "../../bootrom.elf", "fullimage": "/etc/passwd",
               "standalone_archive": "..", "standalone": [
                 {"mode": "..", "description": "x"}, {"mode": "a/b"}, {"mode": "GOOD", "file": "../x"}, 7]}
            ]}
            """
        )
        val platform = parsed.platforms.single()
        assertEquals("ok", platform.id)
        assertEquals("ok", platform.name)
        assertTrue(platform.files.isEmpty())
        assertEquals("standalone.tar.xz", platform.standaloneArchive)
        assertEquals(listOf(StandaloneMode("GOOD", "", "GOOD.elf")), platform.standalone)
    }

    @Test(expected = IOException::class)
    fun aDamagedManifestIsAnError() {
        FirmwareManifest.parse("{\"platforms\": [")
    }

    @Test
    fun copiesTheImagesAPlatformHas() {
        val bundle = testBundle(
            FirmwareManifest.parse(manifest),
            mapOf("rdv4/bootrom.elf" to BOOTROM_ELF, "rdv4-bt/fullimage.elf" to FULLIMAGE_ELF)
        )
        assertTrue(bundle.has("rdv4", FirmwareImage.BOOTROM))
        assertFalse(bundle.has("rdv4", FirmwareImage.FULLIMAGE))
        val directory = temp.newFolder("unpack")
        val copy = bundle.extract("rdv4", FirmwareImage.BOOTROM, File(directory, "nested"))
        assertArrayEquals(BOOTROM_ELF, copy.readBytes())
        assertEquals("rdv4-bootrom.elf", copy.name)
        assertFails("This build has no fullimage.elf for rdv4.") {
            bundle.extract("rdv4", FirmwareImage.FULLIMAGE, directory)
        }
    }

    @Test
    fun unpacksAStandaloneImageFromTheArchiveBuildPyWrites() {
        val mode = ByteArray(300_000) { (it % 251).toByte() }
        val longName = "X".repeat(140) + ".elf"
        // Python's tarfile stores a name this long in a PAX record, like any build.py name past 100 characters
        val archive = pythonArchive(listOf(longName to ByteArray(700) { 1 }, "LF_SAMYRUN.elf" to mode))
        val bundle = testBundle(FirmwareManifest.parse(manifest), mapOf("rdv4-bt/standalone.tar.xz" to archive))
        val directory = temp.newFolder("standalone")
        val image = bundle.extractStandalone("rdv4-bt", "LF_SAMYRUN", directory)
        assertArrayEquals(mode, image.readBytes())
        assertEquals("rdv4-bt-LF_SAMYRUN.elf", image.name)
        assertFails("This build has no HF_BOG image for rdv4-bt.") {
            bundle.extractStandalone("rdv4-bt", "HF_BOG", directory)
        }
        assertFails("This build has no standalone images for rdv4.") {
            bundle.extractStandalone("rdv4", "LF_SAMYRUN", directory)
        }
    }

    @Test
    fun aCutOffArchiveLeavesNoImageBehind() {
        val archive = pythonArchive(listOf("HF_BOG.elf" to ByteArray(200_000) { (it * 31).toByte() }))
        val bundle = testBundle(
            FirmwareManifest.parse(manifest),
            mapOf("rdv4-bt/standalone.tar.xz" to archive.copyOf(archive.size / 2))
        )
        val directory = temp.newFolder("cut")
        try {
            bundle.extractStandalone("rdv4-bt", "HF_BOG", directory)
            fail("a cut off archive was accepted")
        } catch (_: IOException) {
            assertTrue(directory.listFiles().isNullOrEmpty())
        }
    }

    private fun assertFails(message: String, block: () -> Unit) {
        try {
            block()
            fail("expected: $message")
        } catch (e: IOException) {
            assertEquals(message, e.message)
        }
    }

    // the same tarfile calls native/build.py makes
    private fun pythonArchive(entries: List<Pair<String, ByteArray>>): ByteArray {
        val directory = temp.newFolder()
        val out = File(directory, "standalone.tar.xz")
        val arguments = entries.mapIndexed { index, (name, data) ->
            val file = File(directory, "entry$index").apply { writeBytes(data) }
            listOf(name, file.path)
        }.flatten()
        val script = """
            import sys, tarfile
            with tarfile.open(sys.argv[1], "w:xz", preset=9) as t:
                for name, path in zip(sys.argv[2::2], sys.argv[3::2]):
                    info = tarfile.TarInfo(name)
                    with open(path, "rb") as f:
                        data = f.read()
                    info.size = len(data)
                    with open(path, "rb") as f:
                        t.addfile(info, f)
        """.trimIndent()
        val process = ProcessBuilder(listOf("python3", "-I", "-c", script, out.path) + arguments)
            .redirectErrorStream(true).start()
        val log = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { log }
        return out.readBytes()
    }
}
