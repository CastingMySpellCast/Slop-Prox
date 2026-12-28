package dev.proxmark.pocket.nativebridge

import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Starts the error of a connection that failed because the reader needs other firmware. */
const val FIRMWARE_MISMATCH = "The reader's firmware does not match this app."

/**
 * The real Iceman client, run as its own process. Everything the desktop client
 * does is available: commands, Lua, Python and cmd scripts, hardnested, the
 * bundled host tools and firmware flashing.
 */
class ProcessPm3Engine(
    private val launcher: Pm3Launcher,
    private val columns: () -> Int = { 80 }
) : Pm3Engine {
    val client = Pm3Client(launcher, columns)

    // a host tool or the flasher, which run beside the client
    @Volatile private var tool: Process? = null
    @Volatile private var flashing = false
    // the flasher asks before it writes anything with an outdated bootloader
    @Volatile private var awaitingConfirmation = false
    @Volatile private var observer: Pm3Observer? = null

    override val isNativeAvailable: Boolean get() = launcher.unavailableReason == null
    override val unavailableReason: String? get() = launcher.unavailableReason

    private fun unavailable(): Pm3Result? =
        launcher.unavailableReason?.let { Pm3Result(-1, "", "Proxmark3 client unavailable: $it") }
    override val isBusy: Boolean get() = client.isBusy || tool != null

    override fun ensureInitialized(homeDir: File) = ensureInitialized(homeDir, null)

    override fun ensureInitialized(homeDir: File, onProgress: ((Int) -> Unit)?) {
        if (isNativeAvailable) launcher.prepare(onProgress)
    }

    override fun observe(observer: Pm3Observer?) {
        this.observer = observer
        client.listener = observer?.let { target ->
            object : Pm3Client.Listener {
                private val idle = StreamingUtf8Collector(target::onIdleOutput)
                override fun onEvent(event: Pm3Event) = target.onEvent(event)
                override fun onIdleOutput(data: ByteArray) = idle.onOutputBytes(data, data.size)
                override fun onExit(code: Int) = target.onClientExit(code)
            }
        }
    }

    override fun open(port: String?, onChunk: (String) -> Unit): Pm3Result {
        unavailable()?.let { return it }
        val collector = StreamingUtf8Collector(onChunk)
        val sink: (ByteArray) -> Unit = { collector.onOutputBytes(it, it.size) }
        return try {
            client.ensureStarted(sink)
            if (client.isBusy) stopRunningCommand()
            if (port == null) {
                if (client.connected) client.execute("hw disconnect", sink, CONNECT_TIMEOUT_MS)
                Pm3Result(0, collector.finish())
            } else {
                val run = client.execute("hw connect -p $port", sink, CONNECT_TIMEOUT_MS)
                val output = collector.finish()
                if (client.connected) {
                    Pm3Result(0, output)
                } else {
                    if (run.timedOut) client.kill()
                    Pm3Result(
                        if (run.status != 0) run.status else -1,
                        output,
                        // the client's own last line does not say what to do about it
                        if (VERSION_MISMATCH in output) MISMATCH_HINT
                        else lastProblem(output) ?: "Proxmark3 did not answer."
                    )
                }
            }
        } catch (e: IOException) {
            Pm3Result(-1, collector.finish(), e.message ?: "The client could not start.")
        }
    }

    override fun close() {
        if (!client.isRunning) return
        if (client.isBusy && !stopRunningCommand()) return
        if (!client.connected) return
        runCatching {
            if (client.execute("hw disconnect", {}, DISCONNECT_TIMEOUT_MS).timedOut) client.kill()
        }
    }

    // false when the client had to be stopped
    private fun stopRunningCommand(): Boolean {
        client.interrupt()
        if (client.awaitIdle(INTERRUPT_TIMEOUT_MS)) return true
        client.kill()
        return false
    }

    override fun isConnected(): Boolean = client.connected
    override fun isPm5(): Boolean =
        client.connected && (client.capabilities?.isPm5 == true || client.prompt.endsWith("pm5"))
    override fun isRdv4Fw(): Boolean = client.connected && client.capabilities?.isRdv4 == true
    override fun hasFlash(): Boolean = client.connected && client.capabilities?.hasFlash == true
    override fun hasSmartcard(): Boolean = client.connected && client.capabilities?.hasSmartcard == true
    override fun clientVersion(): String = if (isNativeAvailable) launcher.version else "Unavailable"

    override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
        unavailable()?.let { return it }
        val collector = StreamingUtf8Collector(onChunk)
        return try {
            val run = client.execute(command, { collector.onOutputBytes(it, it.size) })
            val output = collector.finish()
            val error = when {
                run.exited -> "The client stopped. It restarts with the next command."
                run.status != 0 -> lastProblem(output)
                else -> null
            }
            Pm3Result(run.status, output, error)
        } catch (e: IOException) {
            Pm3Result(-1, collector.finish(), e.message ?: "The client could not start.")
        }
    }

    override fun cancel() {
        val running = tool
        when {
            running == null -> client.cancel()
            // stopping a flash half way can leave the reader without firmware
            !flashing || awaitingConfirmation -> running.destroy()
        }
    }

    override fun interrupt() = client.interrupt()

    override fun kill() {
        if (!flashing) tool?.destroy()
        client.kill()
    }

    override fun sendInput(text: String): Boolean {
        val running = tool ?: return client.sendInput(text)
        return try {
            running.outputStream.write((Pm3Client.sanitize(text.trimEnd('\r', '\n')) + "\n").toByteArray())
            running.outputStream.flush()
            awaitingConfirmation = false
            true
        } catch (_: IOException) {
            false
        }
    }

    private val catalog: List<Pair<String, Boolean>> by lazy {
        val file = launcher.commandsFile
        runCatching {
            val commands = JSONObject(file.readText()).getJSONObject("commands")
            commands.keys().asSequence().map { name ->
                name to commands.getJSONObject(name).optBoolean("offline", false)
            }.sortedBy { it.first }.toList()
        }.getOrDefault(emptyList())
    }

    override fun vocabulary(onlyAvailable: Boolean): List<String> {
        if (isNativeAvailable) runCatching { launcher.prepare() }
        if (!onlyAvailable) return catalog.map { it.first }
        val connected = client.connected
        return catalog.filter { (name, offline) ->
            offline || connected && when {
                name.startsWith("mem ") -> hasFlash()
                name.startsWith("smart ") -> hasSmartcard()
                name.startsWith("pm5 ") -> isPm5()
                else -> true
            }
        }.map { it.first }
    }

    /** The client's current plot, refreshed from it when it is not busy. */
    override fun graph(): Pm3Graph? {
        if (!isNativeAvailable) return null
        if (client.isRunning && !client.isBusy) {
            runCatching { client.execute("data gui export", {}, DISCONNECT_TIMEOUT_MS) }
        }
        return lastGraph()
    }

    override fun lastGraph(): Pm3Graph? = Pm3Graph.read(File(launcher.guiDir, "graph.bin"))

    override fun runTool(name: String, args: List<String>, onChunk: (String) -> Unit): Pm3Result {
        unavailable()?.let { return it }
        return runOnce(name, args, emptyMap(), onChunk)
    }

    override fun flash(
        port: String,
        imagePaths: List<String>,
        unlockBootloader: Boolean,
        force: Boolean,
        onChunk: (String) -> Unit
    ): Pm3Result = flash(Pm3FlashRequest(port, imagePaths, unlockBootloader, force), onChunk)

    override fun flash(request: Pm3FlashRequest, onChunk: (String) -> Unit): Pm3Result {
        unavailable()?.let { return it }
        if (request.images.isEmpty()) return Pm3Result(-1, "", "No firmware image selected.")
        // the port belongs to the flashing process now
        close()
        val args = buildList {
            add("-p")
            add(request.port)
            add("--flash")
            if (request.unlockBootloader) add("--unlock-bootloader")
            if (request.force) add("--force")
            if (request.skipFpga) add("--no-fpga")
            if (request.skipBwm) add("--no-bwm")
            request.images.forEach {
                add("--image")
                add(it)
            }
        }
        val extra = if (request.wireless) mapOf("PM3_WIRELESS_LINK" to "1") else emptyMap()
        val program = when (request.icopyx) {
            true -> ClientVariant.ICOPYX_TOOL
            false -> ClientVariant.STANDARD_TOOL
            null -> "proxmark3"
        }
        flashing = true
        return try {
            runOnce(program, args, extra, onChunk)
        } finally {
            flashing = false
        }
    }

    // reboot and memory dump runs can be stopped at any time, unlike a flash
    override fun oneShot(operation: Pm3OneShot, port: String, wireless: Boolean, onChunk: (String) -> Unit): Pm3Result {
        unavailable()?.let { return it }
        close()
        val extra = if (wireless) mapOf("PM3_WIRELESS_LINK" to "1") else emptyMap()
        return runOnce("proxmark3", operation.arguments(port), extra, onChunk)
    }

    // runs the client or a host tool with arguments of its own to completion
    private fun runOnce(
        name: String,
        args: List<String>,
        extra: Map<String, String>,
        onChunk: (String) -> Unit
    ): Pm3Result {
        val collector = StreamingUtf8Collector { text ->
            if (flashing) awaitingConfirmation = "CTRL-C to cancel" in text
            onChunk(text)
        }
        val parser = Pm3OutputParser(
            { data, start, length -> collector.onOutputBytes(data.copyOfRange(start, start + length), length) },
            { observer?.onEvent(it) }
        )
        return try {
            val process = launcher.startTool(name, args, columns(), extra)
            tool = process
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
            val status = process.waitFor()
            val output = collector.finish()
            Pm3Result(status, output, if (status == 0) null else lastProblem(output) ?: "$name failed ($status).")
        } catch (e: IOException) {
            Pm3Result(-1, collector.finish(), e.message ?: "$name could not start.")
        } finally {
            tool = null
            awaitingConfirmation = false
        }
    }

    private fun lastProblem(output: String): String? {
        val problems = output.lineSequence()
            .map { ANSI.replace(it, "").trim() }
            .filter { it.startsWith("[!!]") || it.startsWith("[!]") }
            .map { it.substringAfter(']').trim() }
            .filter { it.isNotEmpty() }
            .toList()
        // the flasher and memory dump end with generic lines, the reason comes before them
        return problems.lastOrNull { line -> GENERIC_ENDINGS.none(line::startsWith) } ?: problems.lastOrNull()
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 60_000L
        const val DISCONNECT_TIMEOUT_MS = 15_000L
        const val INTERRUPT_TIMEOUT_MS = 3_000L
        const val VERSION_MISMATCH = "with a version matching the client"
        const val MISMATCH_HINT = "$FIRMWARE_MISMATCH Flash the firmware bundled with the app, then connect again."
        val GENERIC_ENDINGS = listOf("Aborted on error", "The flashing procedure failed")
        val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]|\r")
    }
}
