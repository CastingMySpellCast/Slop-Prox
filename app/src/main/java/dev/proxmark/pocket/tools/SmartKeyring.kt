package dev.proxmark.pocket.tools

import dev.proxmark.pocket.terminal.AnsiParser
import java.io.File
import java.io.IOException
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
    val keyFile: File?,
    /** Another whole dump saved under this ID holds something else, as one of a copy may. */
    val differs: Boolean = false
) {
    fun isOf(tag: DetectedTag?): Boolean = tag != null && tag.uidOrId.replace(" ", "").equals(uidCompact, ignoreCase = true)
}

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

    // The lines in which the client names a key it has confirmed. Every form below brackets or
    // labels the key explicitly (never a bare run of 12 hex digits), matching the real source
    // (cmdhfmf.c, mifarehost.c) exactly rather than guessing at a looser shape.
    private val keyLineRes = listOf(
        // every attack, `hf mf chk` and `autopwn`: "found valid key [ A0A1A2A3A4A5 ]"
        """found\s+(?:valid\s+)?key\s*\[\s*([0-9A-F]{12})\s*]""",
        // `hf mf hardnested`: "| Brute force completed. Key found: FFFFFFFFFFFF |"
        """Brute force completed\. Key found:\s*([0-9A-F]{12})\b""",
        // `hf mf info`: "Sector 0 key A... FFFFFFFFFFFF"
        """\bSector \d+ key [AB]\.\.\.\s+([0-9A-F]{12})\b""",
        // keys recovered from a reader, `hf mf sim` and `hf mf sniff`
        """\bSector [0-9A-F]+ key [AB] \[\s*([0-9A-F]{12})\s*]""",
        """trying authenticate with: Key [AB], sector \d+: \[([0-9A-F]{12})]""",
        """\bKey\s*[AB]\s*[:=]\s*([0-9A-F]{12})\b"""
    ).map { Regex(it, RegexOption.IGNORE_CASE) }

    // rows of the key table of `chk`, `fchk`, `autopwn` and `nested` (print_key_table, cmdhfmf.c):
    // "[+]  000 | 003 | FFFFFFFFFFFF | 1 | ------------ | 0" -- a key that wasn't found is always
    // printed as the dash placeholder, never as a hex string, so validHex12 alone (below) already
    // excludes an unfound column without needing to also check its result digit/letter.
    private val tableRowRe = Regex(
        """^(?:\[\+])?[ \t]*\d{3} \| \d{3} \| ([0-9A-F]{12}|-{12}) \| [^|\s] \| ([0-9A-F]{12}|-{12}) \| [^|\s]""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
    )
    private val validHex12 = Regex("""^[0-9A-F]{12}$""")
    private const val SMART_HEADER = "# Proxmark Pocket auto-merged smart keyring (personal + saved dumps + defaults)"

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

        val vaultCandidates = pm3Dir.listFiles().orEmpty()
            .filter { f ->
                f.isFile && f.length() in 12L..65_536L &&
                    f.extension.lowercase(Locale.US) in setOf("bin", "mfd", "eml", "json", "nfc", "mct")
            }
            .sortedByDescending { it.lastModified() }
            .asSequence()
            .filter(::holdsMifareKeys)
            .take(48)
            .toList()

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

        // A dictionary of this name that this function did not write is the user's: keep it beside the merged one.
        if (smartFile.isFile && !isGenerated(smartFile)) {
            val kept = SafeFiles.uniqueFile(dictDir, "$SMART_DICT_NAME-user.dic")
            if (!smartFile.renameTo(kept)) throw IOException("Cannot move ${smartFile.name} aside")
            ordered.addAll(KeyDictionaryStore.read(kept).keys.filter(validHex12::matches))
        }

        // Keys someone added to the merged file itself move to the personal list, or this rebuild would drop them
        val writtenList = File(dictDir, "$SMART_DICT_NAME.generated")
        if (smartFile.isFile && isGenerated(smartFile) && writtenList.isFile) {
            val written = writtenList.readLines().toHashSet()
            val added = KeyDictionaryStore.read(smartFile).keys.filter { validHex12.matches(it) && it !in written }
            if (added.isNotEmpty()) {
                if (!customFile.exists()) KeyDictionaryStore.createDictionary(dictDir, CUSTOM_DICT_NAME)
                KeyDictionaryStore.addKeys(customFile, added.joinToString("\n"))
            }
        }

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
            appendLine(SMART_HEADER)
            for (k in ordered) appendLine(k)
        }
        SafeFiles.writeAtomic(smartFile, content.toByteArray(Charsets.UTF_8))
        SafeFiles.writeAtomic(writtenList, ordered.joinToString("\n").toByteArray(Charsets.UTF_8))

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
        for (re in keyLineRes) {
            for (m in re.findAll(clean)) found.add(m.groupValues[1].uppercase(Locale.US))
        }
        for (m in tableRowRe.findAll(clean)) {
            for (key in listOf(m.groupValues[1], m.groupValues[2])) {
                val upper = key.uppercase(Locale.US)
                if (validHex12.matches(upper)) found.add(upper)
            }
        }
        return found.toList()
    }

    /**
     * Whether keys may be collected from [file] without being asked: a MIFARE Classic dump or key file that is
     * known to be one. Another family's dump can have the very same length, and its bytes are not keys.
     */
    private fun holdsMifareKeys(file: File): Boolean {
        val identity = DumpType.identify(file)
        return identity.kind == DumpKind.MIFARE_KEY_FILE ||
            (identity.kind == DumpKind.MIFARE_CLASSIC && !identity.isGuess)
    }

    private fun isGenerated(file: File): Boolean =
        runCatching { file.bufferedReader().use { it.readLine() } }.getOrNull() == SMART_HEADER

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
            if (f.isFile && holdsMifareKeys(f)) {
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

    // far more than any card holds; a larger file is not compared
    private const val MAX_COMPARED = 64 * 1024L

    /** Looks up whether a card UID already has a saved dump (and optional keyfile) in `~/.proxmark3/`. */
    fun findExistingVaultCard(pm3Dir: File, uidCompact: String): KnownVaultCard? {
        val cleanUid = uidCompact.replace(" ", "").uppercase(Locale.US)
        // a random ID names no card: a file saved under the same one may be any card's
        if (cleanUid.length < 8 || TagParser.isRandomId(cleanUid)) return null
        // the whole UID: a 4 byte one is also the start of 7 byte UIDs, which are other cards
        val named = Regex("(?<![0-9A-F])${Regex.escape(cleanUid)}(?![0-9A-F])")
        val files = pm3Dir.listFiles()?.filter { it.isFile && named.containsMatchIn(it.name.uppercase(Locale.US)) }
            ?: return null
        val kinds = files.associateWith { DumpType.identify(it).kind }
        val dumps = files
            .filter { f ->
                // every candidate already matched cleanUid at the listFiles() filter above; classify
                // by real content (DumpType.identify), not by a filename pattern that a renamed or
                // oddly-named key file could dodge. A key file of no known kind still has its name.
                f.extension.lowercase(Locale.US) in setOf("bin", "mfd", "eml", "json", "nfc", "mct") &&
                    kinds[f] !in CardVault.NOT_CARD_MEMORY &&
                    !(kinds[f] == DumpKind.UNKNOWN && DumpType.isKeyFileName(f.name.lowercase(Locale.US)))
            }
        val matchingDump = dumps
            // What was read before what was edited here, a complete dump before a partial one, then the
            // client's binary form, then the newest.
            .sortedWith(
                compareBy<File> { it.nameWithoutExtension.contains("_edited", ignoreCase = true) }
                    .thenBy { it.nameWithoutExtension.contains("partial", ignoreCase = true) }
                    .thenByDescending { it.extension.equals("bin", ignoreCase = true) }
                    .thenByDescending { it.lastModified() }
            )
            .firstOrNull() ?: return null

        val matchingKey = files
            // a restore's own key file holds the keys of the (maybe edited) copy it writes, not the card's
            .filter { kinds[it] == DumpKind.MIFARE_KEY_FILE && !it.nameWithoutExtension.endsWith("-restore-key") }
            .maxByOrNull { it.lastModified() }

        fun whole(f: File) = !f.nameWithoutExtension.contains("partial", ignoreCase = true) &&
            !f.nameWithoutExtension.contains("_edited", ignoreCase = true) && f.length() <= MAX_COMPARED
        val differs = whole(matchingDump) && dumps.any { other ->
            other != matchingDump && whole(other) && other.extension.equals(matchingDump.extension, ignoreCase = true) &&
                runCatching { !other.readBytes().contentEquals(matchingDump.readBytes()) }.getOrDefault(false)
        }

        return KnownVaultCard(
            uidCompact = cleanUid,
            dumpFile = matchingDump,
            keyFile = matchingKey,
            differs = differs
        )
    }

    internal fun clearCacheForTest() {
        lastSignature = ""
        lastResult = null
    }
}
