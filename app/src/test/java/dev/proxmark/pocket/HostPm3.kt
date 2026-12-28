package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.Pm3Launcher
import dev.proxmark.pocket.settings.ClientStartOptions
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The app's patched client, built for this computer by native/host.py, started the
 * same way the app starts the one in the APK.
 */
class HostPm3Launcher(root: File) : Pm3Launcher {
    private val host = File(System.getProperty("pm3.host") ?: "build/pm3-host").absoluteFile
    private val client = File(host, "proxmark3")
    private val iCopyXClient = File(host, "proxmark3-icopyx")
    private val pty = File(host, "pm3pty")

    override var iCopyX = false
    /** File names of the client builds started, newest last. */
    val launched = CopyOnWriteArrayList<String>()

    override val unavailableReason: String?
        get() = if (client.isFile && pty.isFile) null else "No host client in $host, run `:app:buildPm3Host`."
    override val version = "Iceman/pocket/host"
    override val homeDir = File(root, "home")
    override val guiDir = File(root, "gui")
    override val shareDir = File(host, "share")
    override val commandsFile = File(host, "commands.json")
    var startOptions = ClientStartOptions()

    override fun prepare(onProgress: ((Int) -> Unit)?) {
        unavailableReason?.let { throw IOException(it) }
        userDir.mkdirs()
        guiDir.mkdirs()
    }

    override fun start(columns: Int, extra: Map<String, String>): Process =
        launch(selected(), startOptions.arguments(), columns, startOptions.environment() + extra)

    override fun startTool(name: String, args: List<String>, columns: Int, extra: Map<String, String>): Process {
        val program = when (name) {
            "proxmark3" -> client
            Pm3Launcher.ICOPYX_CLIENT -> iCopyXClient
            else -> throw IOException("No bundled tool named $name.")
        }
        return launch(program, args, columns, extra)
    }

    override fun toolNames(): List<String> = emptyList()

    private fun selected() = if (iCopyX) iCopyXClient else client

    private fun launch(program: File, args: List<String>, columns: Int, extra: Map<String, String>): Process {
        prepare()
        launched.add(program.name)
        val command = listOf(pty.path, "-n", "-c", columns.toString(), "--", program.path) + args
        return ProcessBuilder(command)
            .directory(userDir)
            .redirectErrorStream(true)
            .apply {
                environment()["HOME"] = homeDir.path
                environment()["PM3_SHARE_DIR"] = shareDir.path
                environment()["PM3_USER_DIR"] = userDir.path
                environment()["PM3_GUI_DIR"] = guiDir.path
                environment()["PM3_APP_MARKERS"] = "1"
                environment()["PM3_CLIENT"] = selected().path
                environment()["TERM"] = "xterm-256color"
                environment().putAll(extra)
            }
            .start()
    }
}

/** native/test/fake_pm3.py, a reader that answers over TCP. */
class FakeReader(val port: Int = ServerSocket(0).use { it.localPort }) : AutoCloseable {
    private val process: Process
    private val log = StringBuffer()

    init {
        val repository = File(System.getProperty("pm3.repository") ?: "..").absoluteFile
        process = ProcessBuilder(
            "python3", "-I", File(repository, "native/test/fake_pm3.py").path, "--tcp", port.toString()
        ).redirectErrorStream(true).start()
        val listening = CountDownLatch(1)
        thread(isDaemon = true) {
            process.inputStream.bufferedReader().forEachLine {
                log.appendLine(it)
                if ("listening" in it) listening.countDown()
            }
        }
        check(listening.await(10, TimeUnit.SECONDS)) { "The fake reader did not start: $log" }
    }

    val requests: String get() = log.toString()

    override fun close() {
        process.destroy()
        process.waitFor(5, TimeUnit.SECONDS)
    }
}
