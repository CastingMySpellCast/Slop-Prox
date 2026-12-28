package dev.proxmark.pocket.firmware

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What the flash buttons offer, warn about and refuse. */
class FlashPlanTest {
    @get:Rule val temp = TemporaryFolder()

    private val rdv4 = FirmwarePlatform(
        "rdv4", "Proxmark3 RDV4",
        standalone = listOf(StandaloneMode("HF_BOG", "")),
        unavailable = listOf(UnavailableMode("HF_REBLAY", "needs the Bluetooth add-on"))
    )
    private val icopyx = FirmwarePlatform("icopyx", "iCopy-X")
    private val manifest = FirmwareManifest("v", listOf(rdv4, icopyx))
    private val bundle = testBundle(
        manifest,
        mapOf(
            "rdv4/bootrom.elf" to BOOTROM_ELF,
            "rdv4/fullimage.elf" to FULLIMAGE_ELF,
            "icopyx/fullimage.elf" to FULLIMAGE_ELF
        )
    )
    private val connected = ReaderTraits(connected = true, isRdv4 = true)

    private fun plan(
        source: FlashSource,
        options: FlashOptions = FlashOptions(),
        traits: ReaderTraits = connected,
        wireless: Boolean = false,
        icopyxBundled: Boolean = true,
        firmware: FirmwareBundle? = bundle
    ) = FirmwarePlanner.plan(FlashJob(source, options), firmware, traits, wireless, icopyxBundled)

    private fun files(vararg content: ByteArray) = FlashSource.Files(
        content.mapIndexed { index, data ->
            val file = File(temp.root, "own$index.elf").apply { writeBytes(data) }
            StagedImage(file, ElfImage.inspect(file)!!)
        }
    )

    @Test
    fun theFullImageNeedsNothingElse() {
        val plan = plan(FlashSource.Bundled("rdv4"))
        assertNull(plan.blocker)
        assertEquals("Flash Proxmark3 RDV4?", plan.title)
        assertEquals(listOf("fullimage.elf"), plan.images)
        assertEquals(emptyList<String>(), plan.warnings)
    }

    @Test
    fun theBootromNeedsUnlockingAndWarnsOfJtag() {
        val all = FlashSource.Bundled("rdv4", FlashParts.ALL)
        assertEquals("Writing the bootrom needs Unlock bootloader.", plan(all).blocker)
        val unlocked = plan(all, FlashOptions(unlockBootloader = true))
        assertNull(unlocked.blocker)
        assertEquals(listOf("bootrom.elf", "fullimage.elf"), unlocked.images)
        assertTrue(unlocked.warnings.single().contains("JTAG"))
    }

    @Test
    fun ownFilesAreJudgedByWhereTheyWrite() {
        // the name says nothing: the addresses do
        assertEquals("Writing the bootrom needs Unlock bootloader.", plan(files(BOOTROM_ELF)).blocker)
        assertNull(plan(files(FULLIMAGE_ELF)).blocker)
        assertTrue(plan(files(BOOTROM_ELF), FlashOptions(unlockBootloader = true)).warnings.any { "JTAG" in it })
        val pm5Image = plan(files(testElf(0x0800_4000L to 8)))
        assertTrue(pm5Image.warnings.single().contains("is for a Proxmark5; this reader is a Proxmark3"))
        assertEquals("Choose the .elf files to flash.", plan(FlashSource.Files(emptyList())).blocker)
        val five = files(FULLIMAGE_ELF, FULLIMAGE_ELF, FULLIMAGE_ELF, FULLIMAGE_ELF, FULLIMAGE_ELF)
        assertEquals("The flasher takes at most 4 files at once.", plan(five).blocker)
    }

    @Test
    fun wirelessAndForceAreWarnedAbout() {
        assertTrue(plan(FlashSource.Bundled("rdv4"), wireless = true).warnings.single().contains("Proxmark5"))
        val pm5 = ReaderTraits(connected = true, isPm5 = true)
        assertTrue(plan(FlashSource.Bundled("rdv4"), traits = pm5, wireless = true).warnings.none { "Bluetooth" in it })
        assertTrue(plan(FlashSource.Bundled("rdv4"), FlashOptions(force = true)).warnings.single().startsWith("Force"))
    }

    @Test
    fun saysWhatTheBuildLacks() {
        assertEquals(
            "This build has no bundled firmware. Choose your own .elf files.",
            plan(FlashSource.Bundled("rdv4"), firmware = null).blocker
        )
        assertEquals("Choose your hardware: this build has no firmware for pm5.", plan(FlashSource.Bundled("pm5")).blocker)
        assertEquals(
            "This build has no bootrom.elf for iCopy-X.",
            plan(FlashSource.Bundled("icopyx", FlashParts.BOOTROM), FlashOptions(unlockBootloader = true)).blocker
        )
        assertEquals(
            "This build lacks the iCopy-X client that flashes this hardware.",
            plan(FlashSource.Bundled("icopyx"), icopyxBundled = false).blocker
        )
        assertNull(plan(FlashSource.Standalone("rdv4", "HF_BOG")).blocker)
        assertEquals(
            "This build has no HF_REBLAY image for Proxmark3 RDV4: needs the Bluetooth add-on.",
            plan(FlashSource.Standalone("rdv4", "HF_REBLAY")).blocker
        )
        assertEquals("Flash HF_BOG on Proxmark3 RDV4?", plan(FlashSource.Standalone("rdv4", "HF_BOG")).title)
    }

    @Test
    fun theIcopyxClientFollowsTheHardware() {
        assertEquals(true, FirmwarePlanner.clientFor("icopyx", icopyxSelected = false))
        assertEquals(false, FirmwarePlanner.clientFor("rdv4", icopyxSelected = true))
        assertNull(FirmwarePlanner.clientFor("rdv4", icopyxSelected = false))
        assertNull(FirmwarePlanner.clientFor(null, icopyxSelected = true))
    }

    @Test
    fun aFailedFlashBecomesTheNextJob() {
        val job = FlashJob(
            FlashSource.Standalone("rdv4", "HF_BOG"),
            FlashOptions(skipFpga = false),
            FirmwareTarget.Tcp("10.0.0.2", 18888)
        )
        assertEquals(job, job.after(NextStep.RETRY))
        assertTrue(job.after(NextStep.FORCE)!!.options.force)
        assertTrue(job.after(NextStep.UNLOCK_BOOTLOADER)!!.options.unlockBootloader)
        job.after(NextStep.SKIP_UPGRADES)!!.options.let { assertTrue(it.skipFpga && it.skipBwm) }
        assertEquals(FirmwareTarget.Current, job.after(NextStep.USE_USB)!!.target)
        val bootrom = job.after(NextStep.FLASH_BOOTROM)!!
        assertEquals(FlashSource.Bundled("rdv4", FlashParts.BOOTROM), bootrom.source)
        assertTrue(bootrom.options.unlockBootloader)
        // the job went over the network, the bootrom goes over USB
        assertEquals(FirmwareTarget.Current, bootrom.target)
        // nothing to derive a bootrom from, and other steps are not flashes
        assertNull(FlashJob(files(FULLIMAGE_ELF)).after(NextStep.FLASH_BOOTROM))
        assertNull(job.after(NextStep.CONNECT))
    }

    @Test
    fun unpacksWhatTheSourceNames() {
        val directory = File(temp.root, "cache").apply { mkdirs() }
        File(directory, "stale").writeText("x")
        val unpacked = FirmwarePlanner.unpack(FlashSource.Bundled("rdv4", FlashParts.ALL), bundle, directory)
        assertEquals(listOf("rdv4-bootrom.elf", "rdv4-fullimage.elf"), unpacked.map { it.name })
        assertEquals(unpacked.map { it.name }.sorted(), directory.list()!!.sorted())
        val own = files(FULLIMAGE_ELF)
        assertEquals(own.images.map { it.file }, FirmwarePlanner.unpack(own, null, directory))
    }
}
