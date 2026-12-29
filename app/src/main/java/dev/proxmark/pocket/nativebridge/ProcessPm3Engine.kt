package dev.proxmark.pocket.nativebridge

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Starts the error of a connection that failed because the reader needs other firmware. */
const val FIRMWARE_MISMATCH = "The reader's firmware does not match this app."

/**
 * The real Iceman client, run as its own process. Everything the desktop client
 * does is available: commands, Lua, Python and cmd scripts, hardnested, the
 * bundled host tools and firmware flashing.
 */
class ProcessPm3Engine(
    private val launcher: Pm3Launcher,
    private val columns: () -> Int = { 80 },
    // off only in tests that drive a simulated bootloader over TCP
    private val guardsWirelessFlashing: Boolean = true
) : Pm3Engine {
    val client = Pm3Client(launcher, columns)

    // a host tool or the flasher, which run beside the client
    @Volatile private var tool: Process? = null
    private val toolTaken = AtomicBoolean(false)
    // guards the hand-over of a started tool to cancel() and kill()
    private val toolLock = Any()
    // cancel() or kill() came while the tool was still starting
    private var stopPending = false
    // end of the tool's output, for the flasher's question
    private val toolTail = StringBuffer()
    @Volatile private var flashing = false
    // the flasher asks before it writes anything with an outdated bootloader
    @Volatile private var awaitingConfirmation = false
    @Volatile private var observer: Pm3Observer? = null

    // the reader of the last link open() made. Flashing closes that link first, and a reader
    // in its bootloader can't be asked, so it is remembered here
    @Volatile private var linked: LinkedReader? = null
    // a job without a cable may have left the reader in its bootloader, where it can't be asked
    // again: what was verified is then kept until another connect
    @Volatile private var keepLinked = false

    private class LinkedReader(val port: String, val capabilities: Pm3Capabilities?)

    override val isNativeAvailable: Boolean get() = launcher.unavailableReason == null
    override val unavailableReason: String? get() = launcher.unavailableReason

    private fun unavailable(): Pm3Result? =
        launcher.unavailableReason?.let { Pm3Result(-1, "", "Proxmark3 client unavailable: $it") }
    override val isBusy: Boolean get() = client.isBusy || tool != null

    override var iCopyX: Boolean
        get() = launcher.iCopyX
        set(value) {
            if (value == launcher.iCopyX) return
            launcher.iCopyX = value
            linked = null
            // the running client is the other build, the next command starts the right one
            client.kill()
        }

    private fun clientProgram(iCopyXBuild: Boolean) =
        if (iCopyXBuild) Pm3Launcher.ICOPYX_CLIENT else "proxmark3"

    override fun ensureInitialized(homeDir: File) = ensureInitialized(homeDir, null)

    override fun ensureInitialized(homeDir: File, onProgress: ((Int) -> Unit)?) {
        if (isNativeAvailable) launcher.prepare(onProgress)
    }

    override val commandsFile: File? get() = if (isNativeAvailable) launcher.commandsFile else null

    override fun observe(observer: Pm3Observer?) {
        this.observer = observer
        client.listener = observer?.let { target ->
            object : Pm3Client.Listener {
                private val idle = StreamingUtf8Collector(target::onIdleOutput).apply { keep = false }
                override fun onEvent(event: Pm3Event) = target.onEvent(event)
                override fun onIdleOutput(data: ByteArray) = idle.onOutputBytes(data, data.size)
                override fun onExit(code: Int) = target.onClientExit(code)
            }
        }
    }

    override fun open(port: String?, onChunk: (String) -> Unit): Pm3Result {
        unavailable()?.let { return it }
        if (port != null) keepLinked = false
        if (!keepLinked) linked = null
        val collector = StreamingUtf8Collector(onChunk)
        val sink: (ByteArray) -> Unit = { collector.onOutputBytes(it, it.size) }
        return try {
            client.ensureStarted(sink)
            if (client.isBusy) stopRunningCommand()
            if (port == null) {
                // also when already offline: after a lost link the client keeps reconnecting
                val quiet: (ByteArray) -> Unit = {}
                val run = client.execute("hw disconnect", if (client.connected) sink else quiet, DISCONNECT_TIMEOUT_MS)
                if (run.timedOut) client.kill()
                Pm3Result(0, collector.finish())
            } else {
                val run = client.execute("hw connect -p $port", sink, CONNECT_TIMEOUT_MS)
                val output = collector.finish()
                if (client.connected) {
                    linked = LinkedReader(port, client.capabilities)
                    Pm3Result(0, output)
                } else {
                    if (run.timedOut) client.kill()
                    Pm3Result(
                        if (run.status != 0) run.status else -1,
                        output,
                        // the client's own capabilities-mismatch line does not say what to do about it
                        if (VERSION_MISMATCH in output) MISMATCH_HINT
                        else connectProblem(output) ?: "Proxmark3 did not answer."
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
                client.connected -> Pm3Result(0, output)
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
        // also when already offline: it ends the client's background reconnect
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
    override fun viaFpc(): Boolean = client.connected && client.capabilities?.viaFpc == true
    override fun clientVersion(): String = if (isNativeAvailable) launcher.version else "Unavailable"

    override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
        unavailable()?.let { return it }
        val collector = StreamingUtf8Collector(onChunk)
        return try {
            val run = client.execute(command, { collector.onOutputBytes(it, it.size) })
            val output = collector.finish()
            val error = when {
                run.exited -> "The client stopped. It restarts with the next command."
                run.status == Pm3Client.REFUSED ->
                    "Not sent: the client would run what follows a ';' inside quotes as another command."
                run.status != 0 -> lastProblem(output)
                else -> null
            }
            Pm3Result(run.status, output, error)
        } catch (e: IOException) {
            Pm3Result(-1, collector.finish(), e.message ?: "The client could not start.")
        }
    }

    override fun cancel() {
        if (!stopTool()) client.cancel()
    }

    override fun interrupt() = client.interrupt()

    override fun kill() {
        if (!flashing) stopTool()
        client.kill()
    }

    override fun dropQueued() = client.dropQueued()

    override fun killRunningCommand() {
        if (client.isBusy) client.kill()
    }

    override fun sendInput(text: String): Boolean {
        val running = tool ?: return client.sendInput(text)
        // a flasher reads its one answer when it asks: input before then would answer it unseen.
        // Any line at all, "no" and "cancel" too, then confirms the flash, so only Enter is passed on
        if (flashing && (!awaitingConfirmation || text.isNotBlank())) return false
        return try {
            running.outputStream.write((Pm3Client.sanitize(text.trimEnd('\r', '\n')) + "\n").toByteArray())
            running.outputStream.flush()
            toolTail.setLength(0)
            awaitingConfirmation = false
            true
        } catch (_: IOException) {
            false
        }
    }

    override fun sendKey(key: Pm3Key): Boolean =
        if (tool == null) client.sendKey(key) else key == Pm3Key.ENTER && sendInput("")

    override val inputPrompt: InputPrompt?
        get() = when {
            tool == null -> client.inputPrompt
            awaitingConfirmation -> InputPrompt(
                "Press Enter to flash, or Stop to leave the reader as it is.",
                listOf(InputPrompt.Answer("Flash", ""))
            )
            else -> null
        }
    override val takesText: Boolean get() = tool != null || client.takesText
    override val enterAnswers: Boolean get() = tool == null && client.enterAnswers

    private val catalog: List<Pair<String, Boolean>> by lazy {
        val file = launcher.commandsFile
        runCatching {
            val commands = JSONObject(file.readText()).getJSONObject("commands")
            (commands.keys().asSequence().map { name ->
                name to commands.getJSONObject(name).optBoolean("offline", false)
            } + listOfNotNull(("reveng" to true).takeIf { !commands.has("reveng") })).sortedBy { it.first }.toList()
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

    override fun toolNames(): List<String> = if (isNativeAvailable) launcher.toolNames() else emptyList()

    override fun runTool(name: String, args: List<String>, onChunk: (String) -> Unit): Pm3Result {
        unavailable()?.let { return it }
        if (!takeTool()) return toolRunning()
        return try {
            runOnce(if (name == "proxmark3") clientProgram(iCopyX) else name, args, emptyMap(), onChunk)
        } finally {
            toolTaken.set(false)
        }
    }

    private fun toolRunning() = Pm3Result(-1, "", "Another tool is still running.")

    private fun takeTool(): Boolean = synchronized(toolLock) {
        toolTaken.compareAndSet(false, true).also { if (it) stopPending = false }
    }

    // false when no tool is running or starting
    private fun stopTool(): Boolean = synchronized(toolLock) {
        val running = tool
        when {
            running == null && !toolTaken.get() -> return false
            running == null -> stopPending = true
            // stopping a flash half way can leave the reader without firmware
            !flashing || awaitingConfirmation -> running.destroy()
        }
        true
    }

    override fun flash(
        port: String,
        imagePaths: List<String>,
        unlockBootloader: Boolean,
        force: Boolean,
        onChunk: (String) -> Unit
    ): Pm3Result = flash(Pm3FlashRequest(port, imagePaths, unlockBootloader, force), onChunk)

    // of all bootloaders, only the Proxmark5's with the wireless module listens to anything but USB
    override val wirelessFlashBlock: String?
        get() {
            val reader = linked?.capabilities
            return if (reader?.isPm5 == true && reader.hasBwm) null else NEEDS_WIRELESS_MODULE
        }

    override fun flashRefusal(request: Pm3FlashRequest): String? {
        val network = NETWORK_PORT.containsMatchIn(request.port)
        if (!guardsWirelessFlashing || !request.wireless && !network) return null
        wirelessFlashBlock?.let { return it }
        // a network port names a reader of its own
        if (network && request.port != linked?.port) return "Connect to the reader at that address first."
        // a failure here can't be repaired without a cable
        if (request.unlockBootloader) return "The bootloader can only be flashed over USB."
        val other = request.images.firstOrNull { !isWirelessBuild(File(it)) } ?: return null
        return "${File(other).name} is not firmware for the Proxmark5 wireless module. Flash it over USB."
    }

    // other builds would leave the reader without the link it was flashed over
    private fun isWirelessBuild(image: File): Boolean = runCatching {
        val bytes = String(image.readBytes(), Charsets.ISO_8859_1)
        WIRELESS_BUILD_MARKS.any { it in bytes }
    }.getOrDefault(false)

    override fun flash(request: Pm3FlashRequest, onChunk: (String) -> Unit): Pm3Result {
        unavailable()?.let { return it }
        if (request.images.isEmpty()) return Pm3Result(-1, "", "No firmware image selected.")
        flashRefusal(request)?.let { return Pm3Result(-1, "", it) }
        if (!takeTool()) return toolRunning()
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
        // an iCopy-X bootloader only takes what its own client sends. That also keeps other
        // boards' firmware off it, so bundled images go by their platform, not by the setting
        val program = clientProgram(request.platform?.let { it == ICOPYX_PLATFORM } ?: iCopyX)
        flashing = true
        return try {
            runOnce(program, args, extra, onChunk).also {
                keepLinked = !it.ok && (request.wireless || NETWORK_PORT.containsMatchIn(request.port))
            }
        } finally {
            flashing = false
            toolTaken.set(false)
        }
    }

    // reboot and memory dump runs can be stopped at any time, unlike a flash
    override fun oneShot(operation: Pm3OneShot, port: String, wireless: Boolean, onChunk: (String) -> Unit): Pm3Result {
        unavailable()?.let { return it }
        // taken first, so that a Stop holds also while the process is not there yet
        if (!takeTool()) return toolRunning()
        return try {
            close()
            val extra = if (wireless) mapOf("PM3_WIRELESS_LINK" to "1") else emptyMap()
            if (wireless || NETWORK_PORT.containsMatchIn(port)) keepLinked = true
            runOnce(clientProgram(iCopyX), operation.arguments(port), extra, onChunk)
        } finally {
            toolTaken.set(false)
        }
    }

    // runs the client or a host tool with arguments of its own to completion
    private fun runOnce(
        name: String,
        args: List<String>,
        extra: Map<String, String>,
        onChunk: (String) -> Unit
    ): Pm3Result {
        toolTail.setLength(0)
        val collector = StreamingUtf8Collector { text ->
            if (flashing) {
                // a read can end inside the question; anything after it means it was answered
                toolTail.append(text)
                if (toolTail.length > TAIL) toolTail.delete(0, toolTail.length - TAIL)
                awaitingConfirmation = QUESTION.containsMatchIn(ANSI.replace(toolTail, ""))
            }
            onChunk(text)
        }
        val secret = newMarkerSecret()
        val parser = Pm3OutputParser(
            secret,
            { data, start, length -> collector.onOutputBytes(data.copyOfRange(start, start + length), length) },
            {
                if (it is Pm3Event.Flash) awaitingConfirmation = false
                observer?.onEvent(it)
            }
        )
        return try {
            val process = launcher.startTool(name, args, columns(), extra + (PM3_APP_SECRET to secret))
            synchronized(toolLock) {
                tool = process
                // a flasher is not stopped unless it asks, see stopTool()
                if (stopPending && !flashing) process.destroy()
            }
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

    // errors and warnings first; many failures are only reported with [-]
    private fun lastProblem(output: String): String? {
        val lines = output.lineSequence().map { ANSI.replace(it, "").trim() }.toList()
        fun said(vararg marks: String) = lines
            .filter { line -> marks.any(line::startsWith) }
            .map { it.substringAfter(']').trim() }
            .filter { it.isNotEmpty() }
        // the flasher and memory dump end with generic lines, the reason comes before them
        fun reason(problems: List<String>) = problems.lastOrNull { line -> GENERIC_ENDINGS.none(line::startsWith) }
        val serious = said("[!!]", "[!]")
        val minor = said("[-]")
        return reason(serious) ?: reason(minor) ?: serious.lastOrNull() ?: minor.lastOrNull()
    }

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
        if (reasons.isNotEmpty()) return reasons.joinToString("\n")
        val said = problems.joinToString("\n").ifEmpty { return null }
        // the client only knows that nothing answered
        return if ("cannot communicate with the Proxmark3" in said) "$said\n$NO_ANSWER_HINT" else said
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 60_000L
        const val DISCONNECT_TIMEOUT_MS = 15_000L
        const val INTERRUPT_TIMEOUT_MS = 3_000L
        const val TAIL = 256
        const val ICOPYX_PLATFORM = "icopyx"
        // text of armsrc/bwm_wifi.c, which only the wireless module's builds contain. The first
        // is an ordinary string. Log text such as the tag is stored compressed
        // (common/logtext.h) and only some builds happen to keep it readable.
        val WIRELESS_BUILD_MARKS = listOf("BWM is 2.4 GHz only", "[bwm-wifi]")
        const val NEEDS_WIRELESS_MODULE =
            "Only a Proxmark5 with the wireless module can be flashed without a cable. " +
                "Connect that reader first, or use USB."
        val NETWORK_PORT = Regex("^(tcp|udp|ws|bt|ble):")
        val QUESTION = Regex("CTRL-C to cancel[.\\s]*$")
        const val NO_ANSWER_HINT =
            "Check that the reader is switched on and that this is the Proxmark, not another device, " +
                "then connect again."
        const val VERSION_MISMATCH = "with a version matching the client"
        const val MISMATCH_HINT = "$FIRMWARE_MISMATCH Connect again after you flash the firmware bundled with the app."
        val GENERIC_ENDINGS = listOf("Aborted on error", "The flashing procedure failed")
        val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]|\r")
        val GENERIC_CONNECT_PROBLEMS = listOf("cannot communicate with the Proxmark3", "invalid serial port")
    }
}
