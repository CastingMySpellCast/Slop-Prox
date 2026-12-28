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
import dev.proxmark.pocket.terminal.AnsiParser
import dev.proxmark.pocket.terminal.TerminalLine
import dev.proxmark.pocket.terminal.TerminalLineBuffer
import java.io.File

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
    data class Outcome(val ok: Boolean, val message: String, val file: File? = null)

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

    fun start(title: String, oneShot: Boolean) {
        buffer.clear()
        lines = emptyList()
        answeredPrompt = null
        waitingForEnter = false
        outcome = null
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

/** The user's own images, copied where the flasher can read them. */
class StagedImages(val files: List<File>, val unreadable: List<String>) {
    val error: String?
        get() = if (unreadable.isEmpty()) null
        else "Nothing was flashed. Could not read, or larger than 8 MiB: ${unreadable.joinToString(", ")}"
}

/** Copies each picked image into its own directory below [root], so equal names stay apart. */
internal fun stageImages(resolver: ContentResolver, uris: List<Uri>, root: File): StagedImages {
    val files = mutableListOf<File>()
    val unreadable = mutableListOf<String>()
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
        if (staged != null) files.add(staged) else unreadable.add(name ?: "file ${index + 1}")
    }
    return StagedImages(files, unreadable)
}

private fun displayName(resolver: ContentResolver, uri: Uri): String? = runCatching {
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    } ?: uri.lastPathSegment?.substringAfterLast('/')
}.getOrNull()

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

/** Flash backups go to their own folder of the workspace. */
object FlashBackups {
    const val FOLDER = "firmware-backups"
    private val SAVED = Regex("""Saved (\d+) bytes to binary file `([^`]+)`""")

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
