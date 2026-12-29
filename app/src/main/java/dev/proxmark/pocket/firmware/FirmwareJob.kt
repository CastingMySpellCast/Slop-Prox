package dev.proxmark.pocket.firmware

import android.content.ContentResolver
import android.hardware.usb.UsbDevice
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.proxmark.pocket.FileStaging
import dev.proxmark.pocket.Peer
import dev.proxmark.pocket.nativebridge.Pm3OneShot
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.terminal.TerminalLine
import dev.proxmark.pocket.terminal.TerminalLineBuffer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Which reader a firmware job talks to. */
sealed interface FirmwareTarget {
    /** The connected reader, or one on USB that failed to connect or waits in its bootloader. */
    data object Current : FirmwareTarget
    data class Usb(val device: UsbDevice) : FirmwareTarget
    data class Bluetooth(val peer: Peer) : FirmwareTarget
    data class Ble(val address: String, val name: String) : FirmwareTarget
    data class Tcp(val host: String, val port: Int) : FirmwareTarget
}

/** The running or last flash, reboot or memory dump. Main thread only. */
class FirmwareStatus {
    data class Outcome(
        val ok: Boolean,
        /** What happened, and after a failure what to do about it. */
        val message: String,
        /** The backup that was saved. */
        val file: File? = null,
        /** What to offer next. */
        val next: List<NextStep> = emptyList()
    )

    private val buffer = TerminalLineBuffer(maxLines = 300)
    private var answeredPrompt: Long? = null

    var lines by mutableStateOf<List<TerminalLine>>(emptyList())
        private set
    /** The running job's title, or null. */
    var title by mutableStateOf<String?>(null)
        private set
    /** A reboot or dump run, which can be stopped at any time. */
    var oneShot by mutableStateOf(false)
        private set
    /** The flasher asked before writing with an outdated bootloader. */
    var waitingForEnter by mutableStateOf(false)
        private set
    var outcome by mutableStateOf<Outcome?>(null)
        private set
    /** The running or last flash, so that [FlashJob.after] can change and repeat it. */
    var job by mutableStateOf<FlashJob?>(null)
        private set
    /** The running or last reboot or memory dump, to run it again. */
    var operation by mutableStateOf<Pm3OneShot?>(null)
        private set

    /** How the running or last job was told to reach the reader. */
    var way by mutableStateOf<FirmwareTarget?>(null)
        private set

    fun start(
        title: String,
        oneShot: Boolean,
        job: FlashJob? = null,
        operation: Pm3OneShot? = null,
        way: FirmwareTarget? = job?.target
    ) {
        this.way = way
        buffer.clear()
        lines = emptyList()
        answeredPrompt = null
        waitingForEnter = false
        outcome = null
        this.job = job
        this.operation = operation
        this.title = title
        this.oneShot = oneShot
    }

    fun append(chunk: String) {
        buffer.append(chunk)
        lines = buffer.snapshot()
        val prompt = prompt()
        waitingForEnter = title != null && prompt != null && prompt.id != answeredPrompt
    }

    fun answered() {
        answeredPrompt = prompt()?.id
        waitingForEnter = false
    }

    fun finish(outcome: Outcome) {
        title = null
        oneShot = false
        waitingForEnter = false
        this.outcome = outcome
    }

    // the question the flasher waits on is the last thing it printed
    private fun prompt(): TerminalLine? = lines.lastOrNull { AnsiParser.stripAnsi(it.raw).isNotBlank() }
        ?.takeIf { "CTRL-C to cancel" in it.raw }
}

/** One of the user's images, with what it would do to a reader. */
data class StagedImage(val file: File, val elf: ElfImage)

/** The user's own images, copied where the flasher can read them. */
class StagedImages(
    val images: List<StagedImage>,
    val unreadable: List<String>,
    /** Readable files the flasher would refuse. */
    val rejected: List<String> = emptyList()
) {
    val files: List<File> get() = images.map { it.file }

    /** Why nothing of the selection should be flashed, or null. */
    val error: String?
        get() {
            val problems = listOfNotNull(
                unreadable.takeIf { it.isNotEmpty() }?.let {
                    "Could not read, or larger than 8 MiB: ${it.joinToString(", ")}."
                },
                rejected.takeIf { it.isNotEmpty() }?.let {
                    "Not a firmware image (a 32 bit ARM ELF file): ${it.joinToString(", ")}."
                }
            )
            return if (problems.isEmpty()) null else "Nothing was flashed. ${problems.joinToString(" ")}"
        }
}

/**
 * Copies each picked image into its own directory below [root], so equal names stay
 * apart, and checks it. Reads files, so not for the main thread.
 */
internal fun stageImages(resolver: ContentResolver, uris: List<Uri>, root: File): StagedImages {
    val images = mutableListOf<StagedImage>()
    val unreadable = mutableListOf<String>()
    val rejected = mutableListOf<String>()
    uris.forEachIndexed { index, uri ->
        val name = displayName(resolver, uri)
        val staged = runCatching {
            FileStaging.stageStream(
                stream = resolver.openInputStream(uri),
                targetDir = File(root, index.toString()),
                rawName = name,
                fallbackName = "firmware_$index.elf",
                maxBytes = FileStaging.MAX_FIRMWARE_BYTES
            )
        }.getOrNull()
        if (staged == null) {
            unreadable.add(name ?: "file ${index + 1}")
        } else {
            val elf = ElfImage.inspect(staged)
            if (elf != null) images.add(StagedImage(staged, elf)) else rejected.add(name ?: staged.name)
        }
    }
    return StagedImages(images, unreadable, rejected)
}

private fun displayName(resolver: ContentResolver, uri: Uri): String? = runCatching {
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    } ?: uri.lastPathSegment?.substringAfterLast('/')
}.getOrNull()

/**
 * A new directory below [root] for picked images. Earlier ones are removed, except those
 * holding [keep]: the files the last job would flash again on "Try again".
 */
internal fun newStagingDirectory(root: File, keep: List<File>): File {
    root.listFiles()?.forEach { old ->
        if (keep.none { it.startsWith(old) }) old.deleteRecursively()
    }
    var number = 1
    while (File(root, "screen-$number").exists()) number++
    return File(root, "screen-$number").apply { mkdirs() }
}

/** Decimal or 0x hex, optionally with a K or M suffix. */
fun parseByteCount(text: String): Long? {
    val trimmed = text.trim()
    val factor = when (trimmed.lastOrNull()?.uppercaseChar()) {
        'K' -> 1024L
        'M' -> 1024L * 1024
        else -> 1L
    }
    val digits = (if (factor == 1L) trimmed else trimmed.dropLast(1)).trim()
    val value = if (digits.startsWith("0x", ignoreCase = true)) {
        digits.substring(2).toLongOrNull(16)
    } else {
        digits.toLongOrNull()
    }
    return value?.takeIf { it in 0..Long.MAX_VALUE / factor }?.times(factor)
}

/** The typed fields of a backup, checked. [operation] is null while one of them is wrong. */
data class BackupRequest(
    val operation: Pm3OneShot.DumpMemory? = null,
    val addressError: String? = null,
    val lengthError: String? = null,
    val nameError: String? = null
)

/** Flash backups go to their own folder of the workspace. */
object FlashBackups {
    const val FOLDER = "firmware-backups"
    private val SAVED = Regex("""Saved (\d+) bytes to binary file `([^`]+)`""")

    fun defaultName(now: Date = Date()): String =
        "flash-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)}.bin"

    /** [address] and [length] take decimal or 0x hex, with an optional K or M suffix. */
    fun request(workspace: File, name: String, address: String, length: String, raw: Boolean): BackupRequest {
        val start = parseByteCount(address)?.takeIf { it <= 0xFFFF_FFFFL }
        val size = parseByteCount(length)?.takeIf { it in 1..Pm3OneShot.DumpMemory.MAX_LENGTH }
        val nameError = if (name.isBlank()) "Name the backup file." else null
        val operation = if (start != null && size != null && nameError == null) {
            Pm3OneShot.DumpMemory(file(workspace, name).absolutePath, start, size, raw)
        } else {
            null
        }
        return BackupRequest(
            operation,
            addressError = if (start == null) "A number up to 0xFFFFFFFF." else null,
            lengthError = if (size == null) "A number from 1 to ${Pm3OneShot.DumpMemory.MAX_LENGTH / 1024 / 1024}M." else null,
            nameError = nameError
        )
    }

    fun file(workspace: File, name: String): File {
        val safe = FileStaging.sanitizeFileName(name, "flash.bin")
        return File(File(workspace, FOLDER), safe)
    }

    /** The file and size the client reported, which is numbered when the name was taken. */
    fun saved(output: String): Pair<File, Long>? = SAVED.findAll(AnsiParser.stripAnsi(output)).lastOrNull()?.let {
        val bytes = it.groupValues[1].toLongOrNull() ?: return null
        File(it.groupValues[2]) to bytes
    }
}
