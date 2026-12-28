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
    /** ARM flash in KiB, when `hw version` told it. */
    val flashKb: Int? = null,
    val fpga: Fpga? = null,
    val bootromVersion: String? = null,
    val osVersion: String? = null
) {
    /** FPGAs that need their own firmware build. */
    enum class Fpga { ULTIMATE, ICOPYX }
}

/** Picks and checks a firmware platform of native/build.py for the reader. */
object PlatformAdvisor {
    private val BOOTROM = Regex("""^\s*Bootrom\.+\s*(\S.*?)\s*$""", RegexOption.MULTILINE)
    private val OS = Regex("""^\s*OS\.+\s*(\S.*?)\s*$""", RegexOption.MULTILINE)
    private val BT_ADDON = Regex("""FPC USART for BT add-on\.+\s*present""")
    private val FLASH_SIZE = Regex("""(?:Embedded flash memory|Nonvolatile Program Memory Size:)\s*(\d+)\s*K""")
    private val GENERIC = setOf("generic", "easy", "ultimate", "generic-256")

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

    /**
     * The platform to preselect, or null when the reader does not tell. [remembered]
     * is the one flashed last, which tells the generic readers apart.
     */
    fun suggest(
        traits: ReaderTraits,
        available: Collection<String>,
        icopyxClient: Boolean,
        remembered: String?
    ): String? {
        val choice = when {
            traits.isPm5 -> if (traits.hasBwm) "pm5-bwm" else "pm5"
            traits.isRdv4 -> if (traits.hasBtAddon) "rdv4-bt" else "rdv4"
            icopyxClient || traits.fpga == ReaderTraits.Fpga.ICOPYX -> "icopyx"
            traits.fpga == ReaderTraits.Fpga.ULTIMATE -> "ultimate"
            !traits.connected -> remembered
            traits.flashKb == 256 -> "generic-256"
            remembered != null && remembered in GENERIC &&
                (remembered != "generic-256" || traits.flashKb == null) -> remembered
            else -> "generic"
        }
        return choice?.takeIf { it in available }
    }

    /** Why flashing [platform] on this reader may be wrong. */
    fun warnings(platform: String, traits: ReaderTraits): List<String> = buildList {
        val pm5 = platform.startsWith("pm5")
        val rdv4 = platform.startsWith("rdv4")
        if (traits.connected) {
            if (traits.isPm5 && !pm5) add("This reader is a Proxmark5; the flasher refuses Proxmark3 images.")
            if (!traits.isPm5 && pm5) add("This reader is not a Proxmark5.")
            if (traits.isRdv4 && !rdv4 && !pm5) {
                add("This reader runs RDV4 firmware. This image drops external flash and smartcard support.")
            }
            if (!traits.isRdv4 && !traits.isPm5 && rdv4) add("This reader does not report RDV4 hardware.")
            if (platform == "rdv4" && traits.hasBtAddon) {
                add("Without the Blue Shark build, Bluetooth stops working after flashing.")
            }
            if (platform == "rdv4-bt" && traits.isRdv4 && !traits.hasBtAddon) {
                add("This build expects the Blue Shark add-on.")
            }
            if (traits.flashKb == 256 && platform != "generic-256" && !pm5) {
                add("This reader has 256K of flash; only the 256K build is made for it.")
            }
            if (platform == "generic-256" && traits.flashKb == 512) {
                add("This reader has 512K of flash; the 256K build leaves out LF and other features.")
            }
        }
        if (platform == "icopyx" && traits.fpga != ReaderTraits.Fpga.ICOPYX) {
            add("Only for the iCopy-X, which has a different FPGA.")
        }
        if (platform == "ultimate" && traits.fpga != ReaderTraits.Fpga.ULTIMATE) {
            add("Only for the Proxmark3 Ultimate, which has a different FPGA.")
        }
    }
}
