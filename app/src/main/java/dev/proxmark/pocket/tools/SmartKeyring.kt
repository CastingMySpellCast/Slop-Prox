package dev.proxmark.pocket.tools

import dev.proxmark.pocket.terminal.AnsiParser
import java.io.File
import java.util.Locale

data class SmartDictBuildResult(
    val file: File,
    val dictName: String,
    val totalKeys: Int,
    val personalKeys: Int
)

data class KnownVaultCard(
    val uidCompact: String,
    val dumpFile: File,
    val keyFile: File?
)

/**
 * Turns the smartphone's storage and CPU into a persistent key brain for `hf mf autopwn`
 * and Phone NFC MIFARE Classic dumps:
 *
 * 1. Auto-merges every key from `custom_keys.dic`, every saved dump/keyfile in `~/.proxmark3/`,
 *    high-hit defaults, and upstream `mfc_default_keys.dic` into `pocket_smart_keys.dic`
 *    (personal/previously-cracked keys tested FIRST).
 * 2. Auto-harvests newly recovered keys after every `autopwn`, `chk`, `fchk`, or Phone NFC dump
 *    back into `custom_keys.dic` so card #2 at the same site cracks in < 1 second.
 * 3. Detects previously-dumped UIDs in the Vault for instant reload or fast verification.
 */
object SmartKeyring {
    const val SMART_DICT_NAME = "pocket_smart_keys"
    const val CUSTOM_DICT_NAME = "custom_keys"

    private val priorityDefaults = listOf(
        "FFFFFFFFFFFF",
        "A0A1A2A3A4A5",
        "D3F7D3F7D3F7",
        "000000000000",
        "B0B1B2B3B4B5",
        "4D3A99C351DD",
        "1A982C7E459A",
        "AABBCCDDEEFF",
        "714C5C886E97",
        "587EE5F9350F",
        "A0478CC39091",
        "533CB6C723F6"
    )

    // Matches upstream `hf mf chk` / `fchk` / `autopwn` / `nested` / `hardnested` recovered key lines:
    // - `[+] found valid key [ A0A1A2A3A4A5 ]`
    // - `[+]  000 | 003 | FFFFFFFFFFFF | 1 | FFFFFFFFFFFF | 1 `              (hf mf chk; sector | block)
    // - `[+]  000 | 003 | FFFFFFFFFFFF | D | FFFFFFFFFFFF | D `             (autopwn, mixed strategies)
    // - `[+] Key A: A0A1A2A3A4A5` / `Key B: FFFFFFFFFFFF`
    //
    // print_key_table's row format (cmdhfmf.c) is `" %03d | %03d | %s | %s | %s | %s"`
    // (sector, block, keyA, resA, keyB, resB): no leading `|`, and a block column
    // between the sector and the keys. Its result column is a plain digit only when
    // every key in the run came from a dictionary/fast check; once any key came
    // from another strategy it switches the whole table to single-letter codes
    // (D/S/U/R/N/H/C/A/P...). Either way a missing key always prints "0" with a
    // dashed key, so any non-zero result marks a found key.
    private val bracketKeyRe = Regex("""found\s+(?:valid\s+)?key[^0-9A-Fa-f]{1,8}([0-9A-Fa-f]{12})\b""", RegexOption.IGNORE_CASE)
    private val tableRowRe = Regex(
        """\d{1,3}\s*\|\s*\d{1,3}\s*\|\s*([0-9A-Fa-f]{12}|-{12})\s*\|\s*([0-9A-Za-z])\s*\|\s*([0-9A-Fa-f]{12}|-{12})\s*\|\s*([0-9A-Za-z])\b"""
    )
    private val labeledKeyRe = Regex("""\bKey\s*[AB]\s*[:=]\s*([0-9A-Fa-f]{12})\b""", RegexOption.IGNORE_CASE)
    private val validHex12 = Regex("""^[0-9A-F]{12}$""")

    @Volatile private var lastSignature: String = ""
    @Volatile private var lastResult: SmartDictBuildResult? = null

    /**
     * Builds (or reuses cached) `dictionaries/pocket_smart_keys.dic` prioritizing:
     * 1) `custom_keys.dic` (keys previously cracked or added by user)
     * 2) Keys embedded inside saved Vault dumps / key files (`~/.proxmark3/`)
     * 3) High-hit factory/MAD/NDEF defaults
     * 4) Upstream `mfc_default_keys.dic`
     */
    fun buildSmartDictionary(pm3Dir: File): SmartDictBuildResult {
        val dictDir = File(pm3Dir, "dictionaries").apply { mkdirs() }
        val customFile = File(dictDir, "$CUSTOM_DICT_NAME.dic")
        val defaultFile = File(dictDir, "mfc_default_keys.dic")
        val smartFile = File(dictDir, "$SMART_DICT_NAME.dic")

        val vaultCandidates = pm3Dir.listFiles()
            ?.filter { f ->
                f.isFile && f.length() in 12L..65_536L &&
                    f.extension.lowercase(Locale.US) in setOf("bin", "mfd", "eml", "json", "nfc", "mct")
            }
            ?.sortedByDescending { it.lastModified() }
            ?.take(48)
            .orEmpty()

        val sig = buildString {
            append(customFile.lastModified()).append(':').append(customFile.length()).append('|')
            append(defaultFile.lastModified()).append(':').append(defaultFile.length()).append('|')
            for (f in vaultCandidates) {
                append(f.name).append(':').append(f.lastModified()).append(':').append(f.length()).append(',')
            }
        }
        val cached = lastResult
        if (cached != null && sig == lastSignature && smartFile.isFile) {
            return cached
        }

        val ordered = LinkedHashSet<String>(4096)

        // 1. User & auto-harvested keys FIRST
        if (customFile.isFile) {
            for (k in KeyDictionaryStore.read(customFile).keys) {
                if (validHex12.matches(k)) ordered.add(k)
            }
        }

        // 2. Keys from recent Vault dumps / key files
        for (f in vaultCandidates) {
            runCatching {
                for (k in DumpInterop.extractKeysFromFile(f)) {
                    val up = k.uppercase(Locale.US)
                    if (validHex12.matches(up)) ordered.add(up)
                }
            }
        }
        val personalCount = ordered.size

        // 3. Top high-hit defaults
        for (k in priorityDefaults) ordered.add(k)

        // 4. Full upstream default dictionary
        if (defaultFile.isFile) {
            for (k in KeyDictionaryStore.read(defaultFile).keys) {
                if (validHex12.matches(k)) ordered.add(k)
            }
        }

        val content = buildString(ordered.size * 13 + 128) {
            appendLine("# Proxmark Pocket auto-merged smart keyring (personal + Vault + defaults)")
            for (k in ordered) appendLine(k)
        }
        smartFile.writeText(content)

        val res = SmartDictBuildResult(
            file = smartFile,
            dictName = SMART_DICT_NAME,
            totalKeys = ordered.size,
            personalKeys = personalCount
        )
        lastSignature = sig
        lastResult = res
        return res
    }

    /** Extracts recovered 12-hex MIFARE Classic keys from raw Iceman console text. */
    fun extractKeysFromOutput(rawOutput: String): List<String> {
        val clean = AnsiParser.stripAnsi(rawOutput)
        if (clean.isBlank()) return emptyList()
        val found = LinkedHashSet<String>()
        for (m in bracketKeyRe.findAll(clean)) {
            found.add(m.groupValues[1].uppercase(Locale.US))
        }
        for (m in tableRowRe.findAll(clean)) {
            val kA = m.groupValues[1].uppercase(Locale.US)
            val okA = m.groupValues[2] != "0"
            val kB = m.groupValues[3].uppercase(Locale.US)
            val okB = m.groupValues[4] != "0"
            if (okA && validHex12.matches(kA)) found.add(kA)
            if (okB && validHex12.matches(kB)) found.add(kB)
        }
        for (m in labeledKeyRe.findAll(clean)) {
            found.add(m.groupValues[1].uppercase(Locale.US))
        }
        return found.toList()
    }

    /**
     * Automatically harvests newly recovered keys from saved dump/key files AND command output
     * into `dictionaries/custom_keys.dic`, returning how many brand-new keys were added.
     */
    fun autoHarvestKeys(
        pm3Dir: File,
        dumpFile: String?,
        keyFile: String?,
        rawOutput: String
    ): Int {
        val harvested = LinkedHashSet<String>()
        listOfNotNull(keyFile, dumpFile).forEach { path ->
            val f = if (File(path).isAbsolute) File(path) else File(pm3Dir, path)
            if (f.isFile) {
                runCatching {
                    for (k in DumpInterop.extractKeysFromFile(f)) {
                        val up = k.uppercase(Locale.US)
                        if (validHex12.matches(up)) harvested.add(up)
                    }
                }
            }
        }
        harvested.addAll(extractKeysFromOutput(rawOutput))
        if (harvested.isEmpty()) return 0

        val dictDir = File(pm3Dir, "dictionaries").apply { mkdirs() }
        val customFile = File(dictDir, "$CUSTOM_DICT_NAME.dic")
        if (!customFile.exists()) {
            KeyDictionaryStore.createDictionary(dictDir, CUSTOM_DICT_NAME)
        }
        val (added, _) = KeyDictionaryStore.addKeys(customFile, harvested.joinToString("\n"))
        if (added > 0) {
            lastSignature = "" // invalidate cached smart dict so next autopwn includes the new keys
        }
        return added
    }

    /** Looks up whether a card UID already has a saved dump (and optional keyfile) in `~/.proxmark3/`. */
    fun findExistingVaultCard(pm3Dir: File, uidCompact: String): KnownVaultCard? {
        val cleanUid = uidCompact.replace(" ", "").uppercase(Locale.US)
        if (cleanUid.length < 8) return null
        val files = pm3Dir.listFiles()?.filter { it.isFile } ?: return null
        val matchingDump = files
            .filter { f ->
                val upper = f.name.uppercase(Locale.US)
                upper.contains(cleanUid) &&
                    !upper.contains("-KEY.") &&
                    f.extension.lowercase(Locale.US) in setOf("bin", "mfd", "eml", "json", "nfc", "mct")
            }
            .sortedWith(
                compareByDescending<File> { it.extension.equals("bin", ignoreCase = true) }
                    .thenByDescending { it.lastModified() }
            )
            .firstOrNull() ?: return null

        val matchingKey = files
            .filter { f ->
                val upper = f.name.uppercase(Locale.US)
                upper.contains(cleanUid) && upper.contains("KEY") &&
                    f.extension.lowercase(Locale.US) in setOf("bin", "dic")
            }
            .maxByOrNull { it.lastModified() }

        return KnownVaultCard(
            uidCompact = cleanUid,
            dumpFile = matchingDump,
            keyFile = matchingKey
        )
    }

    internal fun clearCacheForTest() {
        lastSignature = ""
        lastResult = null
    }
}
