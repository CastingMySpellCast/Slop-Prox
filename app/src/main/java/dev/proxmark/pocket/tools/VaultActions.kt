package dev.proxmark.pocket.tools

import dev.proxmark.pocket.commands.CommandLineBuilder
import java.io.File
import java.util.Locale

/** A parameter of a vault action, shown in its dialog. */
sealed interface ActionInput {
    val id: String
    val label: String

    data class Choice(
        override val id: String,
        override val label: String,
        val options: List<Pair<String, String>>,
        val initial: String
    ) : ActionInput

    data class Toggle(override val id: String, override val label: String, val flag: String) : ActionInput

    data class Hex(
        override val id: String,
        override val label: String,
        val flag: String,
        val byteLengths: Set<Int>
    ) : ActionInput

    data class Number(
        override val id: String,
        override val label: String,
        val flag: String,
        val range: IntRange,
        val initial: Int
    ) : ActionInput
}

/** How the client reads a file. It decides by the extension alone. */
enum class ClientFormat {
    BIN, EML, JSON, MCT, NFC, TAGINFO, BRUCE, DICTIONARY;

    companion object {
        /** What `pm3_load_dump` accepts. */
        val DUMPS: Set<ClientFormat> = setOf(BIN, EML, JSON, MCT, NFC, TAGINFO, BRUCE)

        fun of(file: File): ClientFormat = when (file.extension.lowercase(Locale.US)) {
            "eml" -> EML
            "json" -> JSON
            "mct" -> MCT
            "nfc", "picopass" -> NFC
            "xml" -> TAGINFO
            "rfid" -> BRUCE
            "dic" -> DICTIONARY
            else -> BIN
        }
    }
}

/** One thing the client can do with a vault file. [build] returns null while an input is invalid. */
class VaultAction(
    val id: String,
    val label: String,
    /** Changes a card or tag, so it needs an explicit confirmation. */
    val writesCard: Boolean = false,
    val inputs: List<ActionInput> = emptyList(),
    val note: String? = null,
    /** Why an action that does not write still needs an explicit confirmation. */
    val caution: String? = null,
    /** The file formats the command's loader reads. */
    val reads: Set<ClientFormat> = ClientFormat.DUMPS,
    /** Why the inputs, each valid on its own, give no command together. */
    val problem: (values: Map<String, String>) -> String? = { null },
    /** What the chosen options put at risk, to be agreed to before writing. */
    val risk: (values: Map<String, String>) -> String? = { null },
    private val builder: (values: Map<String, String>, newFile: (String, ByteArray) -> File) -> String?
) {
    /** The command line, using [newFile] for helper files the command needs (a key file, say). */
    fun build(values: Map<String, String>, newFile: (String, ByteArray) -> File): String? = builder(values, newFile)

    val defaults: Map<String, String>
        get() = inputs.mapNotNull {
            when (it) {
                is ActionInput.Choice -> it.id to it.initial
                is ActionInput.Number -> it.id to it.initial.toString()
                else -> null
            }
        }.toMap()
}

/** What is known about a vault file when offering actions for it. */
data class VaultFile(
    val file: File,
    val identity: DumpIdentity,
    /** Decoded card bytes, when the format is one the app can read. */
    val cardBytes: ByteArray? = null,
    /** Offsets in [cardBytes] the source never read. */
    val unknown: Set<Int> = emptySet(),
    /** Candidate MIFARE Classic key files, newest first. */
    val keyFiles: List<File> = emptyList(),
    /** Key lengths in bytes found in a key dictionary. */
    val keyLengths: Set<Int> = emptySet(),
    /** A Flipper `.rfid` credential, parsed. */
    val flipperKey: FlipperRfidCard? = null,
    /** The first block or page of a JSON dump the client cannot load, where it stops reading. */
    val jsonStopsAt: Int? = null,
    /** Those of [unknown] that the file holds as 00. */
    val zeroFilled: Set<Int> = emptySet()
)

object VaultActions {
    private const val SCRIPT_WARNING =
        "A script can do anything the reader can, including writing to or wiping what is on it. " +
            "Run it only if you know what it does."
    const val KEYS_FROM_DUMP = "@dump"
    const val KEYS_CLIENT_DEFAULT = "@default"

    /**
     * The client splits every command line on `;` without looking at quotes, and `script run`
     * splits its file name on spaces. Returns why [file] cannot be named on a command line.
     */
    fun unsendableReason(file: File, kind: DumpKind): String? {
        val path = file.absolutePath
        return when {
            CommandLineBuilder.unsafe(path) || '"' in path || CommandLineBuilder.quote(path) == null ->
                "The client cannot be given a file name containing ; or quotes. Rename the file first."
            kind == DumpKind.SCRIPT && path.any { it.isWhitespace() } ->
                "`script run` cannot take a path with spaces. Rename the script first."
            else -> null
        }
    }

    fun quote(path: String): String = if (path.any { it.isWhitespace() }) "\"$path\"" else path

    /** Why the client cannot be given this file at all, or null when it can. */
    fun blockedReason(vault: VaultFile): String? = unsendableReason(vault.file, vault.identity.kind) ?: when {
        ClientFormat.of(vault.file) == ClientFormat.MCT && vault.unknown.isNotEmpty() ->
            "The client cannot read an MCT file with unread (--) blocks. Open it and save it as JSON first."
        // it zeroes from the first ?? to the end of the line, which makes a sector trailer unusable
        ClientFormat.of(vault.file) == ClientFormat.NFC && vault.unknown.isNotEmpty() ->
            "The client would take the unread (??) parts of this Flipper file as 00, keys and access bits " +
                "included. Open it and save it as JSON first."
        else -> null
    }

    fun forFile(vault: VaultFile): List<VaultAction> {
        if (blockedReason(vault) != null) return emptyList()
        val format = ClientFormat.of(vault.file)
        return actionsFor(vault).filter { format in it.reads }
    }

    /** Whether [action] sends the dump's contents somewhere, so that gaps in it matter. */
    fun loadsUnknown(vault: VaultFile, action: VaultAction): Boolean =
        vault.unknown.isNotEmpty() && action.id !in setOf("view", "paxton", "decode")

    /** Whether to ask before running [action]: it writes, takes options, carries a risk or loads a partial dump. */
    fun needsConfirmation(vault: VaultFile, action: VaultAction): Boolean =
        action.writesCard || action.inputs.isNotEmpty() || action.caution != null || loadsUnknown(vault, action)

    /** What the confirmation has to say about this particular file. */
    fun warnings(vault: VaultFile, action: VaultAction): List<String> {
        val warnings = ArrayList<String>()
        val kind = vault.identity.kind
        val bytes = vault.cardBytes
        action.caution?.let(warnings::add)
        if (loadsUnknown(vault, action)) {
            val blocks = kind == DumpKind.MIFARE_CLASSIC
            val width = if (blocks) 16 else 4
            val rows = vault.unknown.map { it / width }.distinct().sorted()
            val listed = rows.take(12).joinToString() + if (rows.size > 12) " and ${rows.size - 12} more" else ""
            val json = ClientFormat.of(vault.file) == ClientFormat.JSON
            val effect = if (json && vault.jsonStopsAt != null) {
                "The client reads a JSON dump only up to the first of them: nothing from " +
                    "${if (blocks) "block" else "page"} ${vault.jsonStopsAt} on is loaded."
            } else if (json && blocks && vault.zeroFilled.isEmpty() &&
                vault.unknown.all { DumpInterop.isMifareKeyOffset(it) }
            ) {
                "They are keys the file holds as FFFFFFFFFFFF, so the whole card is loaded with those."
            } else if (json || bytes != null && vault.unknown.any { it < bytes.size && bytes[it] != 0.toByte() }) {
                "The file holds stand-in values there (zeros or factory keys), and they are used as they are."
            } else {
                "The client takes them as 00."
            }
            warnings += "${vault.unknown.size} bytes of this file were never read " +
                "(${if (blocks) "blocks" else "pages"} $listed). $effect"
        }
        // a magic card given a wrong BCC can stop answering, and then no reader can put it right
        if (action.id in setOf("restore", "cload", "gload") && kind == DumpKind.MIFARE_CLASSIC && bytes != null &&
            bytes.size >= 16 && DumpInspector.computeBcc(bytes) != bytes[4] && !hasSevenByteUid(bytes)
        ) {
            warnings += "Block 0 has a wrong BCC (UID check byte). Writing it can leave the card unreadable."
        }
        if (action.id in setOf("cload", "gload") && kind == DumpKind.MIFARE_CLASSIC && bytes != null) {
            val unread = DumpInspector.unreadClassic(bytes).filter { it in vault.unknown }
            if (unread.isNotEmpty()) {
                warnings += "Sectors that were never read are written as zeros, access bits included. " +
                    "Those sectors stay locked until the card is written again."
            }
        }
        if (action.id == "restore" && (kind == DumpKind.HITAG2 || kind == DumpKind.HITAGS)) {
            warnings += "Writing the password, key or configuration pages can lock a Hitag tag for good. " +
                "Use a tag you can afford to lose unless you are sure of the dump."
        }
        if (action.writesCard && vault.unknown.isEmpty() &&
            ("-partial" in vault.file.name || DumpGaps.cutShort(vault.file))
        ) {
            warnings += "This is a partial dump: the tag was not read to the end, so the copy will be incomplete."
        }
        if (action.writesCard && vault.identity.isGuess) {
            warnings += "Only the file size suggests this is a ${kind.label} dump."
        }
        if (action.id == "restore" && kind == DumpKind.MIFARE_CLASSIC && bytes != null) {
            val summary = DumpInspector.inspectBytes(bytes) ?: return warnings
            val trailers = summary.sectors.map { it.index to bytes.copyOfRange(it.trailerBlock * 16, it.trailerBlock * 16 + 16) }
            val invalid = trailers.filterNot { MifareAccess.hasValidComplement(it.second) }.map { it.first }
            val readOnly = trailers
                .filter { MifareAccess.hasValidComplement(it.second) && MifareAccess.isStrictReadOnly(it.second) }
                .map { it.first }
            if (invalid.isNotEmpty()) {
                warnings += "Sectors ${invalid.joinToString()} have invalid access bits; the client writes factory defaults instead."
            }
            if (readOnly.isNotEmpty()) {
                warnings += "Sectors ${readOnly.joinToString()} have read-only access conditions. Their trailers are skipped; " +
                    "--force writes them and locks the card for good."
            }
        }
        return warnings
    }

    // NXP's 7 byte UIDs start with 04, and store no BCC in block 0
    private fun hasSevenByteUid(block0: ByteArray): Boolean =
        block0[0] == 0x04.toByte() && DumpInspector.mifareIdentity(block0)?.uid?.size == 7

    /**
     * The command line of [action], after writing the helper files it needs beside the dump (never over an
     * existing file). Null when an input is missing or invalid. Does file work: call off the main thread.
     */
    fun prepare(vault: VaultFile, action: VaultAction, values: Map<String, String>): String? {
        // Choices go into the command as they are, so only the offered ones may.
        val offered = action.inputs.filterIsInstance<ActionInput.Choice>().all { choice ->
            values[choice.id].let { value -> value == null || choice.options.any { it.first == value } }
        }
        if (!offered) return null
        val directory = vault.file.absoluteFile.parentFile ?: return null
        return action.build(values) { name, bytes -> SafeFiles.writeNew(directory, name, bytes) }
    }

    private fun actionsFor(vault: VaultFile): List<VaultAction> {
        val path = quote(vault.file.absolutePath)
        val size = vault.cardBytes?.size
        return when (vault.identity.kind) {
            DumpKind.MIFARE_CLASSIC -> mifareClassic(vault, path)
            DumpKind.MIFARE_ULTRALIGHT -> ultralight(path, size)
            DumpKind.ICLASS -> iclass(path, size)
            DumpKind.ISO15693 -> iso15693(vault.file, path)
            DumpKind.ISO14B -> buildList {
                add(view("hf 14b view -f $path"))
                // `hf 14b restore` only handles ST SRx memory, with or without the system block.
                val flag = when (size) {
                    64, 68 -> "--512"
                    512, 516 -> "--4k"
                    else -> null
                }
                if (flag != null) add(write("restore", "Restore to tag") { "hf 14b restore $flag -f $path" })
            }
            DumpKind.LEGIC -> legic(path, size)
            DumpKind.FELICA -> listOf(
                view("hf felica view -f $path", JSON_ONLY),
                simple("sim", "Simulate", "hf felica sim -f $path", JSON_ONLY)
            )
            DumpKind.TOPAZ -> listOf(
                view("hf topaz view -f $path"),
                simple("sim", "Simulate", "hf topaz sim -f $path")
            )
            DumpKind.DESFIRE -> listOf(
                view("hf mfdes view -f $path", JSON_ONLY),
                simple("eload", "Load to emulator", "hf mfdes eload -f $path", JSON_ONLY),
                simple("sim", "Simulate", "hf mfdes eload -f $path; hf mfdes sim", JSON_ONLY)
            )
            DumpKind.DESFIRE_KEYS -> listOf(simple("dump", "Dump card with these keys", "hf mfdes dump --keys $path"))
            DumpKind.MIFARE_PLUS_KEYS -> listOf(simple("dump", "Dump card with these keys", "hf mfp dump --keys $path"))
            DumpKind.NTAG424 -> listOf(view("hf ntag424 view -f $path"))
            DumpKind.FUDAN -> listOf(view("hf fudan view -f $path"))
            DumpKind.XEROX -> listOf(view("hf xerox view -f $path"))
            DumpKind.CEPAS -> listOf(view("hf cepas view -f $path", JSON_ONLY))
            DumpKind.CHINA_TRANSIT -> listOf(view("hf gp transit view -f $path", JSON_ONLY))
            DumpKind.LTO -> listOf(
                write("restore", "Restore to tag", reads = setOf(ClientFormat.BIN, ClientFormat.EML)) {
                    "hf lto restore -f $path"
                }
            )
            DumpKind.T55XX, DumpKind.T5555 -> t55xx(vault.identity.kind, path, size)
            DumpKind.EM4X05, DumpKind.EM4X69 -> listOf(
                view("lf em 4x05 view -f $path"),
                write("restore", "Restore to tag", listOf(password())) {
                    join("lf em 4x05 restore -f $path", it["pwd"])
                }
            )
            DumpKind.EM4X50 -> listOf(
                view("lf em 4x50 view -f $path"),
                write("restore", "Restore to tag", listOf(password())) {
                    join("lf em 4x50 restore -f $path", it["pwd"])
                },
                simple("eload", "Load to emulator", "lf em 4x50 eload -f $path"),
                simple("sim", "Simulate", "lf em 4x50 eload -f $path; lf em 4x50 sim")
            )
            DumpKind.HITAG1 -> listOf(
                simple("eload", "Load to emulator", "lf hitag eload -1 -f $path"),
                simple("sim", "Simulate", "lf hitag eload -1 -f $path; lf hitag sim -1")
            )
            DumpKind.HITAG2 -> hitag2(path)
            DumpKind.HITAGS -> listOf(
                write(
                    "restore", "Restore to tag",
                    listOf(
                        ActionInput.Hex("key", "Password (4 bytes) or key (6 bytes)", "-k", setOf(4, 6)),
                        ActionInput.Toggle("crypto", "Crypto mode", "--crypto"),
                        ActionInput.Toggle("82xx", "8268 / 8310 mode", "-8")
                    )
                ) { join("lf hitag hts restore", it["key"], it["crypto"], it["82xx"], "-f $path") },
                simple("eload", "Load to emulator", "lf hitag eload -s -f $path"),
                simple("sim", "Simulate", "lf hitag eload -s -f $path; lf hitag hts sim")
            )
            DumpKind.HITAGU -> listOf(
                simple("eload", "Load to emulator", "lf hitag eload -m -f $path"),
                simple("sim", "Simulate", "lf hitag eload -m -f $path; lf hitag htu sim")
            )
            DumpKind.HITAG3 -> listOf(view("lf hitag ht3 view -f $path", BIN_OR_JSON))
            DumpKind.HITAGAES -> listOf(view("lf hitag aes view -f $path", BIN_OR_JSON))
            DumpKind.HITAGPRO -> listOf(view("lf hitag pro view -f $path"))
            DumpKind.HID_CREDENTIAL -> listOf(
                VaultAction(
                    "downgrade", "Downgrade",
                    inputs = listOf(ActionInput.Choice("dg", "Make", DOWNGRADES, "legacy")),
                    note = "Builds a dump or clone commands from the credential. Nothing is written to a card."
                ) { values, _ -> "wiegand downgrade -f $path --dg ${values["dg"] ?: "legacy"}" }
            )
            DumpKind.MIFARE_KEY_FILE -> keyFile(vault.file, path)
            DumpKind.KEY_DICTIONARY -> dictionary(vault.keyLengths, path)
            DumpKind.NONCES ->
                // Only the client's own binary nonce files; the fm11rf08s JSON has its own scripts.
                if (ClientFormat.of(vault.file) == ClientFormat.BIN) {
                    listOf(simple("crack", "Recover the key from these nonces", "hf mf hardnested -r -f $path"))
                } else emptyList()
            DumpKind.TAGINFO -> listOf(
                simple("view", "List scans", "analyse taginfo -f $path"),
                VaultAction(
                    "scan", "Show one scan",
                    inputs = listOf(ActionInput.Number("scan", "Scan number", "--scan", 1..9999, 1))
                ) { values, _ ->
                    flags(listOf(ActionInput.Number("scan", "Scan number", "--scan", 1..9999, 1)), values)
                        ?.let { "analyse taginfo -f $path ${it["scan"]}" }
                },
                simple("extract", "Save the scans as dump files", "analyse taginfo -f $path --extract")
            )
            DumpKind.FLIPPER_RFID -> listOfNotNull(
                vault.flipperKey?.cloneCommand?.let { command ->
                    write("clone", "Clone to a T55x7 tag") { command }
                },
                vault.flipperKey?.simCommand?.let { simple("sim", "Simulate", it) }
            )
            DumpKind.NDEF -> listOf(simple("decode", "Decode NDEF", "nfc decode -f $path"))
            DumpKind.PM3_SAMPLES -> listOf(
                simple("load", "Load into plot", "data load -f $path"),
                simple("identify", "Load and identify", "data load -f $path; lf search -1")
            )
            DumpKind.TRACE -> listOf(
                simple("load", "Load trace", "trace load -f $path"),
                VaultAction(
                    "list", "Load and annotate",
                    inputs = listOf(ActionInput.Choice("protocol", "Protocol", TRACE_PROTOCOLS, "raw"))
                ) { values, _ -> "trace load -f $path; trace list -1 -t ${values["protocol"] ?: "raw"}" }
            )
            DumpKind.SCRIPT -> listOf(
                VaultAction("run", "Run script", caution = SCRIPT_WARNING) { _, _ -> "script run $path" }
            )
            DumpKind.CALYPSO, DumpKind.CRYPTORF, DumpKind.SETTINGS, DumpKind.UNKNOWN -> emptyList()
        }
    }

    /** `hf 15 view` takes a `.bin` only when it is the client's own memory structure. */
    private fun iso15693(file: File, path: String): List<VaultAction> {
        if (ClientFormat.of(file) == ClientFormat.BIN && file.length().toInt() !in DumpType.ISO15693_STRUCT_SIZES) {
            return emptyList()
        }
        return listOf(
            view("hf 15 view -f $path"),
            write(
                "restore", "Restore to tag",
                listOf(
                    ActionInput.Hex("uid", "Tag UID (blank: scan)", "-u", setOf(8)),
                    ActionInput.Toggle("ua", "Unaddressed mode", "--ua"),
                    ActionInput.Toggle("opt", "OPTION flag (TI tags)", "-o")
                ),
                problem = {
                    "A tag UID and Unaddressed mode cannot be used together. Clear one."
                        .takeIf { _ -> !it["uid"].isNullOrBlank() && it["ua"] != null }
                }
            ) { flags ->
                if (flags.containsKey("uid") && flags.containsKey("ua")) null
                else join("hf 15 restore", flags["uid"], flags["ua"], flags["opt"], "-f $path")
            },
            simple("eload", "Load to emulator", "hf 15 eload -f $path"),
            simple("sim", "Simulate", "hf 15 eload -f $path; hf 15 sim")
        )
    }

    private fun hitag2(path: String): List<VaultAction> = listOf(
        view("lf hitag view -f $path"),
        simple("paxton", "Paxton view", "lf paxton view -f $path"),
        write(
            "restore", "Restore to tag",
            listOf(
                ActionInput.Hex("key", "Password (4 bytes) or crypto key (6 bytes)", "-k", setOf(4, 6)),
                ActionInput.Toggle("force", "Write even if the configuration byte looks wrong", "--force")
            ),
            reads = setOf(ClientFormat.BIN)
        ) { join("lf hitag restore -f $path", it["key"], it["force"]) },
        simple("eload", "Load to emulator", "lf hitag eload -2 -f $path"),
        simple("sim", "Simulate", "lf hitag eload -2 -f $path; lf hitag sim -2")
    )

    /** A `-key.bin` holds every Key A then every Key B, so its length says how many sectors it covers. */
    private fun keyFile(file: File, path: String): List<VaultAction> {
        val flag = when (file.length().toInt()) {
            60 -> "--mini"
            // 17 and 18 sector keys too: the client reads the first 16 of each half
            192, 204, 216 -> "--1k"
            384 -> "--2k"
            480 -> "--4k"
            else -> return emptyList()
        }
        return listOf(simple("dump", "Dump card with these keys", "hf mf dump $flag -k $path"))
    }

    /** The client's dictionary checks, offered for the key lengths the file holds. */
    private fun dictionary(lengths: Set<Int>, path: String): List<VaultAction> = buildList {
        val dic = setOf(ClientFormat.DICTIONARY)
        fun check(id: String, label: String, command: String) = add(simple(id, label, command, dic))
        if (4 in lengths) {
            add(
                VaultAction(
                    "t55", "Try on T55x7", writesCard = false,
                    caution = "The client warns that trying passwords can brick a T55x7 that has no password set.",
                    reads = dic
                ) { _, _ -> "lf t55xx chk -f $path" }
            )
            check("em4x05", "Try on EM4x05", "lf em 4x05 chk -f $path")
            check("em4x50", "Try on EM4x50", "lf em 4x50 chk -f $path")
            check("hitagpwd", "Try as Hitag passwords", "lf hitag chk --pwd -f $path")
        }
        if (6 in lengths) {
            add(
                VaultAction(
                    "mfc", "Check MIFARE Classic keys",
                    inputs = listOf(ActionInput.Choice("size", "Card size", MIFARE_SIZES, "--1k")),
                    reads = dic
                ) { values, _ -> "hf mf fchk ${values["size"] ?: "--1k"} -f $path" }
            )
            check("autopwn", "Recover a MIFARE Classic card", "hf mf autopwn -f $path")
            check("hitagkey", "Try as Hitag crypto keys", "lf hitag chk --crypto -f $path")
        }
        if (8 in lengths) {
            val options = listOf(
                ActionInput.Toggle("credit", "Credit key", "--credit"),
                ActionInput.Toggle("elite", "Elite key computation", "--elite"),
                ActionInput.Toggle("raw", "Raw key, no computation", "--raw")
            )
            add(
                VaultAction("iclass", "Check iCLASS keys", inputs = options, reads = dic) { values, _ ->
                    flags(options, values)?.let { join("hf iclass chk -f $path", it["credit"], it["elite"], it["raw"]) }
                }
            )
        }
        if (16 in lengths) {
            check("mfp", "Check MIFARE Plus keys", "hf mfp chk -f $path")
            check("ulc", "Check Ultralight C / AES keys", "hf mfu chk -f $path")
        }
        if (lengths.any { it == 8 || it == 16 || it == 24 }) {
            check("desfire", "Check DESFire keys", "hf mfdes chk -f $path")
        }
    }

    private val TRACE_PROTOCOLS = listOf(
        "raw", "14a", "mf", "mfp", "des", "14b", "15", "iclass", "felica", "legic", "lto", "topaz",
        "7816", "seos", "cryptorf", "calypso", "thinfilm", "fmcos20", "ht1", "ht2", "hts", "htu"
    ).map { it to it }

    private val JSON_ONLY = setOf(ClientFormat.JSON)
    private val BIN_OR_JSON = setOf(ClientFormat.BIN, ClientFormat.JSON)
    private val DOWNGRADES = listOf(
        "legacy" to "iCLASS legacy", "sr" to "iCLASS SR", "mfc" to "MIFARE Classic", "prox" to "HID Prox commands"
    )
    private val MIFARE_SIZES = listOf("--mini" to "Mini", "--1k" to "1K", "--2k" to "2K", "--4k" to "4K")

    private fun mifareSizeFlag(size: Int?): String? = when (size) {
        320 -> "--mini"
        1024, 1152 -> "--1k"
        2048 -> "--2k"
        4096 -> "--4k"
        else -> null
    }

    private fun sectorCount(size: Int): Int = when (size) {
        320 -> 5
        1024 -> 16
        1152 -> 18
        2048 -> 32
        else -> 40
    }

    /** The client's key file layout: every Key A, then every Key B. Unread keys are `FF`. */
    fun keyFileFromDump(bytes: ByteArray, unknown: Set<Int> = emptySet()): ByteArray? {
        val summary = DumpInspector.inspectBytes(bytes) ?: return null
        val sectors = summary.sectors.size
        val out = ByteArray(sectors * 12) { 0xFF.toByte() }
        summary.sectors.forEach { sector ->
            val trailer = sector.trailerBlock * 16
            for (i in 0 until 6) {
                if (trailer + i !in unknown) out[sector.index * 6 + i] = bytes[trailer + i]
                if (trailer + 10 + i !in unknown) out[sectors * 6 + sector.index * 6 + i] = bytes[trailer + 10 + i]
            }
        }
        return out
    }

    /** False when [path] is a file on this phone that cannot hold keys A and B for [sectors], such as a dump. */
    fun mayBeKeyFile(path: String, sectors: Int = 0): Boolean = File(path).let {
        !it.isFile || DumpType.isKeyTableSize(it.length()) && it.length() >= sectors * 12L
    }

    private val hexUidRe = Regex("""[0-9A-Fa-f]{8,20}""")

    /**
     * The key file of a MIFARE Classic dump the client saved without one (`csave` and friends), written
     * beside it from its sector trailers. An identical file is used again and none is replaced. Null when
     * [dumpPath] is not such a dump or cannot be read from here.
     */
    fun keyFileBeside(dumpPath: String, uid: String): String? = runCatching {
        val dump = File(dumpPath)
        if (!hexUidRe.matches(uid) || !dump.extension.equals("bin", ignoreCase = true) || !dump.isFile ||
            dump.length() > 4096
        ) {
            return@runCatching null
        }
        val bytes = dump.readBytes()
        val keys = keyFileFromDump(bytes, DumpInspector.unreadClassic(bytes)) ?: return@runCatching null
        val directory = dump.absoluteFile.parentFile ?: return@runCatching null
        val name = "hf-mf-${uid.uppercase(Locale.US)}-key.bin"
        val same = File(directory, name).takeIf { it.isFile && it.length() == keys.size.toLong() && it.readBytes().contentEquals(keys) }
        (same ?: SafeFiles.writeNew(directory, name, keys)).absolutePath
    }.getOrNull()

    /** Files that look like client key files in [folders], newest first. */
    fun findKeyFiles(folders: List<File>): List<File> = folders
        .flatMap { folder -> folder.listFiles().orEmpty().toList() }
        .filter { it.isFile && it.extension.equals("bin", ignoreCase = true) && "key" in it.name.lowercase(Locale.US) }
        .sortedByDescending { it.lastModified() }
        .take(24)

    /** Key files big enough for [sectors]; the client reads past the end of shorter ones. */
    fun usableKeyFiles(keyFiles: List<File>, sectors: Int): List<File> =
        keyFiles.filter { it.length() >= sectors * 12L && it.length() % 12L == 0L && unsendableReason(it, DumpKind.MIFARE_KEY_FILE) == null }

    /** The key files written for the card of [dump], newest first: their names carry the same UID. */
    private fun keyFilesOfCard(dump: File, keyFiles: List<File>): List<File> {
        val uid = Regex("""(?i)-([0-9A-F]{8}|[0-9A-F]{14}|[0-9A-F]{20})(?=[-._])""").find(dump.name)?.groupValues?.get(1)
            ?: return emptyList()
        return keyFiles.filter { it.name.contains(uid, ignoreCase = true) }
    }

    /**
     * The newest key file of this card whose keys are the dump's own. Without `--ka` the key file's keys are
     * written into the trailers, so one with other keys would undo a change made to the dump.
     */
    private fun matchingKeyFile(vault: VaultFile, keyFiles: List<File>): File? {
        val bytes = vault.cardBytes ?: return null
        val dump = keyFileFromDump(bytes, vault.unknown) ?: return null
        // which of the table's bytes the dump really holds
        val read = keyFileFromDump(ByteArray(bytes.size) { 1 }, vault.unknown) ?: return null
        val sectors = dump.size / 12
        return keyFilesOfCard(vault.file, keyFiles).firstOrNull { file ->
            val table = runCatching { file.readBytes() }.getOrNull() ?: return@firstOrNull false
            val stored = table.size / 12
            (0 until minOf(sectors, stored) * 6).all { i ->
                (read[i] != 1.toByte() || table[i] == dump[i]) &&
                    (read[sectors * 6 + i] != 1.toByte() || table[stored * 6 + i] == dump[sectors * 6 + i])
            }
        }
    }

    private fun mifareClassic(vault: VaultFile, path: String): List<VaultAction> {
        val size = vault.cardBytes?.size
        val flag = mifareSizeFlag(size) ?: return listOf(view("hf mf view -f $path"))
        val sectors = sectorCount(size!!)
        val keys = usableKeyFiles(vault.keyFiles, if (size == 1152) 16 else sectors)
        val match = matchingKeyFile(vault, keys)
        val keyOptions = buildList {
            add(KEYS_FROM_DUMP to "Keys from this dump")
            keys.forEach { add(it.absolutePath to it.name) }
            add(KEYS_CLIENT_DEFAULT to "Client default (hf-mf-<card UID>-key.bin)")
        }
        val dumpBytes = vault.cardBytes
        // The size flag limits how much of the file the client loads, so the 72 blocks of an EV1 1K go in as
        // part of a 2K. The 2K simulation answers like a 1K and also serves sectors 16 and 17.
        val emulated = if (size == 1152) "--2k" else flag
        val load = join("hf mf eload", emulated, if (size == 1152) "-q 72" else null, "-f $path")
        val ev1Note = "Uses the 2K emulation so that sectors 16 and 17 are served.".takeIf { size == 1152 }
        return buildList {
            add(view("hf mf view -f $path"))
            add(
                VaultAction(
                    "restore", "Restore to card", writesCard = true,
                    inputs = listOf(
                        ActionInput.Choice("keys", "Key file", keyOptions, match?.absolutePath ?: KEYS_FROM_DUMP),
                        ActionInput.Toggle("ka", "This card already has these keys", "--ka"),
                        ActionInput.Toggle("force", "Also write read-only access conditions (--force)", "--force")
                    ),
                    problem = {
                        "Not every key of this dump was read. Choose a key file."
                            .takeIf { _ -> it["keys"] == KEYS_FROM_DUMP }
                    },
                    note = "Meant for a blank card (keys FFFFFFFFFFFF): the key file's keys are written to it. If the " +
                        "card already has the keys of the key file, tick the box below; the dump's keys are " +
                        "then written." +
                        if (size == 1152) " Sectors 16 and 17 of the EV1 dump are not restored." else ""
                ) { values, newFile ->
                    val keyArgument = when (val choice = values["keys"]) {
                        null, KEYS_CLIENT_DEFAULT -> null
                        KEYS_FROM_DUMP -> {
                            val bytes = keyFileFromDump(dumpBytes ?: return@VaultAction null, vault.unknown)
                                ?: return@VaultAction null
                            val name = vault.file.nameWithoutExtension.removeSuffix("-dump") + "-restore-key.bin"
                            "-k " + quote(newFile(name, bytes).absolutePath)
                        }
                        else -> "-k " + quote(choice)
                    }
                    join("hf mf restore", flag, keyArgument, values["ka"]?.let { "--ka" }, values["force"]?.let { "--force" }, "-f $path")
                }
            )
            // Gen1a blanks are Mini, 1K, 2K or 4K; the client rejects a file of any other length.
            if (size != 1152) {
                add(write("cload", "Clone to Gen1a magic", note = "Overwrites every block of a Gen1a magic card, UID included.") {
                    "hf mf cload $flag -f $path"
                })
            }
            val gloadFlag = if (size == 1152) "--1k+" else flag
            add(
                write(
                    "gload", "Write to Gen4 GTU",
                    listOf(ActionInput.Hex("pwd", "Gen4 password (blank: default)", "-p", setOf(4))),
                    note = "Overwrites every block of a Gen4 GTU card."
                ) { join("hf mf gload", gloadFlag, it["pwd"], "-f $path") }
            )
            add(simple("eload", "Load to emulator", load, note = ev1Note))
            add(simple("sim", "Simulate", "$load; hf mf sim $emulated", note = ev1Note))
        }
    }

    private fun ultralight(path: String, size: Int?): List<VaultAction> {
        // `hf mfu sim` types from `hf 14a sim`: 2 Ultralight, 7 EV1/NTAG, 13 Ultralight C, 14 AES.
        val type = when (size?.div(4)) {
            16 -> 2
            48 -> 13
            56 -> 14
            else -> 7
        }
        return listOf(
            view("hf mfu view -f $path"),
            write(
                "restore", "Restore to tag",
                listOf(
                    ActionInput.Hex("key", "Password (4 bytes) or UL-C / AES key (16 bytes)", "-k", setOf(4, 16)),
                    ActionInput.Toggle("swap", "Swap key byte order", "-l"),
                    ActionInput.Toggle("special", "Also write UID, lock, OTP and config pages (magic tags only)", "-s"),
                    ActionInput.Toggle("version", "Also write version and signature (magic NTAG 21x only)", "-e"),
                    ActionInput.Toggle("pwd", "Set the tag password from the dump (needs version/signature)", "-r")
                ),
                note = if (type == 13) {
                    "By default only user pages are written. With \"Also write UID, lock, OTP and config pages\", " +
                        "Ultralight C also gets AUTH1, AUTH0 and the lock bytes from the dump, which cannot be " +
                        "undone. The counter is never written."
                } else {
                    "By default only user pages are written."
                }
            ,
                risk = {
                    ("Writing the lock, OTP and configuration pages cannot be undone on a genuine tag. " +
                        "Use this only on a magic tag.").takeIf { _ -> it["special"] != null }
                },
                problem = {
                    "Setting the password also needs \"Also write version and signature\"."
                        .takeIf { _ -> it["pwd"] != null && it["version"] == null }
                }
            ) {
                if (it.containsKey("pwd") && !it.containsKey("version")) null
                else join("hf mfu restore", it["key"], it["swap"], it["special"], it["version"], it["pwd"], "-f $path")
            },
            simple("eload", "Load to emulator", "hf mfu eload -f $path"),
            simple("sim", "Simulate", "hf mfu eload -f $path; hf mfu sim -t $type")
        )
    }

    private fun iclass(path: String, size: Int?): List<VaultAction> {
        val lastBlock = ((size ?: 256) / 8 - 1).coerceIn(6, 255)
        return listOf(
            view("hf iclass view -f $path"),
            write(
                "restore", "Restore blocks to tag",
                listOf(
                    ActionInput.Number("first", "First block", "--first", 0..255, 6),
                    ActionInput.Number("last", "Last block", "--last", 0..255, minOf(18, lastBlock)),
                    ActionInput.Hex("key", "Key (8 bytes)", "-k", setOf(8)),
                    ActionInput.Choice(
                        "ki", "Or stored key index",
                        listOf("" to "none") + (0..7).map { it.toString() to it.toString() }, ""
                    ),
                    ActionInput.Toggle("credit", "Credit key", "--credit"),
                    ActionInput.Toggle("elite", "Elite key computation", "--elite"),
                    ActionInput.Toggle("raw", "Raw key, no computation", "--raw")
                ),
                note = "Blocks 0 to 5 hold the serial number, configuration and keys.",
                problem = {
                    val first = it["first"]?.toIntOrNull()
                    val last = it["last"]?.toIntOrNull()
                    val index = !it["ki"].isNullOrBlank()
                    when {
                        first != null && last != null && first > last -> "The first block is after the last block."
                        index && !it["key"].isNullOrBlank() -> "Give a key or a stored key index, not both."
                        !index && it["key"].isNullOrBlank() -> "Enter a key, or pick a stored key index."
                        else -> null
                    }
                }
            ) {
                val first = it["first"]?.substringAfter(' ')?.toIntOrNull()
                val last = it["last"]?.substringAfter(' ')?.toIntOrNull()
                val index = it["ki"]?.takeIf { value -> value.isNotBlank() }
                // Exactly one of -k and --ki says which key to use.
                if (first == null || last == null || first > last || (index == null) == (it["key"] == null)) null
                else join(
                    "hf iclass restore", it["first"], it["last"], it["key"], index?.let { value -> "--ki $value" },
                    it["credit"], it["elite"], it["raw"], "-f $path"
                )
            },
            simple("eload", "Load to emulator", "hf iclass eload -f $path"),
            simple("sim", "Simulate", "hf iclass eload -f $path; hf iclass sim -t 3")
        )
    }

    private fun legic(path: String, size: Int?): List<VaultAction> {
        val flag = when (size) {
            22 -> "--22"
            256 -> "--256"
            1024 -> "--1024"
            else -> null
        }
        return listOf(
            view("hf legic view -f $path"),
            write("restore", "Restore to tag", listOf(ActionInput.Toggle("ob", "Obfuscate with the tag's MCC", "--ob"))) {
                join("hf legic restore -f $path", it["ob"])
            },
            simple("eload", "Load to emulator", "hf legic eload -f $path"),
            simple("sim", "Simulate", join("hf legic sim", flag, "-f $path"))
        )
    }

    private fun t55xx(kind: DumpKind, path: String, size: Int?): List<VaultAction> = buildList {
        val q5 = if (kind == DumpKind.T5555) " -v --q5" else ""
        add(view("lf t55xx view -f $path$q5"))
        // `lf t55xx restore` takes exactly the 12 blocks of both pages.
        if (size == 48) {
            add(write("restore", "Restore to tag", listOf(password())) { join("lf t55xx restore", it["pwd"], "-f $path") })
        }
    }

    private fun password() = ActionInput.Hex("pwd", "Current password (4 bytes, blank: none)", "-p", setOf(4))

    private fun view(command: String, reads: Set<ClientFormat> = ClientFormat.DUMPS) =
        simple("view", "View", command, reads)

    private fun simple(
        id: String,
        label: String,
        command: String,
        reads: Set<ClientFormat> = ClientFormat.DUMPS,
        note: String? = null
    ) = VaultAction(id, label, note = note, reads = reads) { _, _ -> command }

    private fun write(
        id: String,
        label: String,
        inputs: List<ActionInput> = emptyList(),
        note: String? = null,
        reads: Set<ClientFormat> = ClientFormat.DUMPS,
        problem: (Map<String, String>) -> String? = { null },
        risk: (Map<String, String>) -> String? = { null },
        command: (Map<String, String>) -> String?
    ) = VaultAction(
        id, label, writesCard = true, inputs = inputs, note = note, reads = reads, problem = problem, risk = risk
    ) { values, _ ->
        flags(inputs, values)?.let(command)
    }

    /** Each input's flag text keyed by id, or null when a value does not validate. */
    fun flags(inputs: List<ActionInput>, values: Map<String, String>): Map<String, String>? {
        val out = LinkedHashMap<String, String>()
        for (input in inputs) {
            val value = values[input.id]?.trim().orEmpty()
            when (input) {
                is ActionInput.Toggle -> if (value.isNotEmpty()) out[input.id] = input.flag
                is ActionInput.Choice -> if (value.isNotEmpty()) out[input.id] = value
                is ActionInput.Number -> {
                    val number = value.toIntOrNull()?.takeIf { it in input.range } ?: return null
                    out[input.id] = "${input.flag} $number"
                }
                is ActionInput.Hex -> {
                    if (value.isEmpty()) continue
                    val hex = value.replace(" ", "").uppercase(Locale.US)
                    if (hex.length % 2 != 0 || hex.length / 2 !in input.byteLengths ||
                        !hex.all { it in '0'..'9' || it in 'A'..'F' }
                    ) return null
                    out[input.id] = "${input.flag} $hex"
                }
            }
        }
        return out
    }

    private fun join(vararg parts: String?): String = parts.filterNot { it.isNullOrBlank() }.joinToString(" ")
}
