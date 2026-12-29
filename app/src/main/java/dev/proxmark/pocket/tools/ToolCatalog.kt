package dev.proxmark.pocket.tools

import dev.proxmark.pocket.commands.CommandLineBuilder

enum class ToolCategory(val title: String) {
    GUIDED("Guided"),
    PHONE_NFC("Phone NFC"),
    HF("HF / NFC"),
    LF("LF / T55xx"),
    SCRIPTS("Trace & Scripts"),
    HARDWARE("Hardware"),
    VAULT("Dumps and keys")
}

/** [NR_MAC] is the binary file `hf iclass sim -t 2` saves for `hf iclass loclass`. */
enum class ParamFileKind { NONE, DUMP, KEY, DICTIONARY, TRACE, NR_MAC }

enum class HardwareScope { ANY, RDV4, PM5 }

data class ToolParam(
    val id: String,
    val label: String,
    val flag: String,
    val placeholder: String = "",
    val defaultValue: String = "",
    val required: Boolean = false,
    val isFlagOnly: Boolean = false,
    val choices: List<String> = emptyList(),
    val fileKind: ParamFileKind = ParamFileKind.NONE,
    /** Words for choices that are bare numbers. */
    val choiceLabels: Map<String, String> = emptyMap(),
    /** The number of hex digits the client needs here; 0 for any text. */
    val hexDigits: Int = 0,
    /** [fallback] is sent when this is left empty and one of these has a value. */
    val fallbackWith: List<String> = emptyList(),
    val fallback: String = ""
)

data class ProxTool(
    val id: String,
    val title: String,
    val command: String,
    val summary: String,
    val category: ToolCategory,
    val group: String,
    val params: List<ToolParam> = emptyList(),
    val requiresDevice: Boolean = true,
    val destructive: Boolean = false,
    val hardwareScope: HardwareScope = HardwareScope.ANY,
    val placementHint: String? = null,
    /** The risk the confirmation names, for a tool that is not a plain write. */
    val warning: String? = null,
    /** A rule over several values, returning what is wrong with them. */
    val check: ((Map<String, String>) -> String?)? = null
) {
    /** The command without the options the tool always adds, such as `-i`. */
    val name: String get() = command.substringBefore(" -")

    /**
     * The line to run, or "" when a value cannot be written on it without the client
     * reading something else, such as a second command after `;`; [problems] says which.
     */
    fun buildCommand(values: Map<String, String>): String {
        val parts = mutableListOf(command)
        for (p in params) {
            val value = entered(values, p).ifEmpty {
                if (p.fallbackWith.any { values[it]?.isNotBlank() == true }) p.fallback else ""
            }
            if (p.isFlagOnly) {
                if (value == "true") parts.add(p.flag)
            } else if (value.isNotEmpty()) {
                if (CommandLineBuilder.unsafe(value)) return ""
                val word = CommandLineBuilder.quote(value) ?: return ""
                if (p.flag.isNotBlank()) parts.add(p.flag)
                parts.add(word)
            }
        }
        return parts.joinToString(" ")
    }

    /** What keeps [values] from being run. */
    fun problems(values: Map<String, String>): List<String> = params.filterNot { it.isFlagOnly }.mapNotNull { p ->
        val value = entered(values, p)
        when {
            value.isEmpty() -> "${p.label} is required".takeIf { p.required }
            CommandLineBuilder.unsafe(value) ->
                "${p.label} cannot contain \";\", line breaks or control characters: they end the command"
            CommandLineBuilder.quote(value) == null -> "${p.label} cannot contain both spaces and quotes"
            p.hexDigits > 0 && !isHex(value, p.hexDigits) -> "${p.label} must be ${p.hexDigits} hex digits (0-9, A-F)"
            else -> null
        }
    } + listOfNotNull(check?.invoke(values))

    private fun isHex(value: String, digits: Int): Boolean {
        val packed = value.filterNot { it == ' ' }
        return packed.length == digits && packed.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
    }

    // quotes around a whole value are the builder's job
    private fun entered(values: Map<String, String>, p: ToolParam) =
        values[p.id]?.trim()?.removeSurrounding("\"").orEmpty()
}

/**
 * Full RRG/Iceman Proxmark3 / Proxmark5 tool suite organized into 7 clear visual tabs.
 * Every action executes through the embedded native Iceman client and streams to Terminal.
 */
object ToolCatalog {
    private val sizeLabels = mapOf(
        "" to "Auto", "--1k" to "1K", "--2k" to "2K", "--4k" to "4K", "--mini" to "Mini (320 bytes)"
    )

    // wiegand_formats.c marks these as holding a card number only
    private val formatsWithoutFacility = setOf("h10302", "h10320", "hcp32", "hgen37", "casi40")

    /** The client takes raw hex or facility code with card number, never both and never neither. */
    private fun hidCredential(values: Map<String, String>): String? {
        val raw = !values["raw"].isNullOrBlank()
        val formatted = listOf("fmt", "fc", "cn").any { !values[it].isNullOrBlank() }
        return when {
            raw && formatted -> "Give either the raw hex or the facility code and card number, not both"
            raw -> null
            values["cn"].isNullOrBlank() ||
                (values["fc"].isNullOrBlank() && values["fmt"].orEmpty().trim().lowercase() !in formatsWithoutFacility) ->
                "Enter the facility code and card number, or the raw hex"
            else -> null
        }
    }

    val tools: List<ProxTool> = listOf(
        // ==================== QUICK SCAN & IDENTIFICATION ====================
        ProxTool(
            "auto", "Auto Detect", "auto",
            "Run automated LF and HF tag identification",
            ToolCategory.HF, "HF Quick Scan"
        ),
        ProxTool(
            "hf_search", "HF Search (13.56 MHz)", "hf search",
            "Identify ISO14443A/B, ISO15693, iCLASS, FeliCa, Legic, Topaz",
            ToolCategory.HF, "HF Quick Scan"
        ),
        ProxTool(
            "hf_14a_info", "ISO 14443-A Info", "hf 14a info",
            "UID, ATQA, SAK, ATS, magic backdoor detection & fingerprinting",
            ToolCategory.HF, "HF Identification"
        ),
        ProxTool(
            "hf_14b_info", "ISO 14443-B Info", "hf 14b info",
            "Inspect ISO 14443-B cards, Calypso, and passports",
            ToolCategory.HF, "HF Identification"
        ),
        ProxTool(
            "hf_15_info", "ISO 15693 Info", "hf 15 info",
            "Inspect NFC-V / ICODE / Tag-it tags",
            ToolCategory.HF, "HF Identification"
        ),
        ProxTool(
            "hf_iclass_info", "HID iCLASS Info", "hf iclass info",
            "Identify iCLASS / PicoPass CSN and configuration",
            ToolCategory.HF, "HF Identification"
        ),
        ProxTool(
            "hf_felica_info", "FeliCa Info", "hf felica info",
            "Read FeliCa IDm, PMm, and system codes",
            ToolCategory.HF, "HF Identification"
        ),
        ProxTool(
            "hf_legic_info", "LEGIC Prime Info", "hf legic info",
            "Read LEGIC Prime tag header and segments",
            ToolCategory.HF, "HF Identification"
        ),
        ProxTool(
            "hf_topaz_info", "Topaz / NFC Type 1 Info", "hf topaz info",
            "Identify Broadcom Topaz / Jewel tags",
            ToolCategory.HF, "HF Identification"
        ),
        ProxTool(
            "lf_search", "LF Search (125 / 134 kHz)", "lf search",
            "Demodulate and identify EM410x, HID, AWID, Indala, IOProx, FDX-B, more",
            ToolCategory.LF, "LF Quick Scan"
        ),
        ProxTool(
            "lf_search_samples", "LF Search Captured Samples", "lf search -1",
            "Identify the signal already captured (LF Read, LF Sniff or a loaded file) without reading again",
            ToolCategory.LF, "LF Quick Scan",
            requiresDevice = false
        ),

        // ==================== HF / MIFARE / NFC ====================
        ProxTool(
            "hf_mf_info", "MIFARE Classic Info", "hf mf info",
            "Detect size, PRNG strength, magic generation, and sector 0",
            ToolCategory.HF, "MIFARE Classic"
        ),
        ProxTool(
            "hf_mf_autopwn", "MIFARE Classic Autopwn", "hf mf autopwn",
            "Smart Keyring + darkside, nested, staticnested, multi-core ARM NEON hardnested & full dump",
            ToolCategory.HF, "MIFARE Classic",
            params = listOf(
                ToolParam("size", "Card size", "", defaultValue = "", choices = listOf("", "--1k", "--2k", "--4k", "--mini"), choiceLabels = sizeLabels),
                ToolParam("dict", "Key dictionary", "-f", placeholder = SmartKeyring.SMART_DICT_NAME, defaultValue = SmartKeyring.SMART_DICT_NAME, fileKind = ParamFileKind.DICTIONARY),
                ToolParam("key", "Known key (hex)", "-k", placeholder = "FFFFFFFFFFFF")
            ),
            placementHint = "Place the original MIFARE Classic card steady on the HF (flat) antenna."
        ),
        ProxTool(
            "hf_mf_chk", "MIFARE Key Check", "hf mf chk",
            "Test a key dictionary against all sectors of a MIFARE Classic card",
            ToolCategory.HF, "MIFARE Classic",
            params = listOf(
                ToolParam("size", "Card size", "", defaultValue = "--1k", choices = listOf("--1k", "--2k", "--4k", "--mini"), choiceLabels = sizeLabels),
                ToolParam("dict", "Dictionary file", "-f", defaultValue = "mfc_default_keys", fileKind = ParamFileKind.DICTIONARY),
                ToolParam("dump", "Save found keys", "--dump", defaultValue = "true", isFlagOnly = true)
            )
        ),
        ProxTool(
            "hf_mf_dump", "MIFARE Classic Dump", "hf mf dump",
            "Dump all sectors using a recovered key file",
            ToolCategory.HF, "MIFARE Classic",
            params = listOf(
                ToolParam("size", "Card size (1K unless chosen)", "", choices = listOf("--1k", "--2k", "--4k", "--mini"), choiceLabels = sizeLabels),
                ToolParam("keys", "Key file", "-k", placeholder = "hf-mf-UID-key.bin", fileKind = ParamFileKind.KEY),
                ToolParam("out", "Output filename", "-f", placeholder = "dump_name")
            )
        ),
        ProxTool(
            "hf_mf_restore", "MIFARE Classic Restore", "hf mf restore",
            "Write a saved dump onto a card (Gen2 / CUID or standard card), with the sector keys from its key file",
            ToolCategory.HF, "MIFARE Classic",
            params = listOf(
                ToolParam("size", "Card size", "", defaultValue = "--1k", choices = listOf("--1k", "--2k", "--4k", "--mini"), choiceLabels = sizeLabels),
                ToolParam("file", "Dump file", "-f", placeholder = "hf-mf-UID-dump.bin", required = true, fileKind = ParamFileKind.DUMP),
                // without -k the client looks for a file named after the card on the reader
                ToolParam("keys", "Key file of the dump", "-k", placeholder = "hf-mf-UID-key.bin", required = true, fileKind = ParamFileKind.KEY),
                ToolParam("ka", "The card already has these keys: log in with them", "--ka", isFlagOnly = true)
            ),
            destructive = true,
            placementHint = "Place a Gen2 / CUID magic blank (or writable card) on the HF (flat) antenna."
        ),
        ProxTool(
            "hf_mf_cload", "Magic Gen1A Load (cload)", "hf mf cload",
            "Write a full dump directly to a Gen1A magic MIFARE Classic card",
            ToolCategory.HF, "MIFARE Classic",
            params = listOf(
                ToolParam("size", "Card size of the dump (1K unless chosen)", "", choices = listOf("--1k", "--2k", "--4k", "--mini"), choiceLabels = sizeLabels),
                ToolParam("file", "Dump file (.bin/.eml)", "-f", placeholder = "hf-mf-UID-dump.bin", required = true, fileKind = ParamFileKind.DUMP)
            ),
            destructive = true,
            placementHint = "Place a Chinese Gen1A magic blank on the HF (flat) antenna."
        ),
        ProxTool(
            "hf_mf_csetuid", "Magic Gen1A Set UID", "hf mf csetuid",
            "Change UID (and optional ATQA/SAK) on a Gen1A magic card",
            ToolCategory.HF, "MIFARE Classic",
            params = listOf(
                ToolParam("uid", "New UID (hex)", "-u", placeholder = "01020304", required = true),
                ToolParam("atqa", "ATQA (hex)", "--atqa", placeholder = "0004"),
                ToolParam("sak", "SAK (hex)", "--sak", placeholder = "08")
            ),
            destructive = true,
            placementHint = "Place a Gen1A magic card on the HF (flat) antenna."
        ),
        ProxTool(
            "hf_mf_eload", "MIFARE Classic Load to Emulator", "hf mf eload",
            "Copy a saved dump into the reader's emulator memory, ready to simulate",
            ToolCategory.HF, "MIFARE Classic",
            params = listOf(
                ToolParam("size", "Card size of the dump (1K unless chosen)", "", choices = listOf("--1k", "--2k", "--4k", "--mini"), choiceLabels = sizeLabels),
                ToolParam("file", "Dump file", "-f", placeholder = "hf-mf-UID-dump.bin", required = true, fileKind = ParamFileKind.DUMP)
            )
        ),
        ProxTool(
            "hf_mf_sim", "MIFARE Classic Simulate", "hf mf sim -i",
            "Emulate the card in the reader's emulator memory (load a dump into it first). Stop ends it",
            ToolCategory.HF, "MIFARE Classic",
            params = listOf(
                ToolParam("size", "Card size", "", defaultValue = "--1k", choices = listOf("--1k", "--2k", "--4k", "--mini"), choiceLabels = sizeLabels),
                ToolParam("uid", "UID (optional)", "-u", placeholder = "01020304")
            )
        ),
        ProxTool(
            "hf_mf_view", "View MIFARE Dump", "hf mf view",
            "Decode and inspect a saved MIFARE Classic dump file offline",
            ToolCategory.HF, "MIFARE Classic",
            params = listOf(
                ToolParam("file", "Dump file", "-f", placeholder = "hf-mf-UID-dump.bin", required = true, fileKind = ParamFileKind.DUMP)
            ),
            requiresDevice = false
        ),
        ProxTool(
            "hf_mf_mad", "MIFARE MAD Directory", "hf mf mad",
            "Inspect MIFARE Application Directory sectors",
            ToolCategory.HF, "MIFARE Classic"
        ),
        ProxTool(
            "hf_mf_ndefread", "MIFARE Classic NDEF Read", "hf mf ndefread",
            "Read and decode NDEF records on a MIFARE Classic tag",
            ToolCategory.HF, "MIFARE Classic"
        ),
        ProxTool(
            "hf_mfu_info", "Ultralight / NTAG Info", "hf mfu info",
            "Identify MIFARE Ultralight / EV1 / C / AES and NTAG 21x tags",
            ToolCategory.HF, "Ultralight & NTAG"
        ),
        ProxTool(
            "hf_mfu_dump", "Ultralight / NTAG Dump", "hf mfu dump",
            "Read all memory pages and save dump to workspace",
            ToolCategory.HF, "Ultralight & NTAG",
            params = listOf(
                ToolParam("key", "Password / key (optional hex)", "-k", placeholder = "FFFFFFFF"),
                ToolParam("file", "Output filename", "-f", placeholder = "ntag_dump")
            )
        ),
        ProxTool(
            "hf_mfu_restore", "Ultralight / NTAG Restore", "hf mfu restore",
            "Write a saved Ultralight / NTAG dump onto a blank tag",
            ToolCategory.HF, "Ultralight & NTAG",
            params = listOf(
                ToolParam("file", "Dump file", "-f", placeholder = "hf-mfu-UID-dump.bin", required = true, fileKind = ParamFileKind.DUMP)
            ),
            destructive = true,
            placementHint = "Place a blank Ultralight / NTAG tag on the HF (flat) antenna."
        ),
        ProxTool(
            "hf_mfu_ndefread", "Ultralight / NTAG NDEF Read", "hf mfu ndefread",
            "Decode NDEF URLs, text, and vCards from NTAG/Ultralight",
            ToolCategory.HF, "Ultralight & NTAG"
        ),
        ProxTool(
            "hf_mfu_eload", "Ultralight / NTAG Load to Emulator", "hf mfu eload",
            "Copy a saved dump into the reader's emulator memory, ready to simulate",
            ToolCategory.HF, "Ultralight & NTAG",
            params = listOf(
                ToolParam("file", "Dump file", "-f", placeholder = "hf-mfu-UID-dump.bin", required = true, fileKind = ParamFileKind.DUMP)
            )
        ),
        ProxTool(
            "hf_mfu_sim", "Ultralight / NTAG Simulate", "hf mfu sim",
            "Emulate the card in the reader's emulator memory (use Load to Emulator first). Stop ends it",
            ToolCategory.HF, "Ultralight & NTAG",
            params = listOf(
                ToolParam("type", "Tag type", "-t", defaultValue = "7", choices = listOf("2", "7"),
                    choiceLabels = mapOf("2" to "Ultralight (2)", "7" to "NTAG / EV1 (7)"))
            )
        ),
        ProxTool(
            "hf_mfdes_info", "DESFire Info", "hf mfdes info",
            "Identify MIFARE DESFire EV1 / EV2 / EV3 version and UID",
            ToolCategory.HF, "DESFire & MIFARE Plus"
        ),
        ProxTool(
            "hf_mfdes_lsapp", "DESFire List Applications", "hf mfdes lsapp",
            "Enumerate all AIDs on a DESFire card",
            ToolCategory.HF, "DESFire & MIFARE Plus"
        ),
        ProxTool(
            "hf_mfp_info", "MIFARE Plus Info", "hf mfp info",
            "Check MIFARE Plus security level and configuration",
            ToolCategory.HF, "DESFire & MIFARE Plus"
        ),
        ProxTool(
            // -i keeps the console attached to the sniff so Stop (which sends Enter/cancel) can abort it;
            // without -i the capture runs in the background and Stop has nothing in the foreground to interrupt.
            "hf_14a_sniff", "ISO 14443-A Sniff", "hf 14a sniff -i",
            "Capture live reader ↔ tag traffic into trace buffer (tap Stop to end)",
            ToolCategory.HF, "ISO / iCLASS / Smart"
        ),
        ProxTool(
            "hf_14a_sim", "ISO 14443-A Simulate UID", "hf 14a sim",
            "Emulate an ISO 14443-A UID on the HF antenna",
            ToolCategory.HF, "ISO / iCLASS / Smart",
            params = listOf(
                ToolParam("type", "Card type to pretend to be", "-t", defaultValue = "1", choices = listOf("1", "2", "3", "4"),
                    choiceLabels = mapOf("1" to "MIFARE 1K", "2" to "Ultralight", "3" to "DESFire", "4" to "ISO 14443-4")),
                ToolParam("uid", "UID (hex)", "--uid", placeholder = "01020304", required = true)
            )
        ),
        ProxTool(
            "hf_14a_apdu", "Send Raw ISO-7816 APDU", "hf 14a apdu",
            "Select card and exchange raw APDU hex bytes",
            ToolCategory.HF, "ISO / iCLASS / Smart",
            params = listOf(
                ToolParam("select", "Select card first", "-s", defaultValue = "true", isFlagOnly = true),
                ToolParam("data", "APDU hex", "-d", placeholder = "00A404000E325041592E5359532E444446303100", required = true)
            )
        ),
        ProxTool(
            "hf_15_dump", "ISO 15693 Dump", "hf 15 dump",
            "Read all memory blocks from an ISO 15693 tag",
            ToolCategory.HF, "ISO / iCLASS / Smart"
        ),
        ProxTool(
            "hf_iclass_dump", "iCLASS Legacy Dump", "hf iclass dump",
            "Dump iCLASS blocks using default or custom key",
            ToolCategory.HF, "ISO / iCLASS / Smart",
            params = listOf(
                ToolParam("ki", "Key index (0 = standard)", "--ki", defaultValue = "0")
            )
        ),
        ProxTool(
            "hf_iclass_loclass", "iCLASS Loclass Attack", "hf iclass loclass",
            "Recover the elite key from the nr/mac file that `hf iclass sim -t 2` saves (not from a sniffed trace)",
            ToolCategory.HF, "ISO / iCLASS / Smart",
            params = listOf(
                ToolParam("file", "nr/mac file", "-f", placeholder = "iclass_mac_attack.bin", required = true, fileKind = ParamFileKind.NR_MAC)
            ),
            requiresDevice = false
        ),
        ProxTool(
            "emv_scan", "EMV Payment Card Scan", "emv scan",
            "Read public EMV contactless card applications and records",
            ToolCategory.HF, "ISO / iCLASS / Smart"
        ),
        ProxTool(
            "piv_scan", "PIV / CAC Smartcard Scan", "piv scan -s",
            "Inspect contactless PIV containers and certificates",
            ToolCategory.HF, "ISO / iCLASS / Smart"
        ),
        ProxTool(
            "piv_info", "PIV Card Info", "piv info",
            "Show who issued a PIV card and whether it is genuine. No PIN is sent",
            ToolCategory.HF, "ISO / iCLASS / Smart"
        ),
        ProxTool(
            "piv_dump", "PIV Dump", "piv dump",
            "Save a PIV card's readable data and certificates to files",
            ToolCategory.HF, "ISO / iCLASS / Smart"
        ),
        ProxTool(
            "hf_fido_info", "FIDO / U2F Info", "hf fido info",
            "Inspect contactless FIDO / WebAuthn security key",
            ToolCategory.HF, "ISO / iCLASS / Smart"
        ),

        // ==================== LF / RFID / T55XX ====================
        ProxTool(
            "lf_em_reader", "EM410x Read", "lf em 410x reader",
            "Read 125 kHz EM4100 / EM4102 tag ID",
            ToolCategory.LF, "EM410x"
        ),
        ProxTool(
            "lf_em_clone", "EM410x Clone to T5577", "lf em 410x clone",
            "Write an EM410x 10-hex-digit ID onto a T5577 blank",
            ToolCategory.LF, "EM410x",
            params = listOf(
                ToolParam("id", "EM410x ID (10 hex)", "--id", placeholder = "0F0368568B", required = true, hexDigits = 10)
            ),
            destructive = true,
            placementHint = "Place a blank T5577 fob/card on the LF (coil) antenna."
        ),
        ProxTool(
            "lf_em_sim", "EM410x Simulate", "lf em 410x sim",
            "Emulate an EM410x ID on the LF coil (tap Stop to end)",
            ToolCategory.LF, "EM410x",
            params = listOf(
                ToolParam("id", "EM410x ID (10 hex)", "--id", placeholder = "0F0368568B", required = true, hexDigits = 10)
            )
        ),
        ProxTool(
            "lf_hid_reader", "HID Prox Read", "lf hid reader",
            "Read 125 kHz HID Prox card (H10301, Corp1000, etc.)",
            ToolCategory.LF, "HID Prox"
        ),
        ProxTool(
            "lf_hid_clone", "HID Prox Clone to T5577", "lf hid clone",
            "Clone HID Prox raw hex or Wiegand format + FC/CN to T5577",
            ToolCategory.LF, "HID Prox",
            params = listOf(
                ToolParam("raw", "Raw hex (optional)", "-r", placeholder = "2004CA2125"),
                ToolParam("fmt", "Wiegand format (H10301 if empty)", "-w", placeholder = "H10301",
                    fallbackWith = listOf("fc", "cn"), fallback = "H10301"),
                ToolParam("fc", "Facility code", "--fc", placeholder = "101"),
                ToolParam("cn", "Card number", "--cn", placeholder = "4242")
            ),
            check = ::hidCredential,
            destructive = true,
            placementHint = "Place a blank T5577 fob/card on the LF (coil) antenna."
        ),
        ProxTool(
            "lf_hid_sim", "HID Prox Simulate", "lf hid sim",
            "Emulate an HID Prox badge on the LF coil",
            ToolCategory.LF, "HID Prox",
            params = listOf(
                ToolParam("raw", "Raw hex (optional)", "-r", placeholder = "2004CA2125"),
                ToolParam("fmt", "Wiegand format (H10301 if empty)", "-w", placeholder = "H10301",
                    fallbackWith = listOf("fc", "cn"), fallback = "H10301"),
                ToolParam("fc", "Facility code", "--fc", placeholder = "101"),
                ToolParam("cn", "Card number", "--cn", placeholder = "4242")
            ),
            check = ::hidCredential,
        ),
        ProxTool(
            "lf_awid_reader", "AWID Read", "lf awid reader",
            "Read 125 kHz AWID proximity card",
            ToolCategory.LF, "Other LF Formats"
        ),
        ProxTool(
            "lf_awid_clone", "AWID Clone", "lf awid clone",
            "Clone AWID card to T5577",
            ToolCategory.LF, "Other LF Formats",
            params = listOf(
                ToolParam("fmt", "Format bit length", "--fmt", defaultValue = "26"),
                ToolParam("fc", "Facility code", "--fc", placeholder = "123", required = true),
                ToolParam("cn", "Card number", "--cn", placeholder = "4567", required = true)
            ),
            destructive = true,
            placementHint = "Place a blank T5577 fob/card on the LF (coil) antenna."
        ),
        ProxTool(
            "lf_indala_reader", "Indala Read", "lf indala reader",
            "Read Motorola / Indala PSK 125 kHz tag",
            ToolCategory.LF, "Other LF Formats"
        ),
        ProxTool(
            "lf_io_reader", "IOProx (Kantech) Read", "lf io reader",
            "Read Kantech IOProx XSF tag",
            ToolCategory.LF, "Other LF Formats"
        ),
        ProxTool(
            "lf_paradox_reader", "Paradox Read", "lf paradox reader",
            "Read Paradox 125 kHz tag",
            ToolCategory.LF, "Other LF Formats"
        ),
        ProxTool(
            "lf_pyramid_reader", "Farpointe / Pyramid Read", "lf pyramid reader",
            "Read Farpointe Pyramid tag",
            ToolCategory.LF, "Other LF Formats"
        ),
        ProxTool(
            "lf_viking_reader", "Viking Read", "lf viking reader",
            "Read Viking 125 kHz tag",
            ToolCategory.LF, "Other LF Formats"
        ),
        ProxTool(
            "lf_fdxb_reader", "FDX-B Animal Chip Read", "lf fdxb reader",
            "Read 134.2 kHz ISO 11784/11785 FDX-B microchip",
            ToolCategory.LF, "Other LF Formats"
        ),
        ProxTool(
            "lf_hitag_info", "Hitag Info", "lf hitag info",
            "Identify Hitag 1 / 2 / S / µ transponder",
            ToolCategory.LF, "Other LF Formats"
        ),
        ProxTool(
            "lf_t55xx_detect", "T55xx Detect", "lf t55xx detect",
            "Detect T5577 modulation, bit rate, and password status",
            ToolCategory.LF, "T55xx Workbench"
        ),
        ProxTool(
            "lf_t55xx_info", "T55xx Config Info", "lf t55xx info",
            "Decode T5577 block 0 configuration register",
            ToolCategory.LF, "T55xx Workbench"
        ),
        ProxTool(
            "lf_t55xx_dump", "T55xx Dump All Blocks", "lf t55xx dump",
            "Read all pages and blocks from a T5577 chip",
            ToolCategory.LF, "T55xx Workbench",
            params = listOf(
                ToolParam("pwd", "Password (only for a locked tag)", "-p", placeholder = "leave empty", hexDigits = 8)
            )
        ),
        ProxTool(
            "lf_t55xx_chk", "T55xx Password Check", "lf t55xx chk",
            "Test default T55xx passwords dictionary against a locked tag. It can brick a tag that has no password",
            ToolCategory.LF, "T55xx Workbench",
            params = listOf(
                ToolParam("dict", "Password dictionary", "-f", defaultValue = "t55xx_default_pwds", fileKind = ParamFileKind.DICTIONARY)
            ),
            destructive = true,
            placementHint = "Place only a password-protected T55xx tag on the LF (coil) antenna.",
            warning = T55XX_CHK_WARNING
        ),
        ProxTool(
            "lf_t55xx_read", "T55xx Read Block", "lf t55xx read",
            "Read a single 32-bit block from a T5577 tag",
            ToolCategory.LF, "T55xx Workbench",
            params = listOf(
                ToolParam("blk", "Block number (0–7)", "-b", defaultValue = "0", required = true),
                ToolParam("pwd", "Password (only for a locked tag)", "-p", placeholder = "leave empty", hexDigits = 8)
            )
        ),
        ProxTool(
            "lf_t55xx_write", "T55xx Write Block", "lf t55xx write",
            "Write a 32-bit hex value to a T5577 block",
            ToolCategory.LF, "T55xx Workbench",
            params = listOf(
                ToolParam("blk", "Block number (0–7)", "-b", defaultValue = "1", required = true),
                ToolParam("data", "32-bit hex data", "-d", placeholder = "00000000", required = true, hexDigits = 8),
                ToolParam("pwd", "Password (only for a locked tag)", "-p", placeholder = "leave empty", hexDigits = 8)
            ),
            destructive = true,
            placementHint = "Place the target T5577 tag on the LF (coil) antenna."
        ),
        ProxTool(
            "lf_t55xx_wipe", "T55xx Wipe / Reset", "lf t55xx wipe",
            "Reset a T5577 tag back to clean factory defaults",
            ToolCategory.LF, "T55xx Workbench",
            destructive = true,
            placementHint = "Place the T5577 tag to erase on the LF (coil) antenna."
        ),
        ProxTool(
            "lf_t55xx_wipe_locked", "T55xx Wipe with Password", "lf t55xx wipe",
            "Reset a password-protected T5577, which a plain wipe leaves as it is",
            ToolCategory.LF, "T55xx Workbench",
            params = listOf(
                ToolParam("pwd", "Password of the tag", "-p", placeholder = "00000000", required = true, hexDigits = 8)
            ),
            destructive = true,
            placementHint = "Place the T5577 tag to erase on the LF (coil) antenna."
        ),
        ProxTool(
            "lf_read", "LF Raw Sample Capture", "lf read",
            "Sample raw LF antenna waveform into BigBuf for analysis",
            ToolCategory.LF, "Raw LF & Sniff"
        ),
        ProxTool(
            "lf_sniff", "LF Sniff", "lf sniff",
            "Record the signal between an LF reader and tag as samples, not a trace: view the plot or search them. The reader's button ends it early",
            ToolCategory.LF, "Raw LF & Sniff"
        ),
        ProxTool(
            "lf_tune", "LF Continuous Antenna Tune", "lf tune",
            "Live LF voltage monitor for tuning/positioning (tap Stop to end)",
            ToolCategory.LF, "Raw LF & Sniff"
        ),

        // ==================== HARDWARE / RDV4 / PM5 ====================
        ProxTool(
            "hw_version", "Hardware & Firmware Version", "hw version",
            "Show Bootrom, OS, FPGA, ARM chip ID, and flash memory info",
            ToolCategory.HARDWARE, "Device Diagnostics"
        ),
        ProxTool(
            "hw_status", "Hardware Status", "hw status",
            "Show BigBuf memory, USART/Blue Shark, SPI Flash, Smartcard, and BWM status",
            ToolCategory.HARDWARE, "Device Diagnostics"
        ),
        ProxTool(
            "hw_tune", "Full Antenna Tune", "hw tune",
            "Measure LF 125/134 kHz peak resonance and HF 13.56 MHz voltage",
            ToolCategory.HARDWARE, "Device Diagnostics",
            placementHint = "Move all cards, tags, and metal away from both antennas."
        ),
        ProxTool(
            "hw_ping", "Hardware Ping", "hw ping",
            "Test NG packet round-trip communication link",
            ToolCategory.HARDWARE, "Device Diagnostics"
        ),
        ProxTool(
            "hw_standalone", "Run Standalone Mode", "hw standalone",
            "Start the compiled standalone mode on the Proxmark hardware. Its button ends it",
            ToolCategory.HARDWARE, "Device Diagnostics",
            destructive = true,
            placementHint = "Some standalone modes write tags on their own. Keep tags you care about away."
        ),
        ProxTool(
            "pm5_bwm_info", "Proxmark5 BWM Status", "pm5 bwm info",
            "Query Proxmark5 BLE/Wi-Fi Module battery, wireless, and firmware info",
            ToolCategory.HARDWARE, "Proxmark5 BWM",
            hardwareScope = HardwareScope.PM5
        ),
        ProxTool(
            "mem_info", "RDV4 SPI Flash Info", "mem info",
            "Inspect RDV4 external SPI flash chip and signature",
            ToolCategory.HARDWARE, "RDV4 Flash Memory",
            hardwareScope = HardwareScope.RDV4
        ),
        ProxTool(
            "mem_spiffs_info", "RDV4 SPIFFS Status", "mem spiffs info",
            "Show SPIFFS filesystem capacity and usage",
            ToolCategory.HARDWARE, "RDV4 Flash Memory",
            hardwareScope = HardwareScope.RDV4
        ),
        ProxTool(
            "mem_spiffs_tree", "RDV4 SPIFFS File List", "mem spiffs tree",
            "List all files stored on RDV4 SPI flash",
            ToolCategory.HARDWARE, "RDV4 Flash Memory",
            hardwareScope = HardwareScope.RDV4
        ),
        ProxTool(
            "mem_spiffs_wipe", "RDV4 Wipe SPIFFS", "mem spiffs wipe",
            "Erase all files from RDV4 SPIFFS flash storage",
            ToolCategory.HARDWARE, "RDV4 Flash Memory",
            destructive = true,
            hardwareScope = HardwareScope.RDV4
        ),
        ProxTool(
            "smart_info", "RDV4 Smartcard Info", "smart info",
            "Query ISO-7816 SIM/smartcard module and ATR",
            ToolCategory.HARDWARE, "RDV4 Smartcard",
            hardwareScope = HardwareScope.RDV4
        ),
        ProxTool(
            "smart_reader", "RDV4 Smartcard Reader", "smart reader",
            "Read inserted ISO-7816 smartcard status",
            ToolCategory.HARDWARE, "RDV4 Smartcard",
            hardwareScope = HardwareScope.RDV4
        ),

        // ==================== ANALYZE / TRACE / DATA ====================
        ProxTool(
            "trace_list", "Dissect Trace Buffer", "trace list",
            "Decode captured RF trace frames by protocol",
            ToolCategory.SCRIPTS, "Trace Analysis",
            params = listOf(
                ToolParam(
                    "proto", "Protocol", "-t", defaultValue = "14a",
                    choices = listOf(
                        "14a", "mf", "14b", "15", "iclass", "felica", "legic", "7816", "des", "mfp", "seos", "topaz",
                        "thinfilm", "lto", "cryptorf", "calypso", "fmcos20", "ht1", "ht2", "hts", "htu", "raw"
                    )
                ),
                ToolParam("buffer", "Use the loaded trace, do not download the reader's", "-1", isFlagOnly = true)
            ),
            requiresDevice = false
        ),
        ProxTool(
            "trace_save", "Save Trace to Workspace", "trace save",
            "Save current trace buffer to ~/.proxmark3/",
            ToolCategory.SCRIPTS, "Trace Analysis",
            params = listOf(
                ToolParam("file", "Trace filename", "-f", placeholder = "capture.trace", required = true)
            ),
            requiresDevice = false
        ),
        ProxTool(
            "trace_load", "Load Trace from Workspace", "trace load",
            "Load a saved .trace file for offline dissection",
            ToolCategory.SCRIPTS, "Trace Analysis",
            params = listOf(
                ToolParam("file", "Trace filename", "-f", placeholder = "capture.trace", required = true, fileKind = ParamFileKind.TRACE)
            ),
            requiresDevice = false
        ),
        ProxTool(
            "wiegand_list", "List Wiegand Formats", "wiegand list",
            "Show all built-in Wiegand card format definitions",
            ToolCategory.SCRIPTS, "Wiegand & Calculators",
            requiresDevice = false
        ),
        ProxTool(
            "wiegand_decode", "Wiegand Decode", "wiegand decode",
            "Decode raw hex Wiegand bitstream into FC / CN across all formats",
            ToolCategory.SCRIPTS, "Wiegand & Calculators",
            params = listOf(
                ToolParam("raw", "Raw hex", "--raw", placeholder = "2004CA2125", required = true)
            ),
            requiresDevice = false
        ),
        ProxTool(
            "wiegand_encode", "Wiegand Encode", "wiegand encode",
            "Encode Facility Code + Card Number into a Wiegand format",
            ToolCategory.SCRIPTS, "Wiegand & Calculators",
            params = listOf(
                ToolParam("fmt", "Format name", "-w", defaultValue = "H10301", required = true),
                ToolParam("fc", "Facility code", "--fc", placeholder = "101", required = true),
                ToolParam("cn", "Card number", "--cn", placeholder = "4242", required = true)
            ),
            requiresDevice = false
        ),
        ProxTool(
            "analyse_crc", "Analyse CRC", "analyse crc",
            "Identify CRC polynomials and parameters from hex data",
            ToolCategory.SCRIPTS, "Wiegand & Calculators",
            params = listOf(
                ToolParam("data", "Hex bytes", "-d", placeholder = "11223344", required = true)
            ),
            requiresDevice = false
        ),
        ProxTool(
            "analyse_chksum", "Analyse Checksum", "analyse chksum",
            "Compute XOR / sum / LRC checksums on hex bytes",
            ToolCategory.SCRIPTS, "Wiegand & Calculators",
            params = listOf(
                ToolParam("data", "Hex bytes", "-d", placeholder = "11223344", required = true)
            ),
            requiresDevice = false
        ),
        ProxTool(
            "nfc_decode", "Decode NDEF Hex / File", "nfc decode",
            "Parse NDEF messages from hex payload or dump file",
            ToolCategory.SCRIPTS, "NFC & Data",
            params = listOf(
                ToolParam("data", "Hex payload (optional)", "-d", placeholder = "D1010D55046769746875622E636F6D"),
                ToolParam("file", "File path (optional)", "-f", placeholder = "dump.bin", fileKind = ParamFileKind.DUMP)
            ),
            requiresDevice = false
        ),
        ProxTool(
            "data_rawdemod", "Demodulate Raw LF Buffer", "data rawdemod",
            "Run ASK / FSK / PSK / NRZ demodulation on the current sample buffer",
            ToolCategory.SCRIPTS, "NFC & Data",
            params = listOf(
                ToolParam("mod", "Modulation", "", defaultValue = "--ab", choices = listOf("--ab", "--ar", "--am", "--fs", "--p1", "--p2", "--nr"),
                    choiceLabels = mapOf("--ab" to "ASK Biphase", "--ar" to "ASK raw", "--am" to "ASK Manchester",
                        "--fs" to "FSK", "--p1" to "PSK1", "--p2" to "PSK2", "--nr" to "NRZ"))
            ),
            requiresDevice = false
        ),
        ProxTool(
            "data_plot", "Plot LF Waveform (GraphBuffer)", "data plot",
            "Open the touch-zoomable waveform graph for samples captured with `lf read` or `data load`",
            ToolCategory.SCRIPTS, "NFC & Data",
            requiresDevice = false
        ),
        ProxTool(
            "prefs_show", "Show Client Preferences", "prefs show",
            "Inspect current Iceman client settings, paths, and timeouts",
            ToolCategory.SCRIPTS, "Client Info",
            requiresDevice = false
        )
    )

    private val toolsByCategoryMap: Map<ToolCategory, List<ProxTool>> =
        tools.groupBy { it.category }

    private val searchIndex: List<Pair<ProxTool, String>> =
        tools.map { tool ->
            tool to "${tool.title}\n${tool.command}\n${tool.summary}\n${tool.group}".lowercase()
        }

    fun byCategory(category: ToolCategory): List<ProxTool> =
        toolsByCategoryMap[category].orEmpty()

    fun search(query: String): List<ProxTool> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return searchIndex.mapNotNull { (tool, blob) -> if (blob.contains(q)) tool else null }
    }
}
