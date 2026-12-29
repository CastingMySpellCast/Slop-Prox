package dev.proxmark.pocket.commands

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException

enum class Availability { AVAILABLE, NEEDS_READER, UNSUPPORTED }

/** What the command browser shows; it outlives the dialog, so reopening it keeps the form. */
class CommandBrowserState {
    /** Read from the client's command list; settable so that tests without a client can give one. */
    var catalog by mutableStateOf<CommandCatalog?>(null)
        internal set
    var loadError by mutableStateOf<String?>(null)
        private set
    var dump by mutableStateOf<CommandDump?>(null)
        private set
    // the reader the dump was read from, and whether it has to be asked again
    private var dumpKey: Any? = null
    private var dumpStale = true

    /** The list's scroll position, kept while a command's form is open over it. */
    val listState = LazyListState()
    /** The path and search [listState] was last scrolled to the top for. */
    var listShown = "|"

    /** The command and option a file is being picked for, kept here to outlive the activity. */
    var pickingFor by mutableStateOf<String?>(null)

    var query by mutableStateOf("")
    /** The category being listed, such as "hf mf"; empty at the top. */
    var path by mutableStateOf("")
    var selected by mutableStateOf<String?>(null)

    // commands as the running client describes them, which wins over commands.json
    private val help = mutableStateMapOf<String, CommandDoc>()
    private val entered = mutableStateMapOf<String, Map<String, List<String>>>()

    val canGoBack: Boolean get() = selected != null || query.isNotEmpty() || path.isNotEmpty()

    fun back() {
        when {
            selected != null -> selected = null
            query.isNotEmpty() -> query = ""
            else -> path = path.substringBeforeLast(' ', "")
        }
    }

    fun doc(name: String): CommandDoc? = help[name] ?: catalog?.commands?.get(name)

    /** Whether [doc] is the running client's own help, so that its form has exactly its options. */
    fun helpLoaded(name: String): Boolean = name in help

    fun values(form: CommandForm): Map<String, List<String>> = entered[form.command] ?: form.initialValues

    fun setValue(form: CommandForm, key: String, value: List<String>) {
        entered[form.command] = values(form) + (key to value)
    }

    /** Sets one option of a group and clears the others; null clears them all. */
    fun choose(form: CommandForm, group: OptionGroup, key: String?) {
        entered[form.command] = values(form) - group.keys.toSet() +
            (if (key == null) emptyMap() else mapOf(key to listOf("on")))
    }

    fun reset(form: CommandForm) {
        entered.remove(form.command)
    }

    /** What the form of [name] builds. */
    fun line(form: CommandForm): CommandLine = CommandLineBuilder.build(form, values(form))

    /** The examples and remarks of [name]. */
    fun notes(name: String): List<CommandNote> =
        CommandNotes.parse(doc(name)?.notes.orEmpty(), catalog?.commands?.keys.orEmpty())

    fun availability(name: String, connected: Boolean): Availability {
        val listed = dump?.available?.get(name)
        return when {
            listed == true || (listed == null && catalog?.commands?.get(name)?.offline == true) -> Availability.AVAILABLE
            !connected -> Availability.NEEDS_READER
            listed == false -> Availability.UNSUPPORTED
            else -> Availability.AVAILABLE
        }
    }

    suspend fun load(session: Pm3SessionManager) {
        if (catalog != null) return
        loadError = null
        try {
            val file = session.commandsFile()
            if (file == null || !file.isFile) {
                loadError = "The command list is part of the Iceman client, which this build does not include. " +
                    "Install a release build of the app to browse commands."
                return
            }
            val parsed = withContext(Dispatchers.IO) { CommandCatalog.parse(file.readText()) }
            catalog = dump?.let { parsed.plus(it.missingFrom(parsed), it.categories) } ?: parsed
        } catch (e: IOException) {
            loadError = "The command list could not be read: ${e.message}. $REINSTALL"
        } catch (e: JSONException) {
            loadError = "The command list is damaged: ${e.message}. $REINSTALL"
        }
    }

    /**
     * Has the next [refreshDevice] ask again: a reader of the same kind can have other
     * firmware. Call it when the browser is left.
     */
    fun invalidateDevice() {
        dumpStale = true
    }

    /** Asks the client which commands the connected reader has. */
    suspend fun refreshDevice(session: Pm3SessionManager, connected: Boolean, pm5: Boolean, demo: Boolean) {
        val key = listOf(connected, pm5, demo, session.isRdv4Fw(), session.hasFlash(), session.hasSmartcard())
        if (key == dumpKey && !dumpStale) return
        // what another reader had says nothing about this one
        if (key != dumpKey) dump = null
        if (demo || !session.hasNativeEngine) {
            dump = null
            dumpKey = key
            dumpStale = false
            return
        }
        val output = run(session, CommandDump.COMMAND) ?: return
        val parsed = CommandDump.parse(output)
        if (parsed.available.isEmpty()) return
        dump = parsed
        dumpKey = key
        dumpStale = false
        catalog = catalog?.let { it.plus(parsed.missingFrom(it), parsed.categories) }
    }

    /** Reads `<command> -h`, which the client answers without running anything. */
    suspend fun loadHelp(session: Pm3SessionManager, name: String, demo: Boolean) {
        if (demo || name in help || !session.hasNativeEngine) return
        val output = run(session, "$name -h") ?: return
        val read = CommandFormParser.parseHelp(name, output) ?: return
        help[name] = CommandFormParser.merge(catalog?.commands?.get(name), read)
    }

    private companion object {
        // an install over the app extracts the client's files again and keeps the person's own
        const val REINSTALL = "Install the app again over this one to restore it; your files stay."
    }

    // silent: nothing of this shows in the terminal
    private suspend fun run(session: Pm3SessionManager, command: String): String? = try {
        session.execute(command) {}.output
    } catch (_: IOException) {
        null
    }
}
