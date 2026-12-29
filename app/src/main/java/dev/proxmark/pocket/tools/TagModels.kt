package dev.proxmark.pocket.tools

enum class TagFrequency(val label: String, val antennaHint: String) {
    HF_13_56("HF · 13.56 MHz", "HF (flat) antenna"),
    LF_125("LF · 125 kHz", "LF (coil) antenna"),
    LF_134("LF · 134 kHz", "LF (coil) antenna")
}

enum class TagFamily(val label: String) {
    MIFARE_CLASSIC("MIFARE Classic"),
    NTAG_ULTRALIGHT("NTAG / Ultralight"),
    DESFIRE("MIFARE DESFire"),
    MIFARE_PLUS("MIFARE Plus"),
    ISO14443A_OTHER("ISO 14443-A"),
    ISO14443B("ISO 14443-B"),
    ISO15693("ISO 15693"),
    ICLASS("HID iCLASS"),
    FELICA("FeliCa"),
    EM410X("EM410x"),
    HID_PROX("HID Prox"),
    AWID("AWID"),
    INDALA("Indala"),
    IOPROX("IOProx"),
    PARADOX("Paradox"),
    PYRAMID("Pyramid"),
    VIKING("Viking"),
    FDXB("FDX-B"),
    T55XX("T55xx Rewritable"),

    // the other families `lf search` identifies
    ELECTRA("Electra"),
    AVID("AVID"),
    DESTRON("FDX-A Destron"),
    GALLAGHER("Gallagher"),
    NORALSY("Noralsy"),
    PRESCO("Presco"),
    SECURAKEY("Securakey"),
    VISA2000("Visa2000"),
    JABLOTRON("Jablotron"),
    GPROXII("G-Prox II"),
    NEDAP("Nedap"),
    PAC("PAC/Stanley"),
    WATCHNET("WatchNET"),
    ICT("ICT"),
    IDTECK("Idteck"),
    KERI("KERI"),
    NEXWATCH("NexWatch"),
    TROVAN("Trovan"),
    COTAG("COTAG"),
    PAXTON("Paxton"),
    MOTOROLA("Motorola FlexPass"),
    EM4X50("EM4x50"),
    EM4X05("EM4x05 / EM4x69"),
    EM4X70("EM4x70"),
    HITAG("Hitag"),

    // the other families `hf search` identifies
    NTAG424("NTAG 424 DNA"),
    EMV("EMV payment card"),
    SEOS("HID SEOS"),
    ST25TA("ST25TA"),
    LEGIC("LEGIC Prime"),
    TOPAZ("Topaz"),
    LTO("LTO-CM"),
    THINFILM("Thinfilm"),
    TEXKOM("TEXKOM"),
    XEROX("Fuji/Xerox"),
    ICTEL("NTT IC Telephone")
}

enum class MagicCardType(val label: String) {
    GEN1A("Gen1A Magic"),
    GEN2_CUID("Gen2 / CUID Magic"),
    GEN3("Gen3 / APDU Magic"),
    GEN4("Gen4 Ultimate Magic"),
    GDM("Gen4 GDM / USCUID Magic")
}

/** Native Android Phone NFC action attached to a guided step (standalone or dual-radio verify). */
enum class PhoneNfcStepKind {
    IDENTIFY_VERIFY,
    DUMP_MIFARE_CLASSIC,
    WRITE_MIFARE_CLASSIC,
    DUMP_NTAG,
    WRITE_NTAG,
    PROBE_DESFIRE_EMV,
    DUMP_ISO15693,
    OPEN_VAULT_DUMP
}

data class DetectedTag(
    val family: TagFamily,
    val frequency: TagFrequency,
    val title: String,
    val summaryBadge: String,
    val uidOrId: String,
    val fields: List<Pair<String, String>> = emptyList(),
    val mifareSizeFlag: String? = null, // "--1k", "--2k", "--4k", "--mini"
    val prngStrength: String? = null,   // "Weak", "Static", "Static encrypted", "Hard"
    val magicType: MagicCardType? = null,
    val passwordLocked: Boolean = false,
    val cloneCommand: String? = null,
    val simCommand: String? = null,
    val rawHex: String? = null,
    /** 8 hex chars, once `lf t55xx chk` has found it. */
    val t55xxPassword: String? = null,
    /** Command that reads this kind of tag again, used to check a copy. */
    val readCommand: String? = null,
    /** Command that shows more about this tag. */
    val infoCommand: String? = null,
    /** The blank [cloneCommand] writes onto. */
    val cloneTarget: String = "T5577",
    /** Applications a 14443-4 card answered to in `hf search`, e.g. "EMV", "eMRTD". */
    val applications: List<String> = emptyList(),
    /** Chip `lf search` identified the LF tag as, e.g. "T55xx". */
    val chipset: String? = null,
    /** How many tags `hf 14a info` found. This one is the first of them. */
    val tagsInField: Int = 1
)

data class HfDumpArtifact(
    val family: TagFamily,
    val title: String,
    val uidOrId: String,
    val dumpFile: String,
    val keyFile: String? = null,
    val mifareSizeFlag: String? = null
)

data class NextStepAction(
    val id: String,
    val stepBadge: String,
    val title: String,
    val subtitle: String,
    val command: String,
    val placementPrompt: String? = null,
    val isPrimary: Boolean = false,
    val isDestructive: Boolean = false,
    val phoneNfcKind: PhoneNfcStepKind? = null,
    val fileArg: String? = null,
    /** The risk the confirmation names, for a step that is not a plain write. */
    val warning: String? = null,
    /** The card on the antenna has to be taken off and another one put there first. */
    val swapsCard: Boolean = false
) {
    /** A read that asks first, because its dump takes the place of the saved one. */
    val readsCard: Boolean
        get() = id == "mf_step1_autopwn" || id == "mf_step1_csave" || id == "mfu_dump" ||
            id == "phone_mfc_dump" || id == "phone_ntag_dump"

    /** Whether the app asks before running it. A phone write is confirmed by the Phone NFC sheet instead. */
    val asksFirst: Boolean get() = isDestructive && (phoneNfcKind == null || readsCard)

    /** What the button that writes says. It asks for a swap only where one is needed. */
    val writeLabel: String
        get() = when {
            readsCard -> "Read This Card"
            phoneNfcKind != null -> "Tap Card to Write"
            id == "t55_chk_pwd" -> "Check Passwords"
            swapsCard -> "Swap Card & Write"
            "wipe" in id -> "Erase This Card"
            else -> "Write to This Card"
        }

    /** False for a step that works on a saved file or a captured signal. */
    val needsReader: Boolean
        get() = phoneNfcKind == null && offlineCommands.none { command.startsWith(it) }

    private companion object {
        val offlineCommands = listOf(
            "data ", "wiegand ", "nfc decode", "hf mf view", "hf 15 view", "hf iclass view", "hf legic view",
            "hf topaz view", "hf iclass loclass", "lf search -1", "trace "
        )
    }
}

enum class VerifyOutcome { MATCH, MISMATCH, NOTHING_READ }

/** [wrote] was written, and reading the card back gave [read], or nothing. */
data class VerifyResult(val outcome: VerifyOutcome, val wrote: String, val read: String? = null)

/** What the client says about trying passwords on a T55x7. */
const val T55XX_CHK_WARNING = "Trying passwords can brick a T55x7 that has no password set."


data class DeviceCapabilities(
    val isPm5: Boolean = false,
    val hasRdv4Flash: Boolean = false,
    val hasRdv4Smartcard: Boolean = false,
    val checkedRdv4Addons: Boolean = false,
    val detected: Boolean = false
)

data class WorkflowContext(
    val detectedTag: DetectedTag? = null,
    val lastCloneableLfTag: DetectedTag? = null,
    val lastHfDump: HfDumpArtifact? = null,
    /** A write ran since [lastHfDump] was read: a card with its ID may now be the copy, or half of one. */
    val writtenSinceDump: Boolean = false,
    val lastDumpFile: String? = null,
    /** Name of a dump of an EV1 1K card (1152 bytes), which some writes cannot take. */
    val ev1Dump: String? = null,
    val lastKeyFile: String? = null,
    /** What `hf iclass sim -t 2` saved for loclass: a reader's MACs, which are not a card's dump. */
    val lastMacCapture: String? = null,
    val lastTraceProtocol: String? = null,
    val hasRawLfSamples: Boolean = false,
    val lastWriteSucceeded: Boolean = false,
    val lastCommand: String? = null,
    val capabilities: DeviceCapabilities = DeviceCapabilities(),
    /** The card a write copied, kept until the copy has been read back and compared with it. */
    val expected: DetectedTag? = null,
    /** How the last read-back compared, and what it read. */
    val verify: VerifyResult? = null,
    /** The last scan found no card, so none is shown as being on the antenna. */
    val scanMissed: Boolean = false,
    /** A read saved files of another card than the one shown, which was then dropped. */
    val otherCardUid: String? = null
    // A found T55xx password lives on DetectedTag.t55xxPassword instead of here: it is set fresh
    // on every parse, so it can never go stale the way a separate field tracked across turns would.
) {
    fun nextSteps(connected: Boolean = true, hasNfc: Boolean = true): List<NextStepAction> =
        TagWorkflowEngine.suggestNextSteps(this, connected, hasNfc)
}
