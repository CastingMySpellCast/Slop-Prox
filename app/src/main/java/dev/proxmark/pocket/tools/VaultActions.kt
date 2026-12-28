package dev.proxmark.pocket.tools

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

/** One thing the client can do with a vault file. [build] returns null while an input is invalid. */
class VaultAction(
    val id: String,
    val label: String,
    /** Changes a card or tag, so it needs an explicit confirmation. */
    val writesCard: Boolean = false,
    val inputs: List<ActionInput> = emptyList(),
    val note: String? = null,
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
    val keyFiles: List<File> = emptyList()
)

object VaultActions {
    const val KEYS_FROM_DUMP = "@dump"
    const val KEYS_CLIENT_DEFAULT = "@default"

    /**
     * The client splits every command line on `;` without looking at quotes, and `script run`
     * splits its file name on spaces. Returns why [file] cannot be named on a command line.
     */
    fun unsendableReason(file: File, kind: DumpKind): String? {
        val path = file.absolutePath
        return when {
            ';' in path || '"' in path || path.any { it == '\n' || it == '\r' } ->
                "The client cannot be given a file name containing ; or \". Rename the file first."
            kind == DumpKind.SCRIPT && path.any { it.isWhitespace() } ->
                "`script run` cannot take a path with spaces. Rename the script first."
            else -> null
        }
    }

    fun quote(path: String): String = if (path.any { it.isWhitespace() }) "\"$path\"" else path

    fun forFile(vault: VaultFile): List<VaultAction> {
        if (unsendableReason(vault.file, vault.identity.kind) != null) return emptyList()
        val path = quote(vault.file.absolutePath)
        val size = vault.cardBytes?.size
        return when (vault.identity.kind) {
            DumpKind.MIFARE_CLASSIC -> mifareClassic(vault, path)
            DumpKind.MIFARE_ULTRALIGHT -> ultralight(path, size)
            DumpKind.ICLASS -> iclass(path, size)
            DumpKind.ISO15693 -> listOf(
                view("hf 15 view -f $path"),
                write(
                    "restore", "Restore to tag",
                    listOf(
                        ActionInput.Hex("uid", "Tag UID (blank: scan)", "-u", setOf(8)),
                        ActionInput.Toggle("ua", "Unaddressed mode", "--ua"),
                        ActionInput.Toggle("opt", "OPTION flag (TI tags)", "-o")
                    )
                ) { flags ->
                    if (flags.containsKey("uid") && flags.containsKey("ua")) null
                    else join("hf 15 restore", flags["uid"], flags["ua"], flags["opt"], "-f $path")
                },
                simple("eload", "Load to emulator", "hf 15 eload -f $path"),
                simple("sim", "Simulate", "hf 15 eload -f $path; hf 15 sim")
            )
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
                view("hf felica view -f $path"),
                simple("sim", "Simulate", "hf felica sim -f $path")
            )
            DumpKind.TOPAZ -> listOf(
                view("hf topaz view -f $path"),
                simple("sim", "Simulate", "hf topaz sim -f $path")
            )
            DumpKind.DESFIRE -> listOf(
                view("hf mfdes view -f $path"),
                simple("eload", "Load to emulator", "hf mfdes eload -f $path"),
                simple("sim", "Simulate", "hf mfdes eload -f $path; hf mfdes sim")
            )
            DumpKind.NTAG424 -> listOf(view("hf ntag424 view -f $path"))
            DumpKind.FUDAN -> listOf(view("hf fudan view -f $path"))
            DumpKind.XEROX -> listOf(view("hf xerox view -f $path"))
            DumpKind.CEPAS -> listOf(view("hf cepas view -f $path"))
            DumpKind.CHINA_TRANSIT -> listOf(view("hf gp transit view -f $path"))
            DumpKind.LTO -> listOf(write("restore", "Restore to tag") { "hf lto restore -f $path" })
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
            DumpKind.HITAG2 -> listOf(
                view("lf hitag view -f $path"),
                simple("paxton", "Paxton view", "lf paxton view -f $path"),
                write(
                    "restore", "Restore to tag",
                    listOf(
                        ActionInput.Hex("key", "Password (4 bytes) or crypto key (6 bytes)", "-k", setOf(4, 6)),
                        ActionInput.Toggle("force", "Write even if the configuration byte looks wrong", "--force")
                    )
                ) { join("lf hitag restore -f $path", it["key"], it["force"]) },
                simple("eload", "Load to emulator", "lf hitag eload -2 -f $path"),
                simple("sim", "Simulate", "lf hitag eload -2 -f $path; lf hitag sim -2")
            )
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
            DumpKind.HITAG3 -> listOf(view("lf hitag ht3 view -f $path"))
            DumpKind.HITAGAES -> listOf(view("lf hitag aes view -f $path"))
            DumpKind.HITAGPRO -> listOf(view("lf hitag pro view -f $path"))
            DumpKind.NDEF -> listOf(simple("decode", "Decode NDEF", "nfc decode -f $path"))
            DumpKind.PM3_SAMPLES -> listOf(simple("load", "Load into plot", "data load -f $path"))
            DumpKind.TRACE -> listOf(
                simple("load", "Load trace", "trace load -f $path"),
                VaultAction(
                    "list", "Load and annotate",
                    inputs = listOf(ActionInput.Choice("protocol", "Protocol", TRACE_PROTOCOLS, "raw"))
                ) { values, _ -> "trace load -f $path; trace list -1 -t ${values["protocol"] ?: "raw"}" }
            )
            DumpKind.SCRIPT -> listOf(simple("run", "Run script", "script run $path"))
            else -> emptyList()
        }
    }

    private val TRACE_PROTOCOLS = listOf(
        "raw", "14a", "mf", "mfp", "des", "14b", "15", "iclass", "felica", "legic", "lto", "topaz",
        "7816", "seos", "cryptorf", "calypso", "thinfilm", "fmcos20", "ht1", "ht2", "hts", "htu"
    ).map { it to it }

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

    /** Files that look like client key files in [folders], newest first. */
    fun findKeyFiles(folders: List<File>): List<File> = folders
        .flatMap { folder -> folder.listFiles().orEmpty().toList() }
        .filter { it.isFile && it.extension.equals("bin", ignoreCase = true) && "key" in it.name.lowercase(Locale.US) }
        .sortedByDescending { it.lastModified() }
        .take(24)

    /** Key files big enough for [sectors]; the client reads past the end of shorter ones. */
    fun usableKeyFiles(keyFiles: List<File>, sectors: Int): List<File> =
        keyFiles.filter { it.length() >= sectors * 12L && it.length() % 12L == 0L && unsendableReason(it, DumpKind.MIFARE_KEY_FILE) == null }

    /** The key file that was written alongside [dump]: its name carries the same card UID. */
    fun matchingKeyFile(dump: File, keyFiles: List<File>): File? {
        val uid = Regex("""(?i)-([0-9A-F]{8}|[0-9A-F]{14}|[0-9A-F]{20})(?=[-._])""").find(dump.name)?.groupValues?.get(1)
            ?: return null
        return keyFiles.firstOrNull { it.name.contains(uid, ignoreCase = true) }
    }

    private fun mifareClassic(vault: VaultFile, path: String): List<VaultAction> {
        val size = vault.cardBytes?.size
        val flag = mifareSizeFlag(size) ?: return listOf(view("hf mf view -f $path"))
        val sectors = sectorCount(size!!)
        val keys = usableKeyFiles(vault.keyFiles, if (size == 1152) 16 else sectors)
        val match = matchingKeyFile(vault.file, keys)
        val keyOptions = buildList {
            add(KEYS_FROM_DUMP to "Keys from this dump")
            keys.forEach { add(it.absolutePath to it.name) }
            add(KEYS_CLIENT_DEFAULT to "Client default (hf-mf-<card UID>-key.bin)")
        }
        val dumpBytes = vault.cardBytes
        val blockOption = if (size == 1152) "-q 72" else null
        return buildList {
            add(view("hf mf view -f $path"))
            add(
                VaultAction(
                    "restore", "Restore to card", writesCard = true,
                    inputs = listOf(
                        ActionInput.Choice("keys", "Key file", keyOptions, match?.absolutePath ?: KEYS_FROM_DUMP),
                        ActionInput.Toggle("ka", "The key file holds the card's current keys (--ka)", "--ka"),
                        ActionInput.Toggle("force", "Also write read-only access conditions (--force)", "--force")
                    ),
                    note = "Writes to a card with keys FFFFFFFFFFFF unless --ka is set. Without --ka the key file's " +
                        "keys go into the sector trailers; with it the dump's keys do." +
                        if (size == 1152) " Sectors 16 and 17 of the EV1 dump are not restored." else ""
                ) { values, newFile ->
                    val keyArgument = when (val choice = values["keys"]) {
                        null, KEYS_CLIENT_DEFAULT -> null
                        KEYS_FROM_DUMP -> {
                            val bytes = keyFileFromDump(dumpBytes ?: return@VaultAction null, vault.unknown)
                                ?: return@VaultAction null
                            "-k " + quote(newFile("${vault.file.nameWithoutExtension}-key.bin", bytes).absolutePath)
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
            add(simple("eload", "Load to emulator", join("hf mf eload", flag, blockOption, "-f $path")))
            add(simple("sim", "Simulate", join("hf mf eload", flag, blockOption, "-f $path") + "; hf mf sim $flag"))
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
                note = "By default only user pages are written."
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
                note = "Blocks 0 to 5 hold the serial number, configuration and keys."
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

    private fun view(command: String) = simple("view", "View", command)

    private fun simple(id: String, label: String, command: String) = VaultAction(id, label) { _, _ -> command }

    private fun write(
        id: String,
        label: String,
        inputs: List<ActionInput> = emptyList(),
        note: String? = null,
        command: (Map<String, String>) -> String?
    ) = VaultAction(id, label, writesCard = true, inputs = inputs, note = note) { values, _ ->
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
