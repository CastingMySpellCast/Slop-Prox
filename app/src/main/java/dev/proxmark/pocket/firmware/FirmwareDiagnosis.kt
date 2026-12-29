package dev.proxmark.pocket.firmware

import dev.proxmark.pocket.nativebridge.FIRMWARE_MISMATCH
import dev.proxmark.pocket.terminal.AnsiParser

/**
 * What the screen can offer after a flash, reboot or backup: "if this happened,
 * then that". [FlashJob.after] turns the flashing ones into the job to confirm.
 */
enum class NextStep(val label: String) {
    CONNECT("Connect"),
    FLASH("Flash firmware"),
    FLASH_FULLIMAGE("Flash the firmware now"),
    START_STANDALONE("Start the standalone mode"),
    SHARE_BACKUP("Share the backup"),
    RETRY("Try again"),
    FORCE("Flash anyway"),
    UNLOCK_BOOTLOADER("Allow bootrom writes"),
    FLASH_BOOTROM("Flash the bootrom first"),
    SKIP_UPGRADES("Skip FPGA and BWM updates"),
    USE_USB("Use USB"),
    CHOOSE_IMAGE("Choose another image"),
    PRESS_BUTTON("Press the reader's button")
}

/** Why a job failed and how to go on. */
data class FirmwareAdvice(val problem: String, val remedy: String, val next: List<NextStep>) {
    val message: String get() = "$problem $remedy"
}

/** Reads the messages of the client's flasher (client/src/flash.c and proxmark3.c). */
object FirmwareDiagnosis {
    private class Rule(
        /** Any of these in a line. */
        val marks: List<String>,
        /** And this somewhere in the output, when set. */
        val also: String? = null,
        val advice: (reason: String) -> FirmwareAdvice
    )

    private fun rule(vararg marks: String, problem: String, remedy: String, next: List<NextStep>, also: String? = null) =
        Rule(marks.toList(), also) { FirmwareAdvice(problem, remedy, next) }

    // a file the flasher rejects before it touches the reader, quoting why
    private val BAD_FILE = listOf(
        "No version information, this file can't be flashed", "Not an ELF file or wrong ELF type",
        "ELF is not executable", "Wrong ELF architecture", "ELF has no PHDRs",
        "Either the ELF file or this code is made of fail", "ELF file is truncated or damaged",
        "Could not open file"
    )

    // the first match wins, so causes come before the messages that follow from them
    private val rules = listOf(
        rule(
            "cannot flash over a wireless link",
            problem = "This reader's bootloader cannot be flashed over Bluetooth or the network. Nothing was written.",
            remedy = "Plug it in by USB and flash the bootrom once. A Proxmark5 with its wireless module can be flashed wirelessly after that.",
            next = listOf(NextStep.USE_USB, NextStep.FLASH_BOOTROM)
        ),
        // flash.c prints this for any timeout over a wireless link, not only for an old bootrom
        rule(
            "Wireless bootrom is not talking BWM",
            problem = "The bootloader did not answer over Bluetooth or the network. Nothing was written.",
            remedy = "Try again close to the reader. If it keeps happening, plug it in by USB and flash it there.",
            next = listOf(NextStep.RETRY, NextStep.USE_USB)
        ),
        rule(
            "bootloader writes are not enabled",
            problem = "The file writes the bootrom, which is locked. Nothing was written.",
            remedy = "Allow bootrom writes to flash it.",
            next = listOf(NextStep.UNLOCK_BOOTLOADER)
        ),
        Rule(BAD_FILE) { reason ->
            FirmwareAdvice(
                "A file is not a usable firmware image ($reason). Nothing was written.",
                "Choose a bootrom.elf or fullimage.elf built for this reader.",
                listOf(NextStep.CHOOSE_IMAGE)
            )
        },
        rule(
            "You can force flashing this firmware",
            problem = "This firmware was built from other sources than the app. Nothing was written.",
            remedy = "Flash the firmware bundled with the app, or force this one if you know it fits.",
            next = listOf(NextStep.FLASH, NextStep.CHOOSE_IMAGE, NextStep.FORCE)
        ),
        rule(
            "not applicable to the currently connected device",
            problem = "The image is for the other chip: Proxmark3 and Proxmark5 images are not interchangeable. Nothing was written.",
            remedy = "Choose the images for this reader.",
            next = listOf(NextStep.CHOOSE_IMAGE)
        ),
        // the bootloader warns on every flash; only an image past 256K then fails like this
        rule(
            "does not support writing above 256k",
            problem = "The reader's old bootloader can only write 256K and the image is larger. Nothing was written.",
            remedy = "Flash the bootrom alone first, then the full image.",
            next = listOf(NextStep.FLASH_BOOTROM),
            also = "PHDR is not contained in Flash"
        ),
        rule(
            "PHDR is not contained in Flash", "Firmware is probably too big", "outside of flash bounds",
            problem = "The image does not fit this reader's flash. Nothing was written.",
            remedy = "Choose the images for this hardware. A reader with 256K needs a 256K build.",
            next = listOf(NextStep.CHOOSE_IMAGE)
        ),
        rule(
            "outside of bootloader bounds",
            problem = "The bootrom file writes outside the bootloader area. Nothing was written.",
            remedy = "Choose a bootrom.elf built for this reader.",
            next = listOf(NextStep.CHOOSE_IMAGE)
        ),
        rule(
            "running the OS, not the bootloader",
            problem = "The reader left its bootloader before it could be written. Nothing was written.",
            remedy = "Try again and leave the button alone.",
            next = listOf(NextStep.RETRY)
        ),
        rule(
            "Main firmware verified, but the",
            problem = "The firmware is written and checked, but the FPGA or wireless module update did not finish.",
            remedy = "Flash it again, or skip those updates.",
            next = listOf(NextStep.RETRY, NextStep.SKIP_UPGRADES)
        ),
        rule(
            "Device rejected the firmware",
            problem = "The bootloader refused the image and stays in bootloader mode.",
            remedy = "Choose the images for this reader. An old bootloader may need the bootrom flashed first.",
            next = listOf(NextStep.CHOOSE_IMAGE, NextStep.FLASH_BOOTROM)
        ),
        rule(
            "Staying in the bootloader",
            problem = "Writing failed partway. The reader stays in its bootloader, so it can be flashed again.",
            // the bootloader starts a half-written firmware unless the button is held
            remedy = "Flash it again now, without unplugging it. If it has lost power or stops answering, " +
                "hold its button while you plug it back in, keep holding, and try again.",
            next = listOf(NextStep.RETRY)
        ),
        rule(
            "Reset not sent",
            problem = "The reader was not told to restart.",
            remedy = "Press its button briefly or replug it.",
            next = listOf(NextStep.PRESS_BUTTON)
        ),
        rule(
            "No reply from bootloader", "No ACK from bootloader",
            problem = "The bootloader did not answer.",
            remedy = "Unplug it, hold its button while you plug it back in, keep holding, and try again.",
            next = listOf(NextStep.PRESS_BUTTON, NextStep.RETRY)
        ),
        rule(
            "Proxmark3 not found",
            problem = "The reader did not come back after restarting into its bootloader.",
            remedy = "Unplug it, hold its button while plugging it back in, and try again.",
            next = listOf(NextStep.RETRY)
        ),
        rule(
            "Could not find Proxmark3 on",
            problem = "The reader could not be reached.",
            remedy = "Check the cable and that the reader is on. A reader that does not start can be put in its bootloader by holding the button while plugging it in.",
            next = listOf(NextStep.RETRY, NextStep.USE_USB)
        ),
        rule(
            "doesn't understand the READ MEM command",
            problem = "This reader's bootloader cannot read the flash back.",
            remedy = "Replug it without pressing the button so the firmware starts, then back up.",
            next = listOf(NextStep.RETRY)
        ),
        rule(
            "Could not get device info", "Couldn't get Proxmark3 state", "Unknown Proxmark3 mode",
            problem = "The reader did not answer.",
            remedy = "Unplug it, hold its button while you plug it back in, keep holding, and try again.",
            next = listOf(NextStep.RETRY)
        ),
        rule(
            "error writing to file", "can't save the file", "file not found or locked",
            problem = "The backup could not be written to storage.",
            remedy = "Free some space and try again.",
            next = listOf(NextStep.RETRY)
        )
    )

    // the ranges flash.c prints as it writes a segment or finds it damaged, and the one byte
    // it names when the read back differs
    private val RANGE = Regex("""(?:failed at 0x([0-9a-fA-F]{8})|0x([0-9a-fA-F]{8})\.\.0x[0-9a-fA-F]{8})""")
    // flash.c's FLASH_START and BOOTLOADER_END, of the AT91 and the AT32
    private val BOOTROM = listOf(0x0010_0000L until 0x0010_2000L, 0x0800_0000L until 0x0800_4000L)

    // cutting the power now could leave a reader that no longer starts at all
    internal val BOOTROM_INTERRUPTED = FirmwareAdvice(
        "Writing the bootrom failed partway. Do not unplug the reader, press its button or close the app.",
        "It is still running its bootloader, so it can be repaired now, but it may not start again " +
            "after losing power. Tap Try again straight away.",
        listOf(NextStep.RETRY)
    )

    /** Whether the last thing written or found wrong was the bootrom. */
    private fun bootromLeftHalfWritten(lines: List<String>): Boolean {
        if (lines.any { "Reset not sent" in it || "Main firmware verified" in it }) return false
        val starts = lines.mapNotNull { line ->
            RANGE.find(line)?.groupValues?.drop(1)?.first { it.isNotEmpty() }?.toLong(16)
        }
        fun inBootrom(address: Long) = BOOTROM.any { address in it }
        // this check names no address, so it may have been the bootrom's, which is checked first
        if (lines.any { "no CRC from bootloader" in it }) return starts.any(::inBootrom)
        return starts.lastOrNull()?.let(::inBootrom) == true
    }

    /** Whether [output] shows the flasher writing the bootrom. */
    fun writesBootrom(output: String): Boolean = RANGE.findAll(output).any { match ->
        val start = match.groupValues[2].takeIf { it.isNotEmpty() }?.toLong(16)
        start != null && BOOTROM.any { start in it }
    }

    /** Null when the output holds no known cause; the engine's own message stands then. */
    fun explain(output: String): FirmwareAdvice? {
        val lines = AnsiParser.stripAnsi(output).lineSequence().map { it.trim() }.toList()
        if (bootromLeftHalfWritten(lines)) return BOOTROM_INTERRUPTED
        for (rule in rules) {
            if (rule.also != null && lines.none { rule.also in it }) continue
            for (line in lines) {
                val mark = rule.marks.firstOrNull { it in line } ?: continue
                return rule.advice(mark)
            }
        }
        return null
    }

    /** True for a connection that failed because the reader needs the app's firmware. */
    // contains, not startsWith: openNetwork/listen wrap the reason as "Could not connect to
    // <endpoint>.\n<reason>", so the mismatch text is never the first thing in controller.error.
    fun needsFlash(error: String?): Boolean = error?.contains(FIRMWARE_MISMATCH) == true
}
