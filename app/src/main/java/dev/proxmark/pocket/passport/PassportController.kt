package dev.proxmark.pocket.passport

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.proxmark.pocket.nativebridge.Pm3Launcher
import dev.proxmark.pocket.nativebridge.Pm3Result
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The connected reader, as far as the passport screen needs it. */
internal interface PassportReaderLink {
    /** Why a read cannot start now, or null. */
    fun unavailable(): String?

    suspend fun execute(command: String, onChunk: (String) -> Unit): Pm3Result
    fun cancel()
}

/**
 * State of the passport screen. It lives in memory only: the typed key material
 * is never written anywhere, and dumps stay in the workspace.
 */
internal class PassportController(
    private val launcher: Pm3Launcher,
    private val scratch: File,
    private val reader: PassportReaderLink,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    val store: PassportStore = PassportStore(launcher.userDir)
) : ViewModel() {

    var key by mutableStateOf(PassportKey())

    /** What is running, or null. */
    var working by mutableStateOf<String?>(null)
        private set
    var reading by mutableStateOf(false)
        private set
    var error by mutableStateOf<ReadError?>(null)
    var record by mutableStateOf<PassportRecord?>(null)
        private set
    var report by mutableStateOf("")
        private set

    /** What the client printed during the last read, without key material. */
    var log by mutableStateOf("")
        private set
    var dumps by mutableStateOf<List<File>>(emptyList())
        private set
    var scanNote by mutableStateOf("")

    fun unavailableReason(): String? = launcher.unavailableReason ?: reader.unavailable()

    fun refresh() {
        viewModelScope.launch { dumps = withContext(io) { store.dumps() } }
    }

    fun read() {
        val typed = key
        if (working != null || typed.problem() != null || reader.unavailable() != null) return
        working = "Reading the chip… keep the passport still."
        reading = true
        error = null
        log = ""
        viewModelScope.launch {
            try {
                val dir = withContext(io) {
                    launcher.prepare()
                    store.newDump()
                }
                val received = StringBuilder()
                val result = reader.execute("@private hf emrtd dump ${typed.arguments()} --dir ${dir.absolutePath}") { chunk ->
                    synchronized(received) { received.append(chunk) }
                }
                val text = redact(plainLines(synchronized(received) { received.toString() }.ifEmpty { result.output }))
                log = text.trim()
                val failure = PassportErrors.classify(text.lines())
                if (withContext(io) { holdsDump(dir) }) {
                    withContext(io) { File(dir, READ_LOG).writeText(text) }
                    load(dir)
                    error = failure
                } else {
                    withContext(io) { store.discardIfEmpty(dir) }
                    error = failure ?: result.error?.let { ReadError("The read failed", it) } ?: PassportErrors.NOTHING
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = ReadError("The read failed", e.message ?: "The client could not run.")
            } finally {
                working = null
                reading = false
                refresh()
            }
        }
    }

    fun cancel() {
        if (!reading) return
        error = PassportErrors.CANCELLED
        reader.cancel()
    }

    fun open(dir: File) {
        if (working != null) return
        working = "Opening the dump…"
        error = null
        log = ""
        viewModelScope.launch {
            try {
                log = withContext(io) { File(dir, READ_LOG).takeIf { it.isFile }?.readText().orEmpty() }
                load(dir)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = ReadError("The dump could not be opened", e.message.orEmpty())
            } finally {
                working = null
            }
        }
    }

    private suspend fun load(dir: File) {
        val (loaded, text) = withContext(io) {
            val usable = launcher.takeIf { it.unavailableReason == null }?.also { it.prepare() }
            openDump(usable, dir, File(scratch, "passport-pictures"))
        }
        record = loaded
        report = text
    }

    fun close() {
        record = null
        report = ""
        log = ""
    }

    /** Deletes a record. An open one closes only once its files are confirmed gone. */
    fun delete(dir: File) {
        if (working != null) return
        working = "Deleting the dump…"
        error = null
        viewModelScope.launch {
            try {
                val left = withContext(io) { store.delete(dir) }
                if (left.isNotEmpty()) {
                    error = ReadError("Not everything was deleted", "Still on the phone: ${left.joinToString { it.name }}. Try Delete again.")
                } else if (record?.directory == dir) {
                    close()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = ReadError("The dump could not be deleted", e.message ?: "Its files are still on the phone.")
            } finally {
                working = null
                refresh()
            }
        }
    }

    /** Fills the form from a photo of the data page. It never starts a read by itself. */
    fun scan(recognise: (Pm3Launcher) -> MrzText.Result) {
        if (working != null) return
        working = "Looking for the MRZ in the photo…"
        scanNote = ""
        viewModelScope.launch {
            try {
                val result = withContext(io) {
                    launcher.unavailableReason?.let { throw java.io.IOException(it) }
                    launcher.prepare()
                    recognise(launcher)
                }
                fill(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                scanNote = e.message ?: "The photo could not be read."
            } finally {
                working = null
            }
        }
    }

    fun fill(result: MrzText.Result) {
        val mrz = result.mrz
        if (mrz == null) {
            scanNote = result.reason
            return
        }
        val number = mrz.documentNumber.value
        key = PassportKey(PassportKey.documentInput(number), mrz.dateOfBirth.value, mrz.dateOfExpiry.value, mode = key.mode)
        val doubtful = Mrz.unverifiable(number)
        scanNote = "Filled from the photo, check digits valid." +
            if (doubtful.isEmpty()) "" else
                " Compare the document number: the check digits cannot tell $doubtful from look-alike characters."
    }
}
