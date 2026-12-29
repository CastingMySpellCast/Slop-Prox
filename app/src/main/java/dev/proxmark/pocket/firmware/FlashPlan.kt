package dev.proxmark.pocket.firmware

import android.content.Context
import java.io.File
import java.io.IOException

/** What pm3-flash-fullimage, pm3-flash-bootrom and pm3-flash-all write. */
enum class FlashParts(val title: String, val script: String, val images: List<FirmwareImage>) {
    FULLIMAGE("Full image", "pm3-flash-fullimage", listOf(FirmwareImage.FULLIMAGE)),
    BOOTROM("Bootrom", "pm3-flash-bootrom", listOf(FirmwareImage.BOOTROM)),
    ALL("Bootrom and full image", "pm3-flash-all", listOf(FirmwareImage.BOOTROM, FirmwareImage.FULLIMAGE))
}

/** The flasher's options. */
data class FlashOptions(
    /** `--unlock-bootloader`, needed to write the bootrom. */
    val unlockBootloader: Boolean = false,
    /** `--force`: write an image built from other sources than the client. */
    val force: Boolean = false,
    /** `--no-fpga`, Proxmark5. */
    val skipFpga: Boolean = false,
    /** `--no-bwm`, Proxmark5. */
    val skipBwm: Boolean = false
)

/** What is to be written. */
sealed interface FlashSource {
    data class Bundled(val platform: String, val parts: FlashParts = FlashParts.FULLIMAGE) : FlashSource

    /** The full image with one standalone mode built in. */
    data class Standalone(val platform: String, val mode: String) : FlashSource

    /** The user's own images, checked and staged by [stageImages]. */
    data class Files(val images: List<StagedImage>) : FlashSource
}

/** One flash as the user asked for it, kept so that a failed one can be changed and run again. */
data class FlashJob(
    val source: FlashSource,
    val options: FlashOptions = FlashOptions(),
    val target: FirmwareTarget = FirmwareTarget.Current,
    /** Only used when [target] is the connected reader and it was reached over the network. */
    val tcpHost: String = "",
    val tcpPort: Int = DEFAULT_TCP_PORT
) {
    val platform: String?
        get() = when (source) {
            is FlashSource.Bundled -> source.platform
            is FlashSource.Standalone -> source.platform
            is FlashSource.Files -> null
        }

    /**
     * The job that [step] proposes instead of this one, or null when the step is
     * something else than flashing again. It still has to be confirmed.
     */
    fun after(step: NextStep): FlashJob? = when (step) {
        NextStep.RETRY -> this
        NextStep.FORCE -> copy(options = options.copy(force = true))
        NextStep.UNLOCK_BOOTLOADER -> copy(options = options.copy(unlockBootloader = true))
        NextStep.SKIP_UPGRADES -> copy(options = options.copy(skipFpga = true, skipBwm = true))
        NextStep.FLASH_FULLIMAGE -> platform?.let {
            copy(
                source = FlashSource.Bundled(it, FlashParts.FULLIMAGE),
                options = options.copy(unlockBootloader = false, force = false)
            )
        }
        NextStep.USE_USB -> copy(target = FirmwareTarget.Current)
        // over Bluetooth or the network the bootrom that needs replacing cannot be written
        NextStep.FLASH_BOOTROM -> platform?.let {
            copy(
                source = FlashSource.Bundled(it, FlashParts.BOOTROM),
                options = options.copy(unlockBootloader = true, force = false),
                target = if (target is FirmwareTarget.Usb) target else FirmwareTarget.Current
            )
        }
        else -> null
    }

    companion object {
        const val DEFAULT_TCP_PORT = 18888
    }
}

/** The platform flashed last, which tells readers apart that look alike to the app. */
object FirmwarePreferences {
    private const val KEY = "firmware_platform"

    private fun prefs(context: Context) = context.getSharedPreferences("pocket", Context.MODE_PRIVATE)

    fun lastPlatform(context: Context): String? = prefs(context).getString(KEY, null)

    fun setLastPlatform(context: Context, platform: String) {
        prefs(context).edit().putString(KEY, platform).apply()
    }

    private const val BOOTROM_AT_RISK = "firmware_bootrom_at_risk"

    /** Whether a bootrom write was started and nothing has shown since that the reader is whole. */
    fun bootromAtRisk(context: Context): Boolean = prefs(context).getBoolean(BOOTROM_AT_RISK, false)

    private const val BOOTROM_CLIENT = "bootrom_at_risk_icopyx"

    /** Whether the iCopy-X client was writing the bootrom that is at risk. */
    fun bootromClientICopyX(context: Context): Boolean = prefs(context).getBoolean(BOOTROM_CLIENT, false)

    fun setBootromClient(context: Context, iCopyX: Boolean) {
        prefs(context).edit().putBoolean(BOOTROM_CLIENT, iCopyX).commit()
    }

    private const val BOOTROM_QUESTION = "bootrom_at_risk_question"

    /** The "same reader?" question still to be answered, with what else to say, or null. */
    fun bootromQuestion(context: Context): String? = prefs(context).getString(BOOTROM_QUESTION, null)

    fun setBootromQuestion(context: Context, question: String?) {
        prefs(context).edit().putString(BOOTROM_QUESTION, question).commit()
    }

    // written through at once: the app may be closed the next moment
    fun setBootromAtRisk(context: Context, atRisk: Boolean) {
        if (atRisk != bootromAtRisk(context)) prefs(context).edit().putBoolean(BOOTROM_AT_RISK, atRisk).commit()
    }
}

/** What would happen if [job] ran now, for the button and its confirmation. */
data class FlashPlan(
    val job: FlashJob,
    val title: String,
    val images: List<String>,
    /** Shown in the confirmation. */
    val warnings: List<String>,
    /** Why it cannot be flashed as it is, with what to change; null when it can. */
    val blocker: String?
)

object FirmwarePlanner {
    const val BOOTROM_UNFINISHED_BLOCKER =
        "Writing the start-up code (bootrom) did not finish. Repair it before anything else: " +
            "keep the reader plugged in and tap Repair start-up code on the Firmware page. " +
            "If this is another reader, tap This is another reader there."

    /** flash.h FLASH_MAX_FILES */
    const val MAX_FILES = 4
    const val ICOPYX = "icopyx"

    private const val BOOTROM_WARNING =
        "Writing the bootrom: if it is interrupted or the file is wrong, only a JTAG programmer can repair the reader."
    private const val WIRELESS_WARNING =
        "Flashing over Bluetooth or the network only works on a Proxmark5 with its wireless module. " +
            "Other readers stay in their bootloader until you use USB."
    private const val FORCE_WARNING = "Force skips the check that the image was built from the same sources as the app."

    /**
     * [wireless] is whether the job reaches the reader over Bluetooth or the network.
     * [icopyxBundled] is whether this build has the client iCopy-X readers need.
     */
    fun plan(
        job: FlashJob,
        bundle: FirmwareBundle?,
        traits: ReaderTraits,
        wireless: Boolean,
        icopyxBundled: Boolean,
        /** The bootrom is half written: nothing else may run before it is written again. */
        bootromAtRisk: Boolean = false
    ): FlashPlan {
        val source = job.source
        val platform = job.platform?.let { bundle?.manifest?.platform(it) }
        val images = when (source) {
            is FlashSource.Bundled -> source.parts.images.map { platform?.file(it) ?: it.file }
            is FlashSource.Standalone -> listOf("${source.mode}.elf")
            is FlashSource.Files -> source.images.map { it.file.name }
        }
        val bootrom = when (source) {
            is FlashSource.Bundled -> FirmwareImage.BOOTROM in source.parts.images
            is FlashSource.Standalone -> false
            is FlashSource.Files -> source.images.any { it.elf.writesBootloader }
        }
        val name = platform?.name ?: job.platform
        val title = when (source) {
            is FlashSource.Bundled -> "Flash $name?"
            is FlashSource.Standalone -> "Flash ${source.mode} on $name?"
            is FlashSource.Files -> "Flash your firmware?"
        }
        val warnings = buildList {
            platform?.let { addAll(PlatformAdvisor.warnings(it, traits)) }
            if (source is FlashSource.Standalone) {
                platform?.standalone?.firstOrNull { it.name == source.mode }?.warning?.let(::add)
            }
            if (source is FlashSource.Files && traits.connected) {
                val own = if (traits.isPm5) ElfImage.Chip.AT32 else ElfImage.Chip.AT91
                source.images.filter { it.elf.chip != null && it.elf.chip != own }.forEach {
                    add("${it.file.name} is for a ${it.elf.chip!!.label}; this reader is a ${own.label}, so the flasher refuses it.")
                }
            }
            if (wireless && !(traits.connected && traits.isPm5)) add(WIRELESS_WARNING)
            if (bootrom) add(BOOTROM_WARNING)
            if (job.options.force) add(FORCE_WARNING)
        }
        // every other job ends in a reset, which would start the half-written code
        val repair = BOOTROM_UNFINISHED_BLOCKER.takeIf { bootromAtRisk && !bootrom }
        return FlashPlan(job, title, images, warnings, repair ?: blocker(job, bundle, platform, bootrom, icopyxBundled))
    }

    private fun blocker(
        job: FlashJob,
        bundle: FirmwareBundle?,
        platform: FirmwarePlatform?,
        bootrom: Boolean,
        icopyxBundled: Boolean
    ): String? {
        val source = job.source
        if (source is FlashSource.Files) {
            if (source.images.isEmpty()) return "Choose the .elf files to flash."
            if (source.images.size > MAX_FILES) return "The flasher takes at most $MAX_FILES files at once."
        } else {
            if (bundle == null) return "This build has no bundled firmware. Choose your own .elf files."
            if (platform == null) return "Choose your hardware: this build has no firmware for ${job.platform}."
            if (platform.id == ICOPYX && !icopyxBundled) return "This build lacks the iCopy-X client that flashes this hardware."
        }
        when (source) {
            is FlashSource.Bundled -> source.parts.images.firstOrNull { !bundle!!.has(platform!!.id, it) }?.let {
                return "This build has no ${platform!!.file(it)} for ${platform.name}."
            }
            is FlashSource.Standalone -> if (platform!!.standalone.none { it.name == source.mode }) {
                val why = platform.unavailable.firstOrNull { it.name == source.mode }?.reason
                return "This build has no ${source.mode} image for ${platform.name}" +
                    (why?.let { ": $it." } ?: ".")
            }
            is FlashSource.Files -> {}
        }
        if (bootrom && !job.options.unlockBootloader) return "Writing the bootrom needs Unlock bootloader."
        return null
    }

    /**
     * Which client flashes: the iCopy-X one for its hardware, the standard one for any
     * other platform, or null for the one the user selected (their own files).
     */
    fun clientFor(platform: String?, icopyxSelected: Boolean): Boolean? = when {
        platform == ICOPYX -> true
        platform != null && icopyxSelected -> false
        else -> null
    }

    /** The platform's own file name for [image], which the manifest may give. */
    private fun FirmwarePlatform.file(image: FirmwareImage): String = files[image] ?: image.file

    /** The files to flash. Bundled images are unpacked into [directory], which is emptied first. */
    @Throws(IOException::class)
    fun unpack(source: FlashSource, bundle: FirmwareBundle?, directory: File): List<File> {
        if (source is FlashSource.Files) return source.images.map { it.file }
        val firmware = bundle ?: throw IOException("This build has no bundled firmware.")
        directory.deleteRecursively()
        return when (source) {
            is FlashSource.Bundled -> source.parts.images.map { firmware.extract(source.platform, it, directory) }
            is FlashSource.Standalone -> listOf(firmware.extractStandalone(source.platform, source.mode, directory))
            is FlashSource.Files -> emptyList()
        }
    }
}
