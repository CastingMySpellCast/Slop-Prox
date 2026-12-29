package dev.proxmark.pocket.nativebridge

import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

interface Pm3OutputListener {
    fun onOutputBytes(data: ByteArray, length: Int)
}

data class Pm3Result(
    val status: Int,
    val output: String,
    val error: String? = null
) {
    val ok: Boolean get() = status == 0
}

/** One firmware flashing run, the options of the client's `--flash` mode. */
data class Pm3FlashRequest(
    val port: String,
    val images: List<String>,
    val unlockBootloader: Boolean = false,
    val force: Boolean = false,
    /** PM5: leave the FPGA or the BWM module as they are. */
    val skipFpga: Boolean = false,
    val skipBwm: Boolean = false,
    /** Bluetooth or BLE relayed through a local socket. */
    val wireless: Boolean = false,
    /**
     * The platform of bundled images, their "id" in the firmware manifest; null for the user's
     * own files. "icopyx" images are written by the iCopy-X client, other platforms by the
     * standard one, and unnamed ones by what [Pm3Engine.iCopyX] says.
     */
    val platform: String? = null
)

/** Things the client reports outside the output of a command. Calls arrive on reader threads. */
interface Pm3Observer {
    fun onEvent(event: Pm3Event) {}

    /** Output while no command runs, such as a lost link or a reconnect. */
    fun onIdleOutput(text: String) {}

    fun onClientExit(code: Int) {}
}

interface Pm3Engine {
    val isNativeAvailable: Boolean
    /** Why the client cannot run here, or null. */
    val unavailableReason: String? get() = if (isNativeAvailable) null else "unsupported ABI"
    val isBusy: Boolean get() = false
    /** See [Pm3Launcher.iCopyX]. Changing it stops the client, which disconnects the reader. */
    var iCopyX: Boolean
        get() = false
        set(_) {}
    fun ensureInitialized(homeDir: File)
    fun ensureInitialized(homeDir: File, onProgress: ((Int) -> Unit)?) = ensureInitialized(homeDir)
    fun observe(observer: Pm3Observer?) {}
    fun open(port: String?, onChunk: (String) -> Unit = {}): Pm3Result
    /** Waits for a reader to connect to [port] on this phone. Only [kill] ends the wait. */
    fun listen(port: String, onChunk: (String) -> Unit = {}): Pm3Result =
        Pm3Result(-1, "", "This build cannot wait for a reader to connect.")
    fun close()
    fun isConnected(): Boolean
    fun isPm5(): Boolean
    fun isRdv4Fw(): Boolean = false
    fun hasFlash(): Boolean = false
    fun hasSmartcard(): Boolean = false
    /** The connected reader answers over its UART (FPC or an add-on on it), not USB. */
    fun viaFpc(): Boolean = false
    fun clientVersion(): String
    fun execute(command: String, onChunk: (String) -> Unit = {}): Pm3Result
    fun cancel()
    /** Stops the running command without ever killing the client. */
    fun interrupt() = cancel()
    /** Stops the client; the next command starts a fresh one. */
    fun kill() {}
    /** Drops the commands still waiting their turn; the running one is left alone. */
    fun dropQueued() {}
    /** Ends a command that did not stop when asked, with the client. Host tools go on. */
    fun killRunningCommand() {}
    /** One line for the running command, Enter alone when empty; false if nothing would read it. */
    fun sendInput(text: String): Boolean
    /** A key for the running command; only one that reads keys takes more than Enter. */
    fun sendKey(key: Pm3Key): Boolean = key == Pm3Key.ENTER && sendInput("")
    /** What the running command is asking, or null. */
    val inputPrompt: InputPrompt? get() = null
    /** Whether the running command would read a typed line. */
    val takesText: Boolean get() = isBusy
    /** Whether stopping it ends the client, because Enter would answer a question of its. */
    val enterAnswers: Boolean get() = false
    fun vocabulary(onlyAvailable: Boolean = true): List<String>
    /** The client's commands.json, which describes every command, or null without a client. */
    val commandsFile: File? get() = null
    /** The client's plot, or null when there is nothing to show. */
    fun graph(): Pm3Graph? = null
    /** The plot as last reported, without asking the client (safe while a command runs). */
    fun lastGraph(): Pm3Graph? = graph()
    /** Names of the bundled host tools (mfkey32, hitag2crack helpers, …) available on this device's ABI. */
    fun toolNames(): List<String> = emptyList()
    /** Runs a bundled host tool to completion. */
    fun runTool(name: String, args: List<String>, onChunk: (String) -> Unit = {}): Pm3Result =
        Pm3Result(-1, "", "Host tools need the native client.")
    fun flash(
        port: String,
        imagePaths: List<String>,
        unlockBootloader: Boolean,
        force: Boolean,
        onChunk: (String) -> Unit = {}
    ): Pm3Result
    fun flash(request: Pm3FlashRequest, onChunk: (String) -> Unit): Pm3Result =
        flash(request.port, request.images, request.unlockBootloader, request.force, onChunk)

    /** Runs one of the client's one-shot modes on [port]. */
    fun oneShot(operation: Pm3OneShot, port: String, wireless: Boolean = false, onChunk: (String) -> Unit = {}): Pm3Result =
        Pm3Result(-1, "", "This needs a real reader and the native client.")

    /** Why the reader of the last [open] can't be flashed over BT, BLE or Wi-Fi, null when it can. */
    val wirelessFlashBlock: String? get() = null
    /** Why [flash] would refuse [request] without touching the reader, or null. */
    fun flashRefusal(request: Pm3FlashRequest): String? = null
}

/**
 * Decodes streamed UTF-8 byte chunks safely across arbitrary pipe read boundaries.
 */
internal class StreamingUtf8Collector(
    private val onChunk: (String) -> Unit
) : Pm3OutputListener {
    /** False for output nobody asks for as a whole, such as what the client says while idle. */
    var keep = true
    private val decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var pending = ByteArray(0)
    private val buffer = StringBuilder()
    private var finished = false

    // a killed client's reader thread can still deliver after the result was taken
    @Synchronized
    override fun onOutputBytes(data: ByteArray, length: Int) {
        if (finished || length <= 0) return
        val combined = if (pending.isEmpty()) {
            ByteBuffer.wrap(data, 0, length)
        } else {
            val merged = ByteArray(pending.size + length)
            System.arraycopy(pending, 0, merged, 0, pending.size)
            System.arraycopy(data, 0, merged, pending.size, length)
            pending = ByteArray(0)
            ByteBuffer.wrap(merged)
        }
        val chars = CharBuffer.allocate(combined.remaining() + 4)
        decoder.decode(combined, chars, false)
        if (combined.hasRemaining()) {
            pending = ByteArray(combined.remaining())
            combined.get(pending)
        }
        chars.flip()
        if (chars.hasRemaining()) {
            val text = chars.toString()
            retain(text)
            onChunk(text)
        }
    }

    // a live tune prints for as long as it runs: only its end is kept, cut in large steps
    private fun retain(text: String) {
        if (!keep) return
        buffer.append(text)
        if (buffer.length <= 2 * RETAINED_CHARS) return
        val from = buffer.length - RETAINED_CHARS
        val line = buffer.indexOf("\n", from)
        buffer.delete(0, if (line < 0 || line + 1 >= buffer.length) from else line + 1)
        buffer.trimToSize()
    }

    @Synchronized
    fun finish(): String {
        if (finished) return buffer.toString()
        finished = true
        val tail = ByteBuffer.wrap(pending)
        pending = ByteArray(0)
        val chars = CharBuffer.allocate(tail.remaining() + 4)
        decoder.decode(tail, chars, true)
        decoder.flush(chars)
        chars.flip()
        if (chars.hasRemaining()) {
            val text = chars.toString()
            retain(text)
            onChunk(text)
        }
        return buffer.toString()
    }

    private companion object {
        const val RETAINED_CHARS = 1 shl 20
    }
}
