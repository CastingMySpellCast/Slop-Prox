package dev.proxmark.pocket.passport

import dev.proxmark.pocket.nativebridge.PM3_APP_SECRET
import dev.proxmark.pocket.nativebridge.Pm3Event
import dev.proxmark.pocket.nativebridge.Pm3Launcher
import dev.proxmark.pocket.nativebridge.Pm3OutputParser
import dev.proxmark.pocket.nativebridge.newMarkerSecret
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/*
 * Runs `hf emrtd` for the passport screen. The key material is personal data:
 * commands carry the @private mark of native/patches, which keeps them and their
 * output out of the client's logs, and nothing here logs or stores it.
 */

internal enum class AuthMode(val label: String, val flag: String) {
    AUTO("Automatic", ""), PACE("PACE only", "--pace"), BAC("BAC only", "--bac")
}

/** The MRZ values or the Card Access Number that unlock a chip, as typed by the holder. */
internal data class PassportKey(
    val documentNumber: String = "",
    val dateOfBirth: String = "",
    val dateOfExpiry: String = "",
    val line2: String = "",
    val can: String = "",
    val mode: AuthMode = AuthMode.AUTO
) {
    private val untouched get() = documentNumber.isEmpty() && dateOfBirth.isEmpty() && dateOfExpiry.isEmpty() && line2.isEmpty()

    /** Why the chip cannot be read with this, or null. */
    fun problem(): String? {
        if (can.isNotEmpty()) {
            return when {
                !untouched -> "Clear the MRZ fields, the CAN replaces them."
                !can.all { it in '0'..'9' } || can.length > 14 -> "The CAN is 1 to 14 digits."
                mode == AuthMode.BAC -> "BAC needs the MRZ, the CAN is a PACE-only password."
                else -> null
            }
        }
        if (line2.isNotEmpty()) {
            if (documentNumber.isNotEmpty() || dateOfBirth.isNotEmpty() || dateOfExpiry.isNotEmpty()) {
                return "MRZ line 2 and the three fields are both filled in. Clear one of them."
            }
            // the client takes the 44 characters of a passport's line 2 only
            if (line2.length != 44) return "MRZ line 2 is ${line2.length} of 44 characters."
            if (!line2.all(::mrzCharacter)) return "MRZ line 2 may only hold 0-9, A-Z and <."
            val number = Mrz.parse(listOf("".padEnd(44, FILLER), line2))?.documentNumber?.value.orEmpty()
            if (number.length > NUMBER_LENGTH) return longNumber(number.length)
            return dateProblem(line2.substring(13, 19))?.let { "Date of birth in line 2: $it." }
                ?: dateProblem(line2.substring(21, 27))?.let { "Date of expiry in line 2: $it." }
        }
        // all three or none: with less the client silently tries without a key
        if (documentNumber.isEmpty()) return "Enter the document number."
        // typed by hand this is most often a slip: the check digit that follows the number came along
        if (documentNumber.length > NUMBER_LENGTH) {
            return "The document number is up to $NUMBER_LENGTH characters: leave out the check digit that follows " +
                "it in the MRZ. If the printed number really is longer, the MRZ cannot open this chip, so use the CAN."
        }
        if (!documentNumber.all(::mrzCharacter)) return "The document number is up to 9 of 0-9, A-Z and <."
        dateProblem(dateOfBirth)?.let { return "Date of birth: $it." }
        dateProblem(dateOfExpiry)?.let { return "Date of expiry: $it." }
        return null
    }

    /** The key arguments of `hf emrtd`. Only valid keys reach a command line. */
    fun arguments(): String {
        problem()?.let { throw IllegalStateException(it) }
        val key = when {
            can.isNotEmpty() -> "--can $can"
            line2.isNotEmpty() -> "-m $line2"
            else -> "-n $documentNumber -d $dateOfBirth -e $dateOfExpiry"
        }
        return if (mode.flag.isEmpty()) key else "$key ${mode.flag}"
    }

    override fun toString() = "PassportKey($mode)"

    companion object {
        /** The client takes this many characters of a document number. */
        const val NUMBER_LENGTH = 9

        /** A cut number would only fail and blame the typing. */
        fun longNumber(length: Int) = "This document number has $length characters and the client takes only " +
            "$NUMBER_LENGTH, so the MRZ cannot open this chip. Use the CAN."

        private fun mrzCharacter(c: Char) = c in '0'..'9' || c in 'A'..'Z' || c == FILLER

        fun dateProblem(value: String): String? {
            if (value.length != 6 || !value.all { it in '0'..'9' }) return "use YYMMDD"
            val month = value.substring(2, 4).toInt()
            if (month !in 1..12) return "the month must be 01-12"
            val days = Mrz.DAYS[month - 1]
            return if (value.substring(4).toInt() in 1..days) null else "the day must be 01-$days"
        }

        // room for the longest number an MRZ holds, so that problem() can say why it will not do
        fun documentInput(text: String) = text.uppercase().filter(::mrzCharacter).take(24)
        fun lineInput(text: String) = text.uppercase().filter(::mrzCharacter).take(44)
        fun digits(text: String, count: Int) = text.filter { it in '0'..'9' }.take(count)
    }
}

/** A failed read in plain words, after tools/ePassport/epassport/pm3/errors.py. */
internal class ReadError(val title: String, val remedy: String)

internal object PassportErrors {
    private class Rule(pattern: String, val error: ReadError, val attempt: Boolean = false) {
        val regex = Regex(pattern, RegexOption.IGNORE_CASE)
    }

    private val NO_DEVICE = ReadError("No Proxmark3 found", "Connect the reader and try again.")
    private val SILENT = ReadError(
        "The chip stopped answering",
        "A command got no reply, so the key was never tested. This is not an MRZ or CAN problem, and no attempt was counted against the chip."
    )
    private val BAC = ReadError(
        "BAC authentication failed",
        "Check the document number and both dates. Dates are YYMMDD: the holder's date of birth, then the date of expiry."
    )
    private val INCOMPLETE = ReadError("Incomplete key", "Document number, date of birth and date of expiry are all needed, or MRZ line 2, or the CAN.")
    private val LOST = ReadError("Lost the chip mid-read", "The chip left the field before the dump finished. Do not move the passport while it reads.")
    private val PARTIAL = ReadError(
        "Part of the chip was not read",
        "What was read is shown. Read again, keeping the passport flat and still."
    )
    private val NO_CARD = ReadError(
        "No passport in the field",
        "Lay the passport flat on the antenna and keep it still. Covers are shielded: open the book so the chip page is over the coil."
    )
    private val CAN = ReadError("Wrong CAN", "The document rejected that Card Access Number. The chip counts wrong attempts and will block the password.")
    private val MRZ = ReadError(
        "The chip rejected the MRZ",
        "Check the document number and both dates. The chip counts wrong attempts and can block the password."
    )
    private val NO_PACE = ReadError(
        "The CAN cannot open this chip",
        "It offers no PACE, which a CAN needs. Use the MRZ: document number, date of birth and date of expiry."
    )
    private val ALGORITHM = ReadError("PACE algorithm rejected", "The document wants an algorithm the client does not offer. Try the MRZ with BAC only.")
    private val PACE = ReadError("PACE authentication failed", "Keep the document still and try again. If it persists, use BAC only with the MRZ.")
    private val PACE_ONLY = ReadError("Document requires PACE", "Enter the Card Access Number printed on the document, or leave the mode on Automatic.")
    val NOTHING = ReadError("The read produced no files", "See the log for what the client said. A mismatched MRZ or CAN lands here.")
    val CANCELLED = ReadError("Cancelled", "The read was cancelled.")
    val DISCONNECTED = ReadError("The reader disconnected", "The read was cut short and nothing of it was kept. Reconnect and read again.")

    /** The BAC fallback asks for the MRZ, which a read with a CAN does not have. */
    private val NO_MRZ = Rule("enforces authentication, but you didn't supply MRZ data", INCOMPLETE, true)

    private val RULES = listOf(
        Rule("Waiting for Proxmark3 to appear|No port found|OFFLINE.*mode|Only offline mode", NO_DEVICE),
        Rule("APDU: no APDU response", SILENT),
        Rule("Did you supply the correct MRZ info|Challenge failed, rnd_ifd does not match|PACE: invalid MRZ data", BAC, true),
        NO_MRZ,
        Rule("Couldn't get challenge|Couldn't reconnect to the document|Secure select got no response|Secure select response failed the MAC check|Failed to read EF_COM", LOST),
        Rule("Couldn't select the MRTD application|Can't select card|No ISO14443-[AB] Card in field|iso14443a card select failed|No known/supported 14a tag", NO_CARD),
        Rule("Couldn't build the MRZ information string|(Date of birth|Expiry) date format is incorrect", INCOMPLETE, true),
        Rule("PACE: invalid CAN|CAN (has to be numeric|length is incorrect)", CAN, true),
        Rule("PACE.*rejected the algorithm|PACE.*offers no algorithm we can do|PACE was forced.*no usable EF_CardAccess", ALGORITHM, true),
        Rule("PACE.*(authentication token is wrong|echoed our ephemeral)|PACE: .*(failed|got no response|malformed|missing data object)", PACE, true),
        Rule("PACE needs a password|mutually exclusive|BAC needs MRZ data", INCOMPLETE, true),
        Rule("PACE.*(only|required|not supported)", PACE_ONLY, true),
        // data groups and EF_SOD; DG3 and DG4 (0103, 0104) are refused to everyone
        Rule("Failed to read (01(0[125-9A-F]|10|1D)\\b|EF_DG(?![34]\\b)\\d+|EF_SOD)", PARTIAL)
    )
    // EF_COM is only read once the chip let us in; the BAC line comes before its last check
    private val OPENED = Regex("Read EF_COM, len", RegexOption.IGNORE_CASE)
    private val SUCCESS = Regex("Authentication with PACE successful|${OPENED.pattern}", RegexOption.IGNORE_CASE)
    private val REJECTED = Regex("PACE: wrong password|step 4 \\(mutual authentication\\) failed \\(6300\\)", RegexOption.IGNORE_CASE)

    fun classify(lines: List<String>, usedCan: Boolean = false): ReadError? {
        // once the files are open, what a given up way in ran into before is no failure of the read
        val counted = lines.dropWhile { !OPENED.containsMatchIn(it) }.ifEmpty { lines }
        fun said(regex: Regex) = counted.any { regex.containsMatchIn(it) }
        // the client tries PACE and falls back to BAC, a later success supersedes an attempt
        val authenticated = said(SUCCESS)
        // what the chip said about the password outranks whatever the fallback then ran into
        if (!authenticated && said(REJECTED)) return if (usedCan) CAN else MRZ
        val rules = if (usedCan) RULES - NO_MRZ else RULES
        return rules.firstOrNull { !(authenticated && it.attempt) && said(it.regex) }?.error
            ?: NO_PACE.takeIf { usedCan && !authenticated && said(NO_MRZ.regex) }
    }
}

private val ANSI = Regex("\u001B(?:[@-Z\\\\-_]|\\[[0-?]*[ -/]*[@-~]|\\][^\u0007]*(?:\u0007|\u001B\\\\))")
private val KEY_MATERIAL = Regex("(?<![\\w-])(--can|-[mnde])(\\s+)(\\S+)")

internal fun plainLines(text: String): String = ANSI.replace(text, "").replace("\r", "")

/**
 * What of the client's output may be shown and kept. Debug lines go: with `client.debug`
 * on they hold the key, what was derived from it and the raw files. Key material of a
 * command line is blanked, should the client ever echo one.
 */
internal fun redact(text: String): String {
    val kept = text.split('\n').filterNot { "[#] " in it }.joinToString("\n")
    return KEY_MATERIAL.replace(kept) { "${it.groupValues[1]}${it.groupValues[2]}<redacted>" }
}

/** The passport dumps of the workspace, one folder per read, named by its time only. */
internal class PassportStore(val userDir: File, private val remove: (File) -> Boolean = File::delete) {
    val root = File(userDir, OWN_FOLDERS)

    fun newDump(now: Date = Date()): File {
        val stamp = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(now)
        var dir = File(root, stamp)
        var suffix = 1
        while (dir.exists()) dir = File(root, "$stamp-${suffix++}")
        if (!dir.mkdirs()) throw IOException("Could not create the dump folder.")
        return dir
    }

    /**
     * Reads of this screen, newest first, then dumps made elsewhere in the
     * workspace: its folders, and the workspace itself where a terminal
     * `hf emrtd dump` writes.
     */
    fun dumps(): List<File> {
        val own = root.listFiles().orEmpty().filter { it.isDirectory && listed(it) }.sortedByDescending { it.name }
        val others = userDir.listFiles().orEmpty().filter { it.isDirectory && it != root }.sortedBy { it.name }
        // a terminal can have dumped several passports into one folder, newest first
        return own + (others + userDir).flatMap { runCatching { recordsIn(it).asReversed() }.getOrDefault(emptyList()) }
    }

    /** What a person calls a saved read: whose it is, and when or where it was made. */
    fun label(dir: File): SavedLabel {
        val holder = runCatching {
            PassportRecord.load(dir).mrz?.let { listOf(it.surname, it.givenNames).filter(String::isNotBlank).joinToString(", ") }
        }.getOrNull().orEmpty()
        val folder = folderOf(dir)
        val made = if (folder.parentFile == root) stamped(folder.name) else null
        return SavedLabel(
            holder.ifEmpty { "Passport dump" },
            when {
                made != null -> "read $made"
                folder == userDir -> "Workspace (terminal dump)"
                else -> "folder ${folder.name}"
            }
        )
    }

    /** The UTC time [newDump] put in a folder's name, in the phone's own time. */
    private fun stamped(name: String): String? = runCatching {
        val utc = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        SimpleDateFormat("d MMM yyyy, HH:mm", Locale.US).format(utc.parse(name)!!)
    }.getOrNull()

    private fun listed(dir: File) = runCatching { files(dir).isNotEmpty() }.getOrDefault(false)

    private fun files(dir: File) = recordFiles(dir, log = dir.parentFile == root)

    /**
     * Removes the files of one record. Whatever else its folder holds stays, and
     * the folder goes only once it is empty. Returns the files of the record
     * that are still there.
     */
    fun delete(dir: File): List<File> {
        val folder = folderOf(dir)
        val target = folder.canonicalFile
        val base = userDir.canonicalFile
        require(target == base || target.path.startsWith(base.path + File.separator))
        val files = files(dir)
        // the EF_COM that names the record goes last, so that a retry still finds the rest
        files.sortedBy { it == dir }.forEach { if (it != dir || files.all { other -> other == dir || !other.exists() }) remove(it) }
        val left = files.filter { it.exists() }
        // File.delete refuses a folder that still holds something
        if (left.isEmpty() && target != base && target != root.canonicalFile) folder.delete()
        return left
    }

    /** The folder of a read of this screen, with all that is in it. */
    fun discard(dir: File) {
        if (dir.parentFile == root) dir.deleteRecursively()
    }

    /** Folders of reads that got nothing. */
    fun discardIfEmpty(dir: File) {
        if (!holdsDump(dir)) discard(dir)
    }
}

internal data class SavedLabel(val title: String, val detail: String)

/** Pictures of the data groups and the printed report of `hf emrtd info --dir`. */
internal class ClientReport(val text: String, val images: Map<Int, File>)

/**
 * The report without the client's start up lines, its probes for files that carry another
 * suffix, and where it saved scans, which is a temporary folder.
 */
private fun reportLines(text: String): String {
    val lines = text.lines()
    val start = lines.indexOfFirst { " --> hf emrtd info" in it }
    return lines.drop(start + 1)
        .filterNot { "Error - can't find" in it || "bytes to binary file" in it }.joinToString("\n").trim()
}

private val SCANS = listOf("FrontOfDocument", "BackOfDocument", "ProofOfCitizenship")

/**
 * `hf emrtd info --dir` in a client of its own, offline and incognito: nothing
 * reaches the terminal, history or logs. The client also decodes JPEG2000
 * pictures, which Android cannot.
 */
internal fun clientReport(launcher: Pm3Launcher, dir: File, scratch: File, timeoutMs: Long = 60_000): ClientReport {
    scratch.deleteRecursively()
    if (!scratch.mkdirs()) throw IOException("Could not create a temporary folder.")
    try {
        val text = ByteArrayOutputStream()
        val pictures = ArrayList<Pm3Event.Picture>()
        // the report prints what the chip holds, which must not pass for the client's events
        val secret = newMarkerSecret()
        val parser = Pm3OutputParser(
            secret,
            { data, start, length -> text.write(data, start, length) },
            { if (it is Pm3Event.Picture && it.action == "add") pictures.add(it) }
        )
        // the client splits a line at every ';' and ends a quoted word at either quote:
        // a folder it would misread is read from a copy
        var source = folderOf(dir)
        val own = recordFiles(dir)
        // several passports in one folder: the client only reads the unmarked names
        val shared = source != dir || recordsIn(source).size > 1
        if (shared || source.absolutePath.any { it == ';' || it == '"' || it == '\'' || it.isISOControl() }) {
            source = File(scratch, "dump")
            own.forEach { it.copyTo(File(source, it.name.replaceFirst(copyMark(it.name), "")), overwrite = true) }
        }
        // files the client saves on the way, such as DG12's scans, go to the scratch folder
        val process = launcher.startTool(
            "proxmark3", listOf("--incognito", "-c", "hf emrtd info --dir \"${source.absolutePath}\""), 100,
            mapOf("PM3_GUI_DIR" to scratch.absolutePath, "PM3_USER_DIR" to scratch.absolutePath, PM3_APP_SECRET to secret)
        )
        val watchdog = thread(isDaemon = true) {
            try {
                if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) process.destroy()
            } catch (_: InterruptedException) {
            }
        }
        try {
            val buffer = ByteArray(16 * 1024)
            process.inputStream.use { input ->
                while (true) {
                    val n = try {
                        input.read(buffer)
                    } catch (_: IOException) {
                        -1
                    }
                    if (n < 0) break
                    parser.feed(buffer, n)
                }
            }
            process.waitFor()
        } finally {
            watchdog.interrupt()
            process.destroy()
        }
        // the scans are kept beside the record they came from, once
        for (file in scratch.listFiles().orEmpty()) {
            // not where several passports lie together: nothing would tell whose a scan is
            if (file.isFile && !shared && SCANS.any(file.name::startsWith) && !File(dir, file.name).exists()) file.copyTo(File(dir, file.name))
        }
        val images = HashMap<Int, File>()
        for (picture in pictures) {
            // titles are "DG2 - Encoded Face" and the like
            val number = picture.title.removePrefix("DG").takeWhile { it.isDigit() }.toIntOrNull() ?: continue
            val drawn = File(scratch, picture.file)
            if (drawn.parentFile != scratch || !drawn.isFile) continue
            val kept = pictureFile(dir, number, drawn.extension)
            drawn.copyTo(kept, overwrite = true)
            images[number] = kept
        }
        return ClientReport(reportLines(plainLines(text.toString("UTF-8"))), images)
    } finally {
        scratch.deleteRecursively()
    }
}

/** Where a picture of [record] is kept, marked like the EF_COM it belongs to. */
internal fun pictureFile(record: File, number: Int, extension: String) = File(
    folderOf(record), "EF_DG$number${if (record == folderOf(record)) "" else copyMark(record.name)}-picture.$extension"
)

/** A JPEG inside a data group, for dumps the client cannot report on. */
internal fun carveJpeg(data: ByteArray): ByteArray? {
    for (i in 0 until data.size - 3) {
        if (data[i] == 0xFF.toByte() && data[i + 1] == 0xD8.toByte() && data[i + 2] == 0xFF.toByte()) return data.copyOfRange(i, data.size)
    }
    return null
}

/** The dump as a record, with its pictures. */
internal fun openDump(launcher: Pm3Launcher?, dir: File, scratch: File): Pair<PassportRecord, String> {
    val record = PassportRecord.load(dir)
    var report = ""
    if (launcher != null && record.has("EF_COM")) {
        runCatching { clientReport(launcher, dir, scratch) }.onSuccess {
            report = it.text
            record.images.putAll(it.images)
        }.onFailure { record.warnings.add("The client's report failed: ${it.message}") }
    }
    for (number in intArrayOf(2, 5, 7)) {
        if (record.images[number] != null || !record.hasDg(number)) continue
        val jpeg = record.file("EF_DG$number")?.file?.let { carveJpeg(it.readBytes()) }
        if (jpeg != null) {
            record.images[number] = pictureFile(dir, number, "jpg").apply { writeBytes(jpeg) }
        } else if (number == 2) {
            record.warnings.add("EF_DG2 is present but the portrait could not be decoded.")
        }
    }
    return record to report
}
