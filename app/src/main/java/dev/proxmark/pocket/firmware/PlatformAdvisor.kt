package dev.proxmark.pocket.firmware

import dev.proxmark.pocket.nativebridge.Pm3Capabilities
import dev.proxmark.pocket.terminal.AnsiParser

/** What the app knows about the reader in front of it, from the connection and `hw version`. */
data class ReaderTraits(
    val connected: Boolean = false,
    val isPm5: Boolean = false,
    val isRdv4: Boolean = false,
    val hasBwm: Boolean = false,
    val hasBtAddon: Boolean = false,
    val hasFlash: Boolean = false,
    val hasSmartcard: Boolean = false,
    /** ARM flash in KiB, when `hw version` told it. */
    val flashKb: Int? = null,
    val fpga: Fpga? = null,
    val bootromVersion: String? = null,
    val osVersion: String? = null
) {
    /** FPGAs that need their own firmware build. */
    enum class Fpga { ULTIMATE, ICOPYX }
}

/** Whether the reader runs the firmware this app bundles. */
enum class ReaderFirmware { UNKNOWN, BUNDLED, OTHER }

/** Picks and checks a firmware platform of native/build.py for the reader. */
object PlatformAdvisor {
    private val BOOTROM = Regex("""^\s*Bootrom\.+\s*(\S.*?)\s*$""", RegexOption.MULTILINE)
    private val OS = Regex("""^\s*OS\.+\s*(\S.*?)\s*$""", RegexOption.MULTILINE)
    private val BT_ADDON = Regex("""FPC USART for BT add-on\.+\s*present""")
    private val FLASH_SIZE = Regex("""(?:Embedded flash memory|Nonvolatile Program Memory Size:)\s*(\d+)\s*K""")
    private const val ULTIMATE = "ultimate"

    fun traits(
        connected: Boolean,
        isPm5: Boolean,
        capabilities: Pm3Capabilities?,
        hwVersion: String?,
        bluetoothClassic: Boolean
    ): ReaderTraits {
        if (!connected) return ReaderTraits()
        val text = hwVersion?.let(AnsiParser::stripAnsi).orEmpty()
        val pm5 = isPm5 || capabilities?.isPm5 == true
        return ReaderTraits(
            connected = true,
            isPm5 = pm5,
            isRdv4 = !pm5 && capabilities?.isRdv4 == true,
            hasBwm = capabilities?.hasBwm == true,
            // Bluetooth Classic to a Proxmark3 is the BT add-on
            hasBtAddon = !pm5 && (capabilities?.viaFpc == true || bluetoothClassic || BT_ADDON.containsMatchIn(text)),
            hasFlash = capabilities?.hasFlash == true,
            hasSmartcard = capabilities?.hasSmartcard == true,
            flashKb = FLASH_SIZE.find(text)?.groupValues?.get(1)?.toIntOrNull(),
            fpga = when {
                "fpga_icopyx" in text -> ReaderTraits.Fpga.ICOPYX
                "fpga_pm3_ult" in text -> ReaderTraits.Fpga.ULTIMATE
                else -> null
            },
            bootromVersion = BOOTROM.find(text)?.groupValues?.get(1),
            osVersion = OS.find(text)?.groupValues?.get(1)
        )
    }

    /** [bundled] is the manifest's version, which `hw version` repeats for the same build. */
    fun readerFirmware(traits: ReaderTraits, bundled: String?): ReaderFirmware {
        val running = traits.osVersion
        return when {
            bundled.isNullOrBlank() || running == null -> ReaderFirmware.UNKNOWN
            running == bundled || running.startsWith("$bundled ") -> ReaderFirmware.BUNDLED
            else -> ReaderFirmware.OTHER
        }
    }

    /**
     * The platform to preselect, or null when the reader does not tell. [remembered]
     * is the one flashed last, which tells the generic readers apart.
     */
    fun suggest(
        traits: ReaderTraits,
        platforms: List<FirmwarePlatform>,
        icopyxClient: Boolean,
        remembered: String?
    ): String? {
        val byId = platforms.associateBy { it.id }
        val last = byId[remembered]
        fun only(id: String) = id.takeIf { it in byId }
        return when {
            // the iCS Decoder module is not reported, so only the build flashed last knows of it
            traits.isPm5 -> last?.takeIf {
                it.isPm5 && ("bwm" in it.id) == traits.hasBwm && (!traits.hasSmartcard || "smartcard" in it.id)
            }?.id ?: run {
                val modules = listOfNotNull("bwm".takeIf { traits.hasBwm }, "smartcard".takeIf { traits.hasSmartcard })
                only((listOf("pm5") + modules).joinToString("-")) ?: only(if (traits.hasBwm) "pm5-bwm" else "pm5")
            }
            traits.isRdv4 -> only(if (traits.hasBtAddon) "rdv4-bt" else "rdv4")
            icopyxClient || traits.fpga == ReaderTraits.Fpga.ICOPYX -> only(FirmwarePlanner.ICOPYX)
            traits.fpga == ReaderTraits.Fpga.ULTIMATE -> only(ULTIMATE)
            !traits.connected -> last?.id
            traits.flashKb == 256 -> last?.takeIf { isGeneric(it) && it.flashKb == 256 }?.id ?: only("generic-256")
            last != null && isGeneric(last) && fits(last, traits) -> last.id
            else -> {
                val mods = listOfNotNull("flash".takeIf { traits.hasFlash }, "smartcard".takeIf { traits.hasSmartcard })
                only((listOf("generic") + mods).joinToString("-")) ?: only("generic")
            }
        }
    }

    /**
     * Whether [suggested] is known to fit. Generic boards and the Easy report the same, so a
     * guess between them is for the user to confirm.
     */
    fun isCertain(traits: ReaderTraits, suggested: String?, remembered: String?): Boolean =
        suggested != null && (traits.isPm5 || traits.isRdv4 || suggested == remembered ||
            suggested == FirmwarePlanner.ICOPYX || suggested == ULTIMATE)

    // the boards that are told apart only by what the user picked before
    private fun isGeneric(platform: FirmwarePlatform) =
        !platform.isPm5 && !platform.isRdv4 && platform.id != FirmwarePlanner.ICOPYX

    // whether the build still covers what the reader reports
    private fun fits(platform: FirmwarePlatform, traits: ReaderTraits) =
        (traits.flashKb == null || platform.flashKb >= 512) &&
            (!traits.hasFlash || platform.hasSpiFlash) &&
            (!traits.hasSmartcard || platform.hasSmartcard)

    /** Why flashing [platform] on this reader may be wrong. */
    fun warnings(platform: FirmwarePlatform, traits: ReaderTraits): List<String> = buildList {
        platform.warning?.let(::add)
        if (traits.connected) {
            if (traits.isPm5 && !platform.isPm5) add("This reader is a Proxmark5; the flasher refuses Proxmark3 images.")
            if (!traits.isPm5 && platform.isPm5) add("This reader is not a Proxmark5.")
            if (traits.isRdv4 && !platform.isRdv4 && !platform.isPm5) {
                add("This reader runs RDV4 firmware. This image drops external flash and smartcard support.")
            }
            if (!traits.isRdv4 && !traits.isPm5 && platform.isRdv4) add("This reader does not report RDV4 hardware.")
            if (platform.isRdv4 && !platform.hasBtAddon && traits.hasBtAddon) {
                add("Without the Blue Shark build, Bluetooth stops working after flashing.")
            }
            if (platform.isRdv4 && platform.hasBtAddon && traits.isRdv4 && !traits.hasBtAddon) {
                add("This build expects the Blue Shark add-on.")
            }
            if (traits.isPm5 && platform.isPm5 && traits.hasSmartcard && !platform.hasSmartcard) {
                add("This image leaves the reader's smart card slot unused.")
            }
            if (!traits.isRdv4 && !traits.isPm5 && !platform.isPm5) {
                if (traits.hasFlash && !platform.hasSpiFlash) add("This image leaves the reader's added flash unused.")
                if (traits.hasSmartcard && !platform.hasSmartcard) add("This image leaves the reader's smart card slot unused.")
            }
            if (traits.flashKb == 256 && platform.flashKb > 256 && !platform.isPm5) {
                add("This reader has 256K of flash; only a 256K build fits it.")
            }
            if (platform.flashKb == 256 && traits.flashKb == 512) {
                add("This reader has 512K of flash; the 256K build leaves out LF and other features.")
            }
        }
        if (platform.id == FirmwarePlanner.ICOPYX && traits.fpga != ReaderTraits.Fpga.ICOPYX) {
            add("Only for the iCopy-X, which has a different FPGA.")
        }
        if (platform.id == ULTIMATE && traits.fpga != ReaderTraits.Fpga.ULTIMATE) {
            add("Only for the Proxmark3 Ultimate, which has a different FPGA.")
        }
    }
}
