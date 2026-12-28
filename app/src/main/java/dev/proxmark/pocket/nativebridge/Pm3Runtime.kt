package dev.proxmark.pocket.nativebridge

import android.content.Context
import android.os.Build
import dev.proxmark.pocket.settings.ClientStartOptions
import dev.proxmark.pocket.settings.ClientStartOptionsStore
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

/** How to start the Iceman client. Tests use a client built for the host. */
interface Pm3Launcher {
    /** Null when the client can run, otherwise why it cannot. */
    val unavailableReason: String?

    /** "Iceman/pocket/…" of the bundled client. */
    val version: String

    /** Where the client writes graph.bin and pictures. */
    val guiDir: File

    /** HOME of the client. User files live in [userDir]. */
    val homeDir: File
    val userDir: File get() = File(homeDir, ".proxmark3")

    /** Bundled dictionaries, scripts and resources. */
    val shareDir: File

    /** doc/commands.json of the client's source, for completion and the command browser. */
    val commandsFile: File

    /**
     * The user says the reader is an iCopy-X, which needs a client build of its own: its
     * bootloader acknowledges, and ignores, what other builds write. Kept across restarts.
     */
    var iCopyX: Boolean
        get() = false
        set(_) {}

    /** Unpacks what the client needs. Cheap when already done. */
    @Throws(IOException::class)
    fun prepare(onProgress: ((Int) -> Unit)? = null)

    /**
     * Starts the interactive client on a pseudo terminal, with [extra] environment variables,
     * in the build [iCopyX] picks.
     */
    @Throws(IOException::class)
    fun start(columns: Int, extra: Map<String, String> = emptyMap()): Process

    /**
     * Starts the client ("proxmark3", or [ICOPYX_CLIENT] for its iCopy-X build, whatever
     * [iCopyX] says), or one of the bundled host tools, with arguments of its own.
     */
    @Throws(IOException::class)
    fun startTool(name: String, args: List<String>, columns: Int, extra: Map<String, String> = emptyMap()): Process

    /** Names of the bundled host tools (mfkey32, hardnested helpers, ht2crack…). */
    fun toolNames(): List<String>

    companion object {
        const val ICOPYX_CLIENT = "proxmark3-icopyx"
    }
}

/**
 * The bundle native/build.py puts into the APK: the client and host tools as
 * native libraries (the only place Android lets an app run code from) and the
 * share data, Python and firmware images as assets.
 */
class Pm3Runtime(
    private val context: Context,
    // null on a test runtime without an installed package
    private val nativeDir: File = context.applicationInfo.nativeLibraryDir?.let(::File)
        ?: File(context.filesDir, "no-native-libraries"),
    private val startOptions: () -> ClientStartOptions = { ClientStartOptionsStore(context).load() }
) : Pm3Launcher {
    override val homeDir: File = Pm3Resources.homeDir(context)
    private val base = File(context.filesDir, "pm3")
    override val shareDir: File = Pm3Resources.shareDir(context)
    private val pythonDir = File(base, "python")
    private val binDir = File(base, "bin")
    private val tmpDir = File(context.cacheDir, "pm3-tmp")
    override val guiDir: File = File(context.cacheDir, "pm3-gui")
    val firmwareDir = File(base, "firmware")
    override val commandsFile = File(base, "commands.json")

    private val standardClient = File(nativeDir, "libpm3.so")
    private val iCopyXClient = File(nativeDir, ClientVariant.ICOPYX_LIBRARY)
    private val pty = File(nativeDir, "libpm3pty.so")
    private val settings by lazy { context.getSharedPreferences("pm3-engine", Context.MODE_PRIVATE) }

    override var iCopyX: Boolean
        get() = settings.getBoolean("icopyx", false)
        set(value) = settings.edit().putBoolean("icopyx", value).apply()

    /** The client build sessions run. */
    val client: File get() = if (iCopyX) iCopyXClient else standardClient

    private val manifestText: String? by lazy {
        try {
            context.assets.open("$ASSETS/manifest.json").bufferedReader().use { it.readText() }
        } catch (_: IOException) {
            null
        }
    }
    private val manifest: JSONObject? by lazy { manifestText?.let { runCatching { JSONObject(it) }.getOrNull() } }

    override val unavailableReason: String?
        get() = when {
            manifest == null -> "This build does not include the Proxmark3 client."
            !client.isFile || !pty.isFile ->
                "This phone's processor (${Build.SUPPORTED_ABIS.firstOrNull()}) has no Proxmark3 client in this build."
            else -> null
        }

    override val version: String get() = manifest?.optString("version").orEmpty().ifEmpty { "unknown" }

    val upstreamCommit: String get() = manifest?.optString("upstream").orEmpty()

    override fun toolNames(): List<String> {
        val tools = manifest?.optJSONArray("tools") ?: return emptyList()
        return List(tools.length()) { tools.getString(it) }.filter { File(nativeDir, "lib$it.so").isFile }
    }

    private val abi: String
        get() = when (nativeDir.name) {
            "arm64" -> "arm64-v8a"
            "arm" -> "armeabi-v7a"
            "x86_64" -> "x86_64"
            "x86" -> "x86"
            else -> Build.SUPPORTED_ABIS.first()
        }

    // the documentation and passport screens have runtimes of their own, one unpacks at a time
    override fun prepare(onProgress: ((Int) -> Unit)?) = synchronized(Pm3Runtime::class.java) { unpack(onProgress) }

    private fun unpack(onProgress: ((Int) -> Unit)?) {
        unavailableReason?.let { throw IOException(it) }
        val text = manifestText ?: throw IOException("This build does not include the Proxmark3 client.")
        // the library directory moves with every app update, links must follow it
        val stamp = sha256(text) + "\n" + nativeDir.absolutePath
        val stampFile = File(base, ".stamp")
        tmpDir.mkdirs()
        guiDir.mkdirs()
        userDir.mkdirs()
        if (stampFile.isFile && stampFile.readText() == stamp && shareDir.isDirectory) return

        stampFile.delete()
        for (directory in listOf(shareDir, pythonDir, binDir)) {
            directory.deleteRecursively()
            if (!directory.mkdirs()) throw IOException("Could not create ${directory.name}.")
        }
        context.assets.open("$ASSETS/share.zip").use { Pm3Resources.extractZipToDir(it, shareDir, onProgress) }
        context.assets.open("$ASSETS/commands.json").use { input ->
            commandsFile.outputStream().use { input.copyTo(it) }
        }
        val lib = File(pythonDir, "lib")
        val modules = File(lib, "python3.11").apply { mkdirs() }
        context.assets.open("$ASSETS/python-stdlib.zip").use { input ->
            File(lib, "python311.zip").outputStream().use { input.copyTo(it) }
        }
        try {
            context.assets.open("$ASSETS/python-$abi.zip").use { Pm3Resources.extractZipToDir(it, modules, onProgress) }
        } catch (e: FileNotFoundException) {
            throw IOException("No Python modules for $abi in this build.", e)
        }

        for (name in toolNames()) link(File(nativeDir, "lib$name.so"), File(binDir, name))
        for (name in listOf("pm3", "proxmark3", "dir")) link(pty, File(binDir, name))
        for (name in listOf("python3", "python")) link(File(nativeDir, "libpm3python.so"), File(binDir, name))
        // some host tools look for dictionaries in the desktop source layout
        val desktop = File(homeDir, "proxmark3/client").apply { mkdirs() }
        for (name in listOf("dictionaries", "resources")) link(File(shareDir, name), File(desktop, name))
        Pm3Migration.run(homeDir, userDir, shareDir)
        stampFile.writeText(stamp)
    }

    private fun link(target: File, link: File) {
        Files.deleteIfExists(link.toPath())
        Files.createSymbolicLink(link.toPath(), target.toPath())
    }

    fun environment(): Map<String, String> = mapOf(
        "HOME" to homeDir.absolutePath,
        "PM3_SHARE_DIR" to shareDir.absolutePath,
        "PM3_USER_DIR" to userDir.absolutePath,
        "PYTHONHOME" to pythonDir.absolutePath,
        // OpenSSL's built-in certificate path does not exist on Android, HTTPS from scripts needs this
        "SSL_CERT_FILE" to File(pythonDir, "lib/python3.11/site-packages/certifi/cacert.pem").absolutePath,
        "LD_LIBRARY_PATH" to nativeDir.absolutePath,
        "TMPDIR" to tmpDir.absolutePath,
        "PATH" to binDir.absolutePath + ":/system/bin",
        "PM3_GUI_DIR" to guiDir.absolutePath,
        "PM3_APP_MARKERS" to "1",
        "PM3_CLIENT" to client.absolutePath,
        // the bundled OpenSSL has no legacy provider, this stops a warning about it
        "CRYPTOGRAPHY_OPENSSL_NO_LEGACY" to "1",
        "TERM" to "xterm-256color"
    )

    override fun start(columns: Int, extra: Map<String, String>): Process {
        val options = startOptions()
        // extra last: a per-launch value (the marker secret) must win over a saved start option.
        return launch(client, options.arguments(), columns, options.environment() + extra)
    }

    override fun startTool(name: String, args: List<String>, columns: Int, extra: Map<String, String>): Process {
        val program = when (name) {
            // the caller resolves iCopy-X (general setting or a flash request's own platform)
            // to one of these two names before it gets here; neither re-reads the setting.
            "proxmark3" -> standardClient
            Pm3Launcher.ICOPYX_CLIENT -> iCopyXClient.takeIf { it.isFile }
                ?: throw IOException("This build has no iCopy-X client.")
            else -> {
                if (name !in toolNames()) throw IOException("No bundled tool named $name.")
                File(nativeDir, "lib$name.so")
            }
        }
        // the flasher keeps no log or preferences file either
        val own = if (name.startsWith("proxmark3") && startOptions().incognito) listOf("--incognito") else emptyList()
        return launch(program, args + own, columns, extra)
    }

    private fun launch(program: File, args: List<String>, columns: Int, extra: Map<String, String>): Process {
        prepare()
        val command = listOf(pty.absolutePath, "-n", "-c", columns.coerceIn(40, 500).toString(), "--",
            program.absolutePath) + args
        return ProcessBuilder(command)
            .directory(userDir)
            .redirectErrorStream(true)
            .apply {
                environment().putAll(this@Pm3Runtime.environment())
                environment().putAll(extra)
            }
            .start()
    }

    private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val ASSETS = "pm3"
    }
}
