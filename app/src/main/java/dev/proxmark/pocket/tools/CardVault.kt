package dev.proxmark.pocket.tools

import dev.proxmark.pocket.nativebridge.Pm3Resources
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Locale
import org.json.JSONObject

/** A file or folder in the user's Proxmark3 directory. */
data class VaultEntry(
    val file: File,
    val relativePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModified: Long,
    /** Null for folders. */
    val identity: DumpIdentity?
)

/** Everything a screen shows about one file. */
class VaultDetail(
    /** What [VaultActions] needs: identity, card bytes, unread bytes and key files. */
    val vaultFile: VaultFile,
    /** The decoded card, when the app knows the layout. */
    val structured: StructuredDump?,
    /** The editable, lossless form; null for the types the editor cannot write. */
    val document: DumpDocument?,
    /** A text or hex preview of the file. */
    val preview: String
) {
    val file: File get() = vaultFile.file
    val identity: DumpIdentity get() = vaultFile.identity
}

/** A dump a phone can write to a card, with the bytes it never read. */
class WriteSource(val file: File, val document: DumpDocument)

/** Two dumps side by side. Bytes listed as unknown were never read: a difference there means nothing. */
class VaultComparison(
    val diff: DumpDiffResult,
    val unknownA: Set<Int>,
    val unknownB: Set<Int>
)

/**
 * The user's cards and files in `$HOME/.proxmark3/`. Every change stays inside [root], and nothing is ever
 * written over: a taken name gets the client's `-001` suffix. These do file work: call them off the main thread.
 */
class CardVault(root: File) {
    val root: File = root.canonicalFile
    val dictionaryDir: File = File(this.root, "dictionaries")

    fun isInside(file: File): Boolean {
        val path = file.canonicalFile.path
        return path == root.path || path.startsWith(root.path + File.separator)
    }

    // [root] is resolved, so a file named through a link has to be as well; a link in the vault stays itself
    private fun resolved(file: File): File = file.absoluteFile.let { File(it.parentFile?.canonicalFile, it.name) }

    /** A folder of the vault by its relative path, or null when it leads outside or is not one. */
    fun folder(relativePath: String): File? =
        (if (relativePath.isBlank()) root else File(root, relativePath)).canonicalFile
            .takeIf { isInside(it) && it.isDirectory }

    /** Folders first, then files, each by name. Hidden files are the client's own and are left out. */
    fun list(relativePath: String = ""): List<VaultEntry> =
        folder(relativePath)?.listFiles().orEmpty()
            .filterNot { it.name.startsWith(".") }
            .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase(Locale.US) }))
            .map(::entry)

    fun entry(file: File): VaultEntry = VaultEntry(
        file = file,
        relativePath = resolved(file).relativeToOrSelf(root).path.replace('\\', '/'),
        isDirectory = file.isDirectory,
        sizeBytes = if (file.isFile) file.length() else 0L,
        lastModified = file.lastModified(),
        identity = if (file.isFile) DumpType.identify(file) else null
    )

    fun open(file: File): VaultDetail {
        if (!file.isFile) throw IOException("${file.name} is no longer there.")
        val identity = DumpType.identify(file)
        val document = DumpDocument.load(file, identity)
        val flipper = if (identity.kind == DumpKind.FLIPPER_RFID) {
            runCatching { DumpInterop.parseFlipperRfid(file.readText()) }.getOrNull()
        } else null
        val keyLengths = if (identity.kind == DumpKind.KEY_DICTIONARY) {
            KeyDictionaryStore.read(file).keys.mapTo(sortedSetOf()) { it.length / 2 }
        } else emptySet<Int>()
        val vaultFile = VaultFile(
            file = file,
            identity = identity,
            cardBytes = document?.bytes ?: DumpInspector.readDumpBytes(file),
            unknown = document?.unknown.orEmpty(),
            zeroFilled = document?.zeroFilled.orEmpty(),
            keyFiles = if (identity.kind == DumpKind.MIFARE_CLASSIC) keyFiles(file) else emptyList(),
            keyLengths = keyLengths,
            flipperKey = flipper,
            jsonStopsAt = document?.takeIf { file.extension.equals("json", ignoreCase = true) && it.unknown.isNotEmpty() }
                ?.let { jsonStopsAt(file, it) }
        )
        val structured = document?.let { DumpInspector.inspectAs(it.bytes, it.kind) } ?: DumpInspector.inspectAnyFile(file)
        return VaultDetail(vaultFile, structured, document, Pm3Resources.formatPreview(file))
    }

    /** The client loads `blocks` from 0 and stops at the first one that is missing or not plain hex. */
    private fun jsonStopsAt(file: File, document: DumpDocument): Int? {
        val blocks = runCatching { JSONObject(file.readText()).optJSONObject("blocks") }.getOrNull() ?: return null
        val width = if (document.kind == DumpKind.MIFARE_CLASSIC) 16 else 4
        return (0 until document.bytes.size / width).firstOrNull { index ->
            !blocks.optString(index.toString()).replace(" ", "").matches(Regex("[0-9A-Fa-f]+"))
        }
    }

    /** Candidate MIFARE Classic key files: beside [near] and in the vault itself, newest first. */
    fun keyFiles(near: File): List<File> = VaultActions.findKeyFiles(folders(near))

    /** Other card dumps [file] can be compared with, newest first. */
    fun comparisonCandidates(file: File): List<File> = folders(file)
        .flatMap { it.listFiles().orEmpty().toList() }
        .filter { it.isFile && !it.name.startsWith(".") && it != resolved(file) }
        .filter { it.extension.lowercase(Locale.US) in DUMP_EXTENSIONS }
        .sortedByDescending { it.lastModified() }
        .asSequence()
        .filter { DumpType.identify(it).kind !in NOT_CARD_MEMORY }
        .take(50)
        .toList()

    /**
     * Dumps of [kind] that can be written to a card, newest first. A file whose type only its length suggests
     * is left out: a key file or another family's dump must not reach a card.
     */
    fun writeSources(kind: DumpKind, limit: Int = 50): List<WriteSource> = root.listFiles().orEmpty()
        .filter { it.isFile && it.extension.lowercase(Locale.US) in DUMP_EXTENSIONS }
        .sortedByDescending { it.lastModified() }
        .asSequence()
        .mapNotNull { file ->
            val identity = DumpType.identify(file)
            if (identity.kind != kind || identity.isGuess) null
            else DumpDocument.load(file, identity)?.let { WriteSource(file, it) }
        }
        .take(limit)
        .toList()

    /** Null when either file holds no card bytes the app can read. */
    fun compare(first: File, second: File): VaultComparison? {
        val identity = DumpType.identify(first)
        val documentA = DumpDocument.load(first, identity)
        val documentB = DumpDocument.load(second)
        val a = documentA?.bytes ?: DumpInspector.readDumpBytes(first) ?: return null
        val b = documentB?.bytes ?: DumpInspector.readDumpBytes(second) ?: return null
        val rowWidth = if (identity.kind == DumpKind.MIFARE_ULTRALIGHT || identity.kind == DumpKind.T55XX) 4 else 16
        return VaultComparison(
            DumpDiff.diff(first.name, a, second.name, b, rowWidth),
            documentA?.unknown ?: DumpInspector.readDump(first)?.unknown.orEmpty(),
            documentB?.unknown ?: DumpInspector.readDump(second)?.unknown.orEmpty()
        )
    }

    /** Copies [bytes] into a folder under a safe form of [name], never over an existing file. */
    fun import(relativeFolder: String, name: String, bytes: ByteArray): File {
        val directory = folder(relativeFolder) ?: throw IOException("That folder is not in the vault.")
        return SafeFiles.writeNew(directory, safeName(name, "imported.bin"), bytes)
    }

    /**
     * Writes [document] in [format] beside its source, under a name that says whether it was edited and whether
     * it has gaps the format cannot express. Never replaces a file, the source included.
     */
    fun save(source: File, document: DumpDocument, format: DumpExportFormat, edited: Boolean): File {
        val data = document.export(format)
            ?: throw IOException("${document.sourceName} cannot be written as ${format.label}.")
        val suffix = (if (edited) "_edited" else "") + (if (document.hidesUnknown(format)) "-partial" else "")
        val directory = source.absoluteFile.parentFile?.takeIf(::isInside) ?: root
        val name = safeName("${source.nameWithoutExtension}$suffix.${format.extension}", "dump.${format.extension}")
        return SafeFiles.writeNew(directory, name, data)
    }

    /**
     * Renames within the same folder. A file keeps its extension, which is what tells the client how to read it;
     * a name already taken gets a number. Returns the file under its new name.
     */
    fun rename(file: File, newName: String): File {
        val source = file.absoluteFile
        if (!source.exists() || !isInside(source) || source.canonicalFile == root) {
            throw IOException("${file.name} cannot be renamed.")
        }
        var name = safeName(newName, source.name)
        val extension = source.extension
        if (source.isFile && extension.isNotEmpty() && !name.endsWith(".$extension", ignoreCase = true)) {
            name = "$name.$extension"
        }
        val target = SafeFiles.uniqueFile(source.parentFile!!, name, own = source)
        if (target == source) return source
        Files.move(source.toPath(), target.toPath())
        DumpGaps.moved(source, target)
        return target
    }

    /** Deletes a file, or a folder with its contents. The vault itself and anything outside it stay. */
    fun delete(file: File): Boolean {
        val target = file.absoluteFile
        if (!target.exists() || !isInside(target) || target.canonicalFile == root) return false
        // Walking does not follow links, so nothing outside the folder can go with it.
        if (target.isFile) DumpGaps.forget(target)
        return runCatching {
            Files.walk(target.toPath()).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
            }
        }.isSuccess
    }

    fun dictionaries(): List<KeyDictionarySummary> = KeyDictionaryStore.listDictionaries(dictionaryDir)

    /** Fails with [FileAlreadyExistsException] when there is a dictionary of the same name already. */
    fun createDictionary(name: String, keys: String = ""): File {
        val existing = File(dictionaryDir, "${KeyDictionaryStore.sanitizeDictionaryName(name)}.dic")
        if (existing.exists()) throw FileAlreadyExistsException(existing, reason = "${existing.name} already exists")
        val file = KeyDictionaryStore.createDictionary(dictionaryDir, name)
        if (keys.isNotBlank()) KeyDictionaryStore.addKeys(file, keys)
        return file
    }

    /** Appends the MIFARE Classic keys of a dump or key file to a dictionary, creating it when needed. */
    fun addKeysFrom(source: File, dictionary: String = SmartKeyring.CUSTOM_DICT_NAME): Int {
        val keys = DumpInterop.extractKeysFromFile(source)
        if (keys.isEmpty()) return 0
        // a dictionary that is there keeps its name, whatever letters it has
        val existing = File(dictionaryDir, "$dictionary.dic").takeIf { File.separatorChar !in dictionary && it.isFile }
        val target = existing ?: KeyDictionaryStore.createDictionary(dictionaryDir, dictionary)
        return KeyDictionaryStore.addKeys(target, keys.joinToString("\n")).first
    }

    private fun folders(near: File): List<File> =
        listOfNotNull(resolved(near).parentFile, root).distinct()

    companion object {
        private val DUMP_EXTENSIONS = setOf("bin", "eml", "mfd", "dump", "json", "nfc", "mct")
        /** Kinds of file that are never a card's dump. */
        internal val NOT_CARD_MEMORY = setOf(
            DumpKind.MIFARE_KEY_FILE, DumpKind.KEY_DICTIONARY, DumpKind.NONCES, DumpKind.SETTINGS,
            DumpKind.DESFIRE_KEYS, DumpKind.MIFARE_PLUS_KEYS, DumpKind.HID_CREDENTIAL
        )

        /** Room for the `-001` of a taken name within the 255 bytes a file system allows. */
        private const val MAX_NAME = 200

        /** Letters, digits, `. _ -` only: nothing the client could read as a second command, and not hidden. */
        fun safeName(name: String, fallback: String): String =
            shortened(name.replace(Regex("[^a-zA-Z0-9._-]"), "_").trimStart('.'), MAX_NAME).ifBlank { fallback }

        /** [name] cut to [max] characters from the end of its stem: the extension says how to read the file. */
        internal fun shortened(name: String, max: Int): String {
            if (name.length <= max) return name
            val dot = name.lastIndexOf('.')
            val extension = if (dot > 0 && name.length - dot <= 16) name.substring(dot) else ""
            return name.take(max - extension.length) + extension
        }
    }
}
