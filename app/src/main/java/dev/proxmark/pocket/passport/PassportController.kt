package dev.proxmark.pocket.passport

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.proxmark.pocket.nativebridge.Pm3Launcher
import dev.proxmark.pocket.nativebridge.Pm3Result
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

private const val CAMERA_PHOTO_AGE_MS = 60 * 60 * 1000L

/** The connected reader, as far as the passport screen needs it. */
internal interface PassportReaderLink {
    /** Why a read cannot start now, or null. */
    fun unavailable(): String?

    /** No Proxmark is connected, which the page says before anything is typed. */
    val needsReader: Boolean get() = false

    suspend fun execute(command: String, onChunk: (String) -> Unit): Pm3Result
    fun cancel()

    /**
     * Runs a whole read as one use of the reader. A Stop from outside the screen calls
     * [stopped], and so does a disconnect, with true.
     */
    suspend fun <T> hold(stopped: (readerGone: Boolean) -> Unit, read: suspend () -> T): T = read()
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
    /** What to call each of [dumps]. */
    var labels by mutableStateOf<Map<File, SavedLabel>>(emptyMap())
        private set
    var scanNote by mutableStateOf("")

    /** A photo is being copied or read, which [cancelImport] can stop. */
    var importing by mutableStateOf(false)
        private set
    private var scanJob: Job? = null
    private var importFile: File? = null
    private val imports = File(scratch, "imports")

    init {
        // whatever a process that died mid-scan left behind
        for (name in listOf("imports", "mrz-ocr", "passport-pictures")) File(scratch, name).deleteRecursively()
        // a fresh camera photo may still be on its way to a recreated screen
        File(scratch, "camera/photo.jpg").takeIf { System.currentTimeMillis() - it.lastModified() > CAMERA_PHOTO_AGE_MS }?.delete()
    }

    fun unavailableReason(): String? = launcher.unavailableReason ?: reader.unavailable()

    val needsReader: Boolean get() = reader.needsReader

    fun refresh() {
        viewModelScope.launch {
            val (found, named) = withContext(io) { store.dumps().let { all -> all to all.associateWith(store::label) } }
            labels = named
            dumps = found
        }
    }

    /** The read that is running was stopped or cut short: what it wrote is not kept. */
    var stopped by mutableStateOf(false)
        private set

    fun read() {
        val typed = key
        if (working != null || typed.problem() != null || reader.unavailable() != null) return
        working = "Reading the chip… keep the passport still."
        reading = true
        stopped = false
        error = null
        log = ""
        viewModelScope.launch {
            var folder: File? = null
            try {
                val received = StringBuilder()
                val result = reader.hold(::markStopped) {
                    val dir = withContext(io) {
                        launcher.prepare()
                        store.newDump()
                    }
                    folder = dir
                    // a Stop that came while this was prepared keeps the command from the chip
                    if (stopped) null
                    else reader.execute("@private hf emrtd dump ${typed.arguments()} --dir \"${dir.absolutePath}\"") { chunk ->
                        synchronized(received) { received.append(chunk) }
                    }
                }
                val dir = checkNotNull(folder)
                val printed = plainLines(synchronized(received) { received.toString() }.ifEmpty { result?.output.orEmpty() })
                val text = redact(printed)
                log = text.trim()
                if (stopped) {
                    // half a dump would pass for the whole document
                    withContext(io) { store.discard(dir) }
                } else {
                    val failure = PassportErrors.classify(printed.lines(), usedCan = typed.can.isNotEmpty())
                    if (withContext(io) { holdsDump(dir) }) {
                        reading = false
                        working = "Opening the dump…"
                        withContext(io) { File(dir, READ_LOG).writeText(text) }
                        load(dir)
                        error = failure ?: result?.error?.let { ReadError("The read did not finish", it) }
                    } else {
                        withContext(io) { store.discardIfEmpty(dir) }
                        error = failure ?: result?.error?.let { ReadError("The read failed", it) } ?: PassportErrors.NOTHING
                    }
                }
            } catch (e: CancellationException) {
                // the screen is gone, a stopped read still leaves nothing
                if (stopped) folder?.let(store::discard)
                throw e
            } catch (e: Exception) {
                withContext(io) { folder?.let { if (stopped) store.discard(it) else store.discardIfEmpty(it) } }
                if (!stopped) error = ReadError("The read failed", e.message ?: "The client could not run.")
            } finally {
                working = null
                reading = false
                refresh()
            }
        }
    }

    /** One Stop per read: a second would end the client and disconnect the reader. */
    fun cancel() {
        if (!reading || stopped) return
        markStopped(readerGone = false)
        reader.cancel()
    }

    private fun markStopped(readerGone: Boolean) {
        // the first reason stands: a forced reset is a Stop before it disconnects
        if (stopped) return
        stopped = true
        error = if (readerGone) PassportErrors.DISCONNECTED else PassportErrors.CANCELLED
    }

    fun open(dir: File) {
        if (working != null) return
        working = "Opening the dump…"
        error = null
        log = ""
        viewModelScope.launch {
            try {
                log = withContext(io) { File(folderOf(dir), READ_LOG).takeIf { it.isFile }?.readText().orEmpty() }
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
        startScan { withClient(recognise) }
    }

    /** [scan] of the photo the camera wrote, which is deleted however that ends. */
    fun scanPhoto(photo: File, recognise: (Pm3Launcher, File) -> MrzText.Result) {
        val started = startScan(done = { photo.delete() }) { withClient { recognise(it, photo) } }
        if (!started) photo.delete()
    }

    /**
     * [scan] of a picked picture: [open] and all reading happen off the main
     * thread, into a temporary file of this import alone.
     */
    fun importPhoto(open: () -> InputStream?, recognise: (Pm3Launcher, File) -> MrzText.Result) {
        if (working != null) return
        imports.mkdirs()
        val copy = File.createTempFile("photo-", ".img", imports)
        importFile = copy
        startScan(done = { copy.delete() }) {
            val job = currentCoroutineContext()
            try {
                (open() ?: throw IOException()).use { input ->
                    copy.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            job.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IOException("The picture could not be opened.", e)
            }
            job.ensureActive()
            withClient { recognise(it, copy) }
        }
    }

    /** Gives up on a photo. A provider that hangs is left to itself. */
    fun cancelImport() {
        if (!importing) return
        scanJob?.cancel()
        scanJob = null
        importFile?.delete()
        importing = false
        working = null
    }

    /** A cancel interrupts [recognise], which ends the text recognition it waits for. */
    private suspend fun withClient(recognise: (Pm3Launcher) -> MrzText.Result): MrzText.Result = runInterruptible {
        launcher.unavailableReason?.let { throw IOException(it) }
        launcher.prepare()
        recognise(launcher)
    }

    /** [done] runs on success, failure and cancellation alike. */
    private fun startScan(done: () -> Unit = {}, work: suspend () -> MrzText.Result): Boolean {
        if (working != null) return false
        working = "Looking for the MRZ in the photo…"
        importing = true
        scanNote = ""
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = withContext(io) {
                    try {
                        work()
                    } finally {
                        done()
                    }
                }
                fill(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                scanNote = e.message ?: "The photo could not be read."
            } finally {
                // a cancelled scan must not clear the state of the one after it
                if (scanJob === coroutineContext[Job]) {
                    scanJob = null
                    importing = false
                    working = null
                }
            }
        }
        scanJob = job
        // also when the job is cancelled before it ever ran
        job.invokeOnCompletion { if (it is CancellationException) done() }
        job.start()
        return true
    }

    fun fill(result: MrzText.Result) {
        val mrz = result.mrz
        if (mrz == null) {
            scanNote = "${result.reason} Take it again closer, flat and without glare, with both <<< lines " +
                "whole, or type the key below."
            return
        }
        val number = mrz.documentNumber.value
        if (number.length > PassportKey.NUMBER_LENGTH) {
            // what the form holds is another document's: Read must not send it to this one
            key = PassportKey(mode = key.mode)
            scanNote = PassportKey.longNumber(number.length)
            return
        }
        key = PassportKey(PassportKey.documentInput(number), mrz.dateOfBirth.value, mrz.dateOfExpiry.value, mode = key.mode)
        val doubtful = Mrz.unverifiable(number)
        scanNote = "Filled from the photo, check digits valid." +
            if (doubtful.isEmpty()) "" else
                " Compare the document number: the check digits cannot tell $doubtful from look-alike characters."
    }
}
