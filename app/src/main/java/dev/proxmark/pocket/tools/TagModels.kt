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
    // Additional LF credential families the client can clone/restore/simulate
    // (tools/TagParser.kt detection formats verified against client/src/cmdlf*.c).
    AVID("AVID"),
    DESTRON("FECAVA Destron"),
    ELECTRA("Electra"),
    GALLAGHER("Gallagher"),
    GPROXII("Guardall G-Prox II"),
    ICT("ICT"),
    IDTECK("Idteck"),
    JABLOTRON("Jablotron"),
    KERI("KERI"),
    MOTOROLA("Motorola"),
    NEDAP("Nedap"),
    NEXWATCH("NexWatch"),
    NORALSY("Noralsy"),
    PAC("PAC/Stanley"),
    PAXTON("Paxton Net2"),
    PRESCO("Presco"),
    SECURAKEY("Securakey"),
    VISA2000("Visa2000"),
    WATCHNET("WatchNET"),
    TROVAN("Trovan"),
    // The bare EM4305/4469/4205/4369 chip itself (as opposed to a credential format layered on
    // top of one) — `lf em 4x05 info/dump/restore/wipe`. Verified against cmdlfem4x05.c.
    EM4X05("EM4305/4469")
}

enum class MagicCardType(val label: String) {
    GEN1A("Gen1A Magic"),
    GEN2_CUID("Gen2 / CUID Magic"),
    GEN3("Gen3 / APDU Magic"),
    GEN4("Gen4 Ultimate Magic")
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
    val prngStrength: String? = null,   // "Weak", "Static", "Hard"
    val magicType: MagicCardType? = null,
    val passwordLocked: Boolean = false,
    val cloneCommand: String? = null,
    val simCommand: String? = null,
    val rawHex: String? = null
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
    val fileArg: String? = null
)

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
    val lastDumpFile: String? = null,
    val lastKeyFile: String? = null,
    val lastTraceProtocol: String? = null,
    val hasRawLfSamples: Boolean = false,
    val lastWriteSucceeded: Boolean = false,
    val lastCommand: String? = null,
    val capabilities: DeviceCapabilities = DeviceCapabilities(),
    /** Password `lf t55xx chk` found for the T5577 currently on the antenna (8 hex digits), if any. */
    val lastT55xxPassword: String? = null
) {
    fun nextSteps(connected: Boolean = true): List<NextStepAction> =
        TagWorkflowEngine.suggestNextSteps(this, connected)
}
