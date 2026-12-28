package dev.proxmark.pocket.nativebridge

import org.json.JSONObject
import java.io.File
import java.io.IOException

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
    // the client keeps reopening a lost link until `hw disconnect`
    @Volatile private var hadLink = false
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
                    hadLink = true
                    Pm3Result(0, output)
                } else {
                    if (run.timedOut) client.kill()
                    Pm3Result(
                        if (run.status != 0) run.status else -1,
                        output,
                        connectProblem(output) ?: "Proxmark3 did not answer."
                    )
                }
            }
        } catch (e: IOException) {
            Pm3Result(-1, collector.finish(), e.message ?: "The client could not start.")
        }
    }

    override fun listen(port: String, onChunk: (String) -> Unit): Pm3Result {
        unavailable()?.let { return it }
        val collector = StreamingUtf8Collector(onChunk)
        val sink: (ByteArray) -> Unit = { collector.onOutputBytes(it, it.size) }
        return try {
            client.ensureStarted(sink)
            if (client.isBusy) stopRunningCommand()
            // no time limit, the reader connects when it connects
            val run = client.execute("hw connect --wait -p $port", sink)
            val output = collector.finish()
            when {
                client.connected -> {
                    hadLink = true
                    Pm3Result(0, output)
                }
                "invalid option \"--wait\"" in ANSI.replace(output, "") -> Pm3Result(
                    -1,
                    output,
                    "This version of the client cannot wait for a reader. Connect to the reader's address instead."
                )
                else -> Pm3Result(
                    if (run.status != 0) run.status else -1,
                    output,
                    connectProblem(output.substringAfter("hw connect --wait -p ", output))
                        ?: "No reader connected."
                )
            }
        } catch (e: IOException) {
            Pm3Result(-1, collector.finish(), e.message ?: "The client could not start.")
        }
    }

    override fun close() {
        if (!client.isRunning) return
        if (client.isBusy && !stopRunningCommand()) return
        // also when already offline, to stop the client looking for a link it lost
        if (!client.connected && !hadLink) return
        hadLink = false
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
            // a typed `hw connect` opens a link too
            if (client.connected) hadLink = true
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
        flashing = true
        return try {
            runOnce("proxmark3", args, extra, onChunk)
        } finally {
            flashing = false
        }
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

    private fun lastProblem(output: String): String? = output.lineSequence()
        .map { ANSI.replace(it, "").trim() }
        .filter { it.startsWith("[!!]") || it.startsWith("[!]") }
        .lastOrNull()
        ?.substringAfter(']')
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    // a failed `hw connect` ends by saying only that it failed; the reasons come before that
    private fun connectProblem(output: String): String? {
        val problems = output.substringAfter("hw connect -p ", output).lineSequence()
            .map { ANSI.replace(it, "").trim() }
            .filter { it.startsWith("[!!]") || it.startsWith("[!]") || it.startsWith("[-]") }
            .map { it.substringAfter(']').trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        val reasons = problems.filterNot { problem -> GENERIC_CONNECT_PROBLEMS.any { it in problem } }
        return reasons.ifEmpty { problems }.joinToString("\n").ifEmpty { null }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 60_000L
        const val DISCONNECT_TIMEOUT_MS = 15_000L
        const val INTERRUPT_TIMEOUT_MS = 3_000L
        val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]|\r")
        val GENERIC_CONNECT_PROBLEMS = listOf("cannot communicate with the Proxmark3", "invalid serial port")
    }
}
