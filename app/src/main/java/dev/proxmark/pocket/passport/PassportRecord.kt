package dev.proxmark.pocket.passport

import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec

/*
 * A dump directory of `hf emrtd dump` as one record, decoded from the files as
 * tools/ePassport does (emrtd/dg.py and model.py), never from printed text.
 */

internal enum class FileState(val label: String) {
    PRESENT("present"), ABSENT("not present"), PROTECTED("protected"), UNREADABLE("unreadable")
}

internal class DumpFile(val name: String, val file: File?, var state: FileState, var note: String)

/** The files pm3 writes, after dg_table in client/src/cmdhfemrtd.c. */
private val DUMP_FILES = listOf(
    "EF_COM" to "Header and Data Group Presence Information",
    "EF_DG1" to "Details recorded in MRZ",
    "EF_DG2" to "Encoded Face",
    "EF_DG3" to "Encoded Finger(s)",
    "EF_DG4" to "Encoded Eye(s)",
    "EF_DG5" to "Displayed Portrait",
    "EF_DG6" to "Reserved for Future Use",
    "EF_DG7" to "Displayed Signature or Usual Mark",
    "EF_DG8" to "Data Feature(s)",
    "EF_DG9" to "Structure Feature(s)",
    "EF_DG10" to "Substance Feature(s)",
    "EF_DG11" to "Additional Personal Detail(s)",
    "EF_DG12" to "Additional Document Detail(s)",
    "EF_DG13" to "Optional Detail(s)",
    "EF_DG14" to "Security Options",
    "EF_DG15" to "Active Authentication Public Key Info",
    "EF_DG16" to "Person(s) to Notify",
    "EF_SOD" to "Document Security Object",
    "EF_CardAccess" to "PACE SecurityInfos",
    "EF_CardSecurity" to "PACE SecurityInfos for Chip Authentication Mapping"
)

private val TAG_TO_DG = mapOf(
    0x61 to 1, 0x75 to 2, 0x63 to 3, 0x76 to 4, 0x65 to 5, 0x66 to 6, 0x67 to 7, 0x68 to 8,
    0x69 to 9, 0x6A to 10, 0x6B to 11, 0x6C to 12, 0x6D to 13, 0x6E to 14, 0x6F to 15, 0x70 to 16
)

private val BIN_SUFFIXES = listOf(".bin", ".BIN", ".Bin", "")

internal fun dumpFile(record: File, name: String): File? {
    val files = recordFiles(record)
    val copy = Regex("${Regex.escape(name)}(-\\d+)?")
    return BIN_SUFFIXES.firstNotNullOfOrNull { suffix ->
        files.filter { it.name.endsWith(suffix) && copy.matches(it.name.removeSuffix(suffix)) }.minByOrNull { it.name.length }
    }
}

private const val DATA_NAMES = "(?:EF_(?:COM|DG(?:1[0-6]|[1-9])|SOD|CardAccess|CardSecurity))"

/*
 * Everything a read leaves in its folder: the data files under each suffix that
 * dumpFile reads, the pictures and signature object `hf emrtd` writes beside
 * them, its -001 copies, and the pictures the viewer decodes itself.
 */
private val RECORD_FILE = Regex(
    "(?:$DATA_NAMES|FrontOfDocument|BackOfDocument|ProofOfCitizenship)(?:-\\d+)?\\.(?:bin|BIN|Bin|jpg|jp2|jpc|p7b|bmp)" +
        "|$DATA_NAMES(?:-\\d+)?|EF_DG\\d+(?:-\\d+)?-picture\\.\\w+"
)

/*
 * A record is named by its folder. A terminal `hf emrtd dump` run again in the same
 * folder keeps the earlier files and writes -001 copies, so a folder can hold several
 * passports: the first is still named by the folder, each later one by its EF_COM.
 */

/** The folder that holds [record]'s files. */
internal fun folderOf(record: File): File =
    if (COM.matches(record.name)) record.parentFile ?: record else record

/** Where the passport screen makes a folder for each read, in the workspace. */
internal const val OWN_FOLDERS = "passports"

private val COM = Regex("EF_COM(-\\d+)?(\\.(bin|BIN|Bin))?")
// group 1 is the mark of the EF_COM the picture goes with
private val PICTURE = Regex("EF_DG\\d+(-\\d+)?-picture\\.\\w+")
private val COPY = Regex("-(\\d+)(?=\\.|$)")

/** The "-001" that tells [name] apart from the first file of its kind, or "". */
internal fun copyMark(name: String): String = COPY.find(name)?.value.orEmpty()

private fun copyNumber(name: String) = COPY.find(name)?.groupValues?.get(1)?.toIntOrNull() ?: 0

/**
 * The files of each passport in [folder]. A dump starts with EF_COM (after EF_CardAccess)
 * and writes the rest behind it, so a file belongs to the EF_COM written last before it.
 */
private fun passports(folder: File): List<Pair<File?, List<File>>> {
    val entries = folder.listFiles() ?: if (folder.isDirectory) throw IOException("The folder cannot be read.") else return emptyList()
    val files = entries.filter { it.isFile && RECORD_FILE.matches(it.name) }.sortedBy { it.name }
    val starts = files.filter { COM.matches(it.name) }.sortedWith(compareBy({ it.lastModified() }, { copyNumber(it.name) }))
    // a folder of the passport screen's own holds the one read it was made for
    if (starts.size < 2 || folder.parentFile?.name == OWN_FOLDERS) return listOf(starts.firstOrNull() to files)
    val owner = files.groupBy { file ->
        val time = file.lastModified()
        when {
            COM.matches(file.name) -> file
            // made by the viewer later, and named after the dump it came from
            PICTURE.matches(file.name) -> {
                val mark = PICTURE.matchEntire(file.name)!!.groupValues[1]
                starts.firstOrNull { copyMark(it.name) == mark } ?: starts.first()
            }
            // read before the dump begins
            file.name.startsWith("EF_Card") -> starts.firstOrNull { it.lastModified() >= time } ?: starts.last()
            else -> starts.lastOrNull { it.lastModified() <= time } ?: starts.first()
        }
    }
    return starts.map { it to owner[it].orEmpty() }
}

/** The mark of [record]'s own EF_COM, which the first record, named by its folder, has too. */
internal fun comMark(record: File): String {
    val com = if (record != folderOf(record)) record
        else runCatching { passports(record).firstOrNull()?.first }.getOrNull()
    return com?.let { copyMark(it.name) }.orEmpty()
}

/** One name for every passport in [folder], oldest first. */
internal fun recordsIn(folder: File): List<File> {
    val found = passports(folder)
    return found.mapIndexedNotNull { index, (com, files) ->
        if (files.isEmpty()) null else if (index == 0) folder else com
    }
}

/**
 * The files of the passport [record] names, the one inventory that both the list
 * and deletion go by. [log] is the read log, ours only in a folder of our own.
 */
internal fun recordFiles(record: File, log: Boolean = false): List<File> {
    val folder = folderOf(record)
    val found = passports(folder)
    val files = if (record == folder) found.firstOrNull()?.second.orEmpty()
        else found.firstOrNull { it.first == record }?.second.orEmpty()
    val note = File(folder, READ_LOG)
    return if (log && note.isFile) files + note else files
}

internal const val READ_LOG = "pm3.log"

/** What a chip shows anyone, before it has accepted a key. */
private val OPEN_FILES = setOf("EF_CardAccess", "EF_CardSecurity")

/** True for a record that holds something of the document itself. */
internal fun holdsDump(directory: File): Boolean =
    DUMP_FILES.any { (name, _) -> name !in OPEN_FILES && dumpFile(directory, name) != null }

internal const val NOT_ON_CHIP = "not on chip"

internal class PersonalDetails(val fields: Map<String, String>) {
    operator fun get(key: String) = fields[key].orEmpty()
}

internal class PassportRecord(val directory: File) {
    var mrz: Mrz? = null
    var ldsVersion = ""
    var unicodeVersion = ""
    var presentDgs: List<Int> = emptyList()
    var personal = PersonalDetails(emptyMap())
    var document = PersonalDetails(emptyMap())
    var optional: List<Pair<String, String>> = emptyList()
    var protocols: List<String> = emptyList()
    var pace: List<String> = emptyList()
    var aaKey = ""
    var sod = SodInfo(false, "EF_SOD was not dumped.")
    var files: List<DumpFile> = emptyList()

    /** Pictures as JPEG or a decoded file, by data group number. */
    val images = HashMap<Int, File>()
    val warnings = ArrayList<String>()

    fun file(name: String) = files.firstOrNull { it.name == name }
    fun has(name: String) = file(name)?.state == FileState.PRESENT
    fun hasDg(number: Int) = has("EF_DG$number")
    val isEmpty: Boolean get() = files.none { it.state == FileState.PRESENT }

    // DG11 and DG12 are optional: say "not on chip" rather than show nothing
    private fun onChip(value: String, dg: Int) = value.ifEmpty { if (hasDg(dg)) "" else NOT_ON_CHIP }

    val placeOfBirth get() = onChip(personal["place_of_birth"], 11)
    val issuingAuthority get() = onChip(document["issuing_authority"], 12)
    val dateOfIssue get() = onChip(Mrz.longDate(document["date_of_issue"]), 12)

    val fullDateOfBirth: String
        get() = Mrz.longDate(personal["full_date_of_birth"]).ifEmpty { mrz?.birthText.orEmpty() }

    private val mrzNumber: String get() = mrz?.optionalData?.value?.replace(FILLER, ' ')?.trim().orEmpty()

    /** Poland's national number, which DG13 carries under a tag of its own. */
    private val pesel: String
        get() = if (mrz?.nationality != "POL") "" else
            optional.firstOrNull { it.first == "5F70" && isPesel(it.second) }?.second.orEmpty()

    /** DG11, else the MRZ's optional data, where several states put the national number. */
    val personalNumber: String
        get() = personal["personal_number"].ifEmpty { mrzNumber }.ifEmpty { pesel }.ifEmpty { onChip("", 11) }

    val personalNumberSource: String
        get() = when {
            personal["personal_number"].isNotEmpty() -> "DG11"
            mrzNumber.isNotEmpty() -> "MRZ"
            pesel.isNotEmpty() -> "DG13"
            else -> ""
        }

    override fun toString() = "PassportRecord"

    companion object {
        fun isPesel(value: String): Boolean {
            if (value.length != 11 || !value.all { it in '0'..'9' }) return false
            val weights = intArrayOf(1, 3, 7, 9, 1, 3, 7, 9, 1, 3)
            val total = weights.indices.sumOf { (value[it] - '0') * weights[it] }
            return (10 - total % 10) % 10 == value[10] - '0'
        }

        fun load(directory: File): PassportRecord {
            val record = PassportRecord(directory)
            val raw = HashMap<String, ByteArray>()
            record.files = DUMP_FILES.map { (name, note) ->
                val file = dumpFile(directory, name)
                val data = file?.takeIf { it.length() in 1..MAX_FILE }?.readBytes()
                if (data != null) raw[name] = data
                val state = when {
                    data != null -> FileState.PRESENT
                    name == "EF_DG3" || name == "EF_DG4" -> FileState.PROTECTED
                    else -> FileState.ABSENT
                }
                DumpFile(name, file, state, note)
            }
            fun <T> decode(name: String, block: (ByteArray) -> T): T? = raw[name]?.let { data ->
                runCatching { block(data) }.getOrElse {
                    record.warnings.add("$name is present but could not be decoded.")
                    record.file(name)?.state = FileState.UNREADABLE
                    null
                }
            }

            decode("EF_COM") { data ->
                val nodes = Tlv.parse(data)
                record.ldsVersion = dotted(Tlv.find(nodes, 0x5F01)?.value)
                record.unicodeVersion = dotted(Tlv.find(nodes, 0x5F36)?.value)
                record.presentDgs = Tlv.find(nodes, 0x5C)?.value.orEmptyBytes().toList()
                    .mapNotNull { TAG_TO_DG[it.toInt() and 0xFF] }.distinct().sorted()
            }
            if (raw.isEmpty()) {
                record.warnings.add("No files were read - the dump directory is empty.")
            } else if ("EF_DG1" !in raw) {
                record.warnings.add("EF_DG1 is missing - no MRZ to show.")
            } else {
                record.mrz = decode("EF_DG1") { data ->
                    Tlv.find(Tlv.parse(data), 0x5F1F)?.let { Mrz.parseRun(Tlv.text(it.value).replace(" ", "")) }
                }
                if (record.mrz == null && record.file("EF_DG1")?.state == FileState.PRESENT) {
                    record.warnings.add("EF_DG1 is present but its MRZ could not be decoded.")
                    record.file("EF_DG1")?.state = FileState.UNREADABLE
                }
            }
            decode("EF_DG11") { record.personal = dg11(it) }
            decode("EF_DG12") { record.document = dg12(it) }
            // ICAO leaves DG13 to the issuing state, its values are shown unnamed
            decode("EF_DG13") { data ->
                record.optional = Tlv.parse(data).flatMap { it.children }
                    .filter { !it.constructed && it.tag != 0x5C }.map { it.tagHex to Tlv.text(it.value) }
            }
            decode("EF_DG14") { record.protocols = SecurityInfos.describe(it) }
            decode("EF_DG15") { record.aaKey = describeKey(it) }
            (decode("EF_CardAccess") { SecurityInfos.describe(it) }
                ?: decode("EF_CardSecurity") { SecurityInfos.describe(it) })?.let { record.pace = it }
            record.sod = Sod.parse(raw["EF_SOD"], raw)

            // EF_COM may announce data groups that were not dumped
            val lost = ArrayList<Int>()
            for (number in record.presentDgs) {
                val entry = record.file("EF_DG$number") ?: continue
                if (entry.state == FileState.ABSENT) {
                    entry.state = FileState.UNREADABLE
                    // DG1 has a warning of its own, and only fingerprints and eyes are locked away
                    if (number != 1) lost.add(number)
                }
                if (entry.state != FileState.PRESENT) entry.note += " (announced in EF_COM, not in dump)"
            }
            if (lost.isNotEmpty()) {
                record.warnings.add("${lost.joinToString { "DG$it" }} is on the chip but was not read. " +
                    "Read again and keep the passport still.")
            }
            if (raw.isNotEmpty() && "EF_SOD" !in raw) {
                record.warnings.add("EF_SOD, the signature, was not read, so nothing here can be checked against it.")
            }
            return record
        }

        private const val MAX_FILE = 2L * 1024 * 1024

        private fun ByteArray?.orEmptyBytes() = this ?: ByteArray(0)

        private fun dotted(value: ByteArray?): String {
            val digits = Tlv.text(value.orEmptyBytes()).filter { it in '0'..'9' }
            return digits.chunked(2).joinToString(".")
        }

        /** LDS text: `<` separates words, `<<` parts of a name or an address. */
        private fun clean(raw: ByteArray, numeric: Boolean = false): String {
            val text = Tlv.text(raw)
            if (numeric) {
                if (text.isNotEmpty() && text.all { it in '0'..'9' }) return text
                // some chips pack dates as BCD
                if (raw.size == 4) return raw.joinToString("") { "%02x".format(it) }
            }
            return text.replace("<<", ", ").replace('<', ' ').trim().trimEnd(',').trim()
        }

        private fun fields(data: ByteArray, tags: Map<Int, String>, otherTag: Int): PersonalDetails {
            val nodes = Tlv.parse(data)
            val out = LinkedHashMap<String, String>()
            for ((tag, key) in tags) {
                val hit = Tlv.find(nodes, tag) ?: continue
                out[key] = clean(hit.value, numeric = key.endsWith("date_of_birth") || key.startsWith("date"))
            }
            Tlv.find(nodes, 0xA0)?.findAll(otherTag)?.map { clean(it.value) }?.filter { it.isNotEmpty() }
                ?.let { if (it.isNotEmpty()) out["other"] = it.joinToString(", ") }
            return PersonalDetails(out)
        }

        private fun dg11(data: ByteArray) = fields(
            data, mapOf(
                0x5F0E to "full_name", 0x5F10 to "personal_number", 0x5F11 to "place_of_birth",
                0x5F2B to "full_date_of_birth", 0x5F42 to "address", 0x5F12 to "telephone",
                0x5F13 to "profession", 0x5F14 to "title", 0x5F15 to "personal_summary",
                0x5F18 to "custody_information"
            ), 0x5F0F
        )

        private fun dg12(data: ByteArray) = fields(
            data, mapOf(
                0x5F19 to "issuing_authority", 0x5F26 to "date_of_issue", 0x5F1B to "endorsements",
                0x5F1C to "tax_exit_requirements", 0x5F55 to "personalization_time",
                0x5F56 to "personalization_device"
            ), 0x5F1A
        )

        /** The active authentication key of DG15, a SubjectPublicKeyInfo under tag 6F. */
        private fun describeKey(data: ByteArray): String {
            val node = Tlv.parse(data).firstOrNull()
            val spec = X509EncodedKeySpec(if (node?.tag == 0x6F) node.value else data)
            runCatching {
                val key = KeyFactory.getInstance("RSA").generatePublic(spec) as RSAPublicKey
                return "RSA ${key.modulus.bitLength()} bit"
            }
            runCatching {
                val key = KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
                return "EllipticCurve ${key.params.curve.field.fieldSize} bit"
            }
            // explicit curve parameters are beyond Android's key factory
            val bits = SecurityInfos.pointBits(Tlv.parse(spec.encoded))
            return if (bits != null) "EllipticCurve $bits bit" else "undecodable public key"
        }
    }
}
