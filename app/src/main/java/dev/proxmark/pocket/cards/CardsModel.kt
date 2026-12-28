package dev.proxmark.pocket.cards

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.tools.CardVault
import dev.proxmark.pocket.tools.DumpDocument
import dev.proxmark.pocket.tools.DumpExportFormat
import dev.proxmark.pocket.tools.KeyDictionaryStore
import dev.proxmark.pocket.tools.KeyDictionarySummary
import dev.proxmark.pocket.tools.VaultAction
import dev.proxmark.pocket.tools.VaultActions
import dev.proxmark.pocket.tools.VaultComparison
import dev.proxmark.pocket.tools.VaultDetail
import dev.proxmark.pocket.tools.VaultEntry
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * State of the Cards page: the vault folder shown, the file opened from it and the key dictionaries. File work
 * runs off the main thread. Card commands come back as text for the screen to run through the reader
 * connection; this class never talks to the reader.
 */
class CardsModel(application: Application) : AndroidViewModel(application) {
    private val vault = CardVault(Pm3Resources.pm3Dir(application))

    /** The file last asked for: a slower earlier open must not replace it. */
    private var opening: File? = null

    /** The folder shown, relative to the vault; empty for its top. */
    var folder by mutableStateOf("")
        private set
    var entries by mutableStateOf<List<VaultEntry>>(emptyList())
        private set
    var detail by mutableStateOf<VaultDetail?>(null)
        private set
    var comparisonCandidates by mutableStateOf<List<File>>(emptyList())
        private set
    var comparison by mutableStateOf<VaultComparison?>(null)
        private set
    var dictionaries by mutableStateOf<List<KeyDictionarySummary>>(emptyList())
        private set

    /** What happened, or why it did not. The screen shows it and then calls [dismissMessage]. */
    var message by mutableStateOf<String?>(null)
        private set

    fun dismissMessage() {
        message = null
    }

    /** Re-reads the folder and the dictionaries; call it when the page appears and when a command ends. */
    fun refresh(): Job = task("Could not list the vault") { reload() }

    fun openFolder(relativePath: String): Job {
        folder = relativePath
        entries = emptyList()
        return refresh()
    }

    fun up(): Job = openFolder(folder.substringBeforeLast('/', ""))

    fun open(file: File): Job = task("Could not open ${file.name}") { show(file) }

    fun close() {
        opening = null
        detail = null
        comparison = null
        comparisonCandidates = emptyList()
    }

    fun compareWith(other: File): Job = task("Could not compare with ${other.name}") {
        val current = detail?.file ?: return@task
        val result = io { vault.compare(current, other) }
        if (detail?.file != current) return@task
        comparison = result
        if (result == null) message = "Both files must be card dumps the app can read."
    }

    fun import(name: String, bytes: ByteArray): Job = task("Could not import $name") {
        val saved = io { vault.import(folder, name, bytes) }
        message = if (saved.name == name) "Imported ${saved.name}." else "Imported as ${saved.name}."
        reload()
    }

    /** Only after the person confirmed it: there is no undo. */
    fun delete(file: File): Job = task("Could not delete ${file.name}") {
        if (!io { vault.delete(file) }) message = "Could not delete ${file.name}. It may already be gone."
        if (detail?.file == file) close()
        reload()
    }

    fun rename(file: File, newName: String): Job = task("Could not rename ${file.name}") {
        val renamed = io { vault.rename(file, newName) }
        if (detail?.file == file) show(renamed)
        if (renamed.name != newName) message = "Renamed to ${renamed.name}."
        reload()
    }

    /** Saves a copy of the open dump in [format]; [then] gets the file, for instance to write it to a card. */
    fun save(document: DumpDocument, format: DumpExportFormat, edited: Boolean, then: (File) -> Unit = {}): Job =
        task("Could not save the dump") {
            val source = detail?.file ?: return@task
            val saved = io { vault.save(source, document, format, edited) }
            message = "Saved ${saved.name}."
            reload()
            then(saved)
        }

    /**
     * Writes the helper files [action] needs and passes its command to [execute]. Ask the person first when
     * [VaultActions.needsConfirmation] says so, showing [VaultActions.warnings].
     */
    fun run(action: VaultAction, values: Map<String, String>, execute: (String) -> Unit): Job =
        task("Could not prepare ${action.label}") {
            val vaultFile = detail?.vaultFile ?: return@task
            val command = io { VaultActions.prepare(vaultFile, action, values) }
            if (command == null) message = "Fill in the fields of ${action.label} first." else execute(command)
            reload()
        }

    fun createDictionary(name: String, keys: String): Job = task("Could not create the dictionary") {
        try {
            val file = io { vault.createDictionary(name, keys) }
            message = "Created ${file.name}."
        } catch (e: FileAlreadyExistsException) {
            message = "${e.reason}. Add the keys to it, or choose another name."
        }
        reload()
    }

    fun addKeys(dictionary: File, keys: String): Job = task("Could not change ${dictionary.name}") {
        val (added, rejected) = io { KeyDictionaryStore.addKeys(dictionary, keys) }
        message = "Added $added keys to ${dictionary.name}." +
            if (rejected.isEmpty()) "" else " Not keys: ${rejected.take(5).joinToString()}."
        reload()
    }

    fun removeKey(dictionary: File, key: String): Job = task("Could not change ${dictionary.name}") {
        if (!io { KeyDictionaryStore.removeKey(dictionary, key) }) message = "${dictionary.name} does not hold that key."
        reload()
    }

    /** Collects the MIFARE Classic keys of a dump or key file into a dictionary. */
    fun addKeysFrom(source: File, dictionary: String): Job = task("Could not read keys from ${source.name}") {
        val added = io { vault.addKeysFrom(source, dictionary) }
        message = if (added > 0) "Added $added new keys to $dictionary.dic." else "No new keys in ${source.name}."
        reload()
    }

    private suspend fun show(file: File) {
        opening = file
        val (opened, candidates) = io { vault.open(file) to vault.comparisonCandidates(file) }
        if (opening != file) return
        detail = opened
        comparisonCandidates = candidates
        comparison = null
    }

    private suspend fun reload() {
        val path = folder
        val (listed, found) = io { vault.list(path) to vault.dictionaries() }
        if (folder == path) entries = listed
        dictionaries = found
    }

    private fun task(failure: String, block: suspend () -> Unit): Job = viewModelScope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            message = "$failure: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
}
