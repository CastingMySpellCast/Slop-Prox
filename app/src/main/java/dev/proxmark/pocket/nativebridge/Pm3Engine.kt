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

/**
 * JNI binding to libpm3_jni.so (upstream RRG/Iceman libpm3rrg_rdv4_static).
 */
object Pm3NativeBridge {
    @Volatile var loaded: Boolean = false
        private set
    @Volatile var loadError: String? = null
        private set

    init {
        try {
            System.loadLibrary("pm3_jni")
            loaded = true
            loadError = null
        } catch (t: Throwable) {
            loaded = false
            loadError = t.message ?: t::class.java.simpleName
        }
    }

    /** Loads a host-compiled libpm3_jni.so in JVM integration tests without altering Android runtime behavior. */
    internal fun loadHostLibrary(file: File): Boolean {
        if (loaded) return true
        return try {
            System.load(file.absolutePath)
            loaded = true
            loadError = null
            true
        } catch (t: Throwable) {
            loadError = t.message ?: t::class.java.simpleName
            false
        }
    }

    external fun nativeInit(homeDir: String)
    external fun nativeOpen(port: String?, listener: Pm3OutputListener?): Int
    external fun nativeClose()
    external fun nativeIsConnected(): Boolean
    external fun nativeIsPm5(): Boolean
    external fun nativeIsRdv4Fw(): Boolean
    external fun nativeHasFlash(): Boolean
    external fun nativeHasSmartcard(): Boolean
    external fun nativeVersion(): String
    external fun nativeLastError(): String
    external fun nativeExecuteStream(command: String, listener: Pm3OutputListener?): Int
    external fun nativeCancel()
    external fun nativeSendInput(text: String): Boolean
    external fun nativeVocabulary(onlyAvailable: Boolean): Array<String>
    external fun nativeFlash(
        port: String,
        imagePaths: Array<String>,
        unlockBootloader: Boolean,
        force: Boolean,
        listener: Pm3OutputListener?
    ): Int
    external fun nativeGetGraphBuffer(maxSamples: Int): IntArray
    external fun nativeGetDemodBuffer(maxBits: Int): ByteArray
}

interface Pm3Engine {
    val isNativeAvailable: Boolean
    fun ensureInitialized(homeDir: File)
    fun open(port: String?, onChunk: (String) -> Unit = {}): Pm3Result
    fun close()
    fun isConnected(): Boolean
    fun isPm5(): Boolean
    fun isRdv4Fw(): Boolean = false
    fun hasFlash(): Boolean = false
    fun hasSmartcard(): Boolean = false
    fun clientVersion(): String
    fun execute(command: String, onChunk: (String) -> Unit = {}): Pm3Result
    fun cancel()
    fun sendInput(text: String): Boolean
    fun vocabulary(onlyAvailable: Boolean = true): List<String>
    fun graphBuffer(maxSamples: Int = 65_536): IntArray = IntArray(0)
    fun demodBuffer(maxBits: Int = 8192): ByteArray = ByteArray(0)
    fun flash(
        port: String,
        imagePaths: List<String>,
        unlockBootloader: Boolean,
        force: Boolean,
        onChunk: (String) -> Unit = {}
    ): Pm3Result
}

/**
 * Decodes streamed UTF-8 byte chunks safely across arbitrary pipe read boundaries.
 */
internal class StreamingUtf8Collector(
    private val onChunk: (String) -> Unit
) : Pm3OutputListener {
    private val decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var pending = ByteArray(0)
    private val buffer = StringBuilder()

    @Synchronized
    override fun onOutputBytes(data: ByteArray, length: Int) {
        if (length <= 0) return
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
            buffer.append(text)
            onChunk(text)
        }
    }

    @Synchronized
    fun finish(): String {
        val tail = ByteBuffer.wrap(pending)
        pending = ByteArray(0)
        val chars = CharBuffer.allocate(tail.remaining() + 4)
        decoder.decode(tail, chars, true)
        decoder.flush(chars)
        chars.flip()
        if (chars.hasRemaining()) {
            val text = chars.toString()
            buffer.append(text)
            onChunk(text)
        }
        return buffer.toString()
    }
}

class NativePm3Engine : Pm3Engine {
    override val isNativeAvailable: Boolean get() = Pm3NativeBridge.loaded

    override fun ensureInitialized(homeDir: File) {
        if (!Pm3NativeBridge.loaded) return
        homeDir.mkdirs()
        File(homeDir, ".proxmark3").mkdirs()
        Pm3NativeBridge.nativeInit(homeDir.absolutePath)
    }

    override fun open(port: String?, onChunk: (String) -> Unit): Pm3Result {
        if (!Pm3NativeBridge.loaded) {
            return Pm3Result(-1, "", "Native Proxmark3 library unavailable: ${Pm3NativeBridge.loadError}")
        }
        val collector = StreamingUtf8Collector(onChunk)
        val status = Pm3NativeBridge.nativeOpen(port, collector)
        val output = collector.finish()
        val err = if (status == 0) null else Pm3NativeBridge.nativeLastError().ifBlank { "Open failed ($status)" }
        return Pm3Result(status, output, err)
    }

    override fun close() {
        if (Pm3NativeBridge.loaded) {
            Pm3NativeBridge.nativeClose()
        }
    }

    override fun isConnected(): Boolean = Pm3NativeBridge.loaded && Pm3NativeBridge.nativeIsConnected()
    override fun isPm5(): Boolean = Pm3NativeBridge.loaded && Pm3NativeBridge.nativeIsPm5()
    override fun isRdv4Fw(): Boolean = Pm3NativeBridge.loaded && Pm3NativeBridge.nativeIsRdv4Fw()
    override fun hasFlash(): Boolean = Pm3NativeBridge.loaded && Pm3NativeBridge.nativeHasFlash()
    override fun hasSmartcard(): Boolean = Pm3NativeBridge.loaded && Pm3NativeBridge.nativeHasSmartcard()

    override fun clientVersion(): String =
        if (Pm3NativeBridge.loaded) Pm3NativeBridge.nativeVersion() else "Unavailable"

    override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
        if (!Pm3NativeBridge.loaded) {
            return Pm3Result(-1, "", "Native Proxmark3 library unavailable: ${Pm3NativeBridge.loadError}")
        }
        val collector = StreamingUtf8Collector(onChunk)
        val status = Pm3NativeBridge.nativeExecuteStream(command, collector)
        val output = collector.finish()
        val err = if (status == 0) null else Pm3NativeBridge.nativeLastError().ifBlank { null }
        return Pm3Result(status, output, err)
    }

    override fun cancel() {
        if (Pm3NativeBridge.loaded) {
            Pm3NativeBridge.nativeCancel()
        }
    }

    override fun sendInput(text: String): Boolean =
        Pm3NativeBridge.loaded && Pm3NativeBridge.nativeSendInput(text)

    override fun vocabulary(onlyAvailable: Boolean): List<String> =
        if (Pm3NativeBridge.loaded) Pm3NativeBridge.nativeVocabulary(onlyAvailable).toList() else emptyList()

    override fun graphBuffer(maxSamples: Int): IntArray =
        if (Pm3NativeBridge.loaded) Pm3NativeBridge.nativeGetGraphBuffer(maxSamples) else IntArray(0)

    override fun demodBuffer(maxBits: Int): ByteArray =
        if (Pm3NativeBridge.loaded) Pm3NativeBridge.nativeGetDemodBuffer(maxBits) else ByteArray(0)

    override fun flash(
        port: String,
        imagePaths: List<String>,
        unlockBootloader: Boolean,
        force: Boolean,
        onChunk: (String) -> Unit
    ): Pm3Result {
        if (!Pm3NativeBridge.loaded) {
            return Pm3Result(-1, "", "Native Proxmark3 library unavailable: ${Pm3NativeBridge.loadError}")
        }
        val collector = StreamingUtf8Collector(onChunk)
        val status = Pm3NativeBridge.nativeFlash(
            port,
            imagePaths.toTypedArray(),
            unlockBootloader,
            force,
            collector
        )
        val output = collector.finish()
        val err = if (status == 0) null else Pm3NativeBridge.nativeLastError().ifBlank { "Flash failed ($status)" }
        return Pm3Result(status, output, err)
    }
}
