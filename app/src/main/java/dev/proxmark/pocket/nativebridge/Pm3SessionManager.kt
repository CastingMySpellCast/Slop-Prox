package dev.proxmark.pocket.nativebridge

import android.content.Context
import dev.proxmark.pocket.transport.AbstractSocketBridge
import dev.proxmark.pocket.transport.HardwareLink
import dev.proxmark.pocket.transport.ReconnectableSocketBridge
import dev.proxmark.pocket.transport.TransportKind
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Coordinates the embedded RRG/Iceman Pm3Engine, unpacked resources, and any
 * active socket bridge (Bluetooth Classic SPP, USB OTG, BLE, or Wi-Fi TCP).
 */
class Pm3SessionManager(
    private val context: Context,
    private val nativeEngine: Pm3Engine = NativePm3Engine(),
    private val demoEngine: Pm3Engine = DemoPm3Engine(),
    private val resourceExtractor: ((Context) -> File)? = null,
    private val bridgeFactory: (HardwareLink, () -> Unit) -> Pair<String, Closeable> = { link, onDisc ->
        val b = AbstractSocketBridge(link) { onDisc() }
        b.start()
        b.pm3PortSpec to b
    }
) {
    @Volatile private var bridge: Closeable? = null
    @Volatile private var activeTransport: TransportKind = TransportKind.OFFLINE
    @Volatile private var initializedHome: File? = null
    @Volatile private var usingDemo: Boolean = false
    private val initMutex = kotlinx.coroutines.sync.Mutex()

    val hasNativeEngine: Boolean get() = nativeEngine.isNativeAvailable
    val currentTransport: TransportKind get() = activeTransport
    val isDemoActive: Boolean get() = usingDemo

    /**
     * Never silently fall back to DemoPm3Engine when native libpm3_jni.so is unavailable:
     * only use demoEngine when the user explicitly entered Demo mode.
     */
    private val engine: Pm3Engine
        get() = if (usingDemo) demoEngine else nativeEngine

    suspend fun ensureReady(onExtractProgress: ((Int) -> Unit)? = null): File = withContext(Dispatchers.IO) {
        initializedHome?.let { return@withContext it }
        initMutex.lock()
        try {
            initializedHome?.let { return@withContext it }
            val home = if (nativeEngine.isNativeAvailable) {
                val extracted = resourceExtractor?.invoke(context)
                    ?: Pm3Resources.ensureExtracted(context, onExtractProgress)
                extracted.also {
                    nativeEngine.ensureInitialized(it)
                }
            } else {
                Pm3Resources.homeDir(context).also {
                    it.mkdirs()
                    File(it, ".proxmark3").mkdirs()
                }
            }
            demoEngine.ensureInitialized(home)
            initializedHome = home
            home
        } finally {
            initMutex.unlock()
        }
    }

    fun clientVersion(): String = engine.clientVersion()
    fun isConnected(): Boolean = engine.isConnected()
    fun isPm5(): Boolean = engine.isPm5()
    fun isRdv4Fw(): Boolean = engine.isRdv4Fw()
    fun hasFlash(): Boolean = engine.hasFlash()
    fun hasSmartcard(): Boolean = engine.hasSmartcard()

    suspend fun openHardwareLink(
        link: HardwareLink,
        onDisconnected: () -> Unit,
        onChunk: (String) -> Unit
    ): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        closeInternal()
        usingDemo = false
        val (portSpec, newBridge) = bridgeFactory(link, onDisconnected)
        bridge = newBridge
        val result = engine.open(portSpec, onChunk)
        if (!result.ok) {
            closeInternal()
            throw IOException(result.error ?: "Proxmark did not respond on ${link.label}.")
        }
        activeTransport = link.kind
        result
    }

    suspend fun openTcp(
        host: String,
        port: Int,
        onChunk: (String) -> Unit
    ): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        closeInternal()
        usingDemo = false
        val cleanHost = host.trim()
        if (cleanHost.isEmpty() || port !in 1..65535) {
            throw IOException("Enter a valid host and TCP port (1–65535).")
        }
        val spec = "tcp:$cleanHost:$port"
        val result = engine.open(spec, onChunk)
        if (!result.ok) {
            closeInternal()
            throw IOException(result.error ?: "Could not reach Proxmark at $cleanHost:$port.")
        }
        activeTransport = TransportKind.WIFI_TCP
        result
    }

    suspend fun openOffline(onChunk: (String) -> Unit = {}): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        closeInternal()
        usingDemo = false
        activeTransport = TransportKind.OFFLINE
        if (!nativeEngine.isNativeAvailable) {
            return@withContext Pm3Result(
                -1,
                "",
                "Native Proxmark3 library unavailable: ${Pm3NativeBridge.loadError ?: "unsupported ABI"}"
            )
        }
        nativeEngine.open(null, onChunk)
    }

    suspend fun openDemo(onChunk: (String) -> Unit = {}): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        closeInternal()
        usingDemo = true
        activeTransport = TransportKind.DEMO
        demoEngine.open("demo", onChunk)
    }

    suspend fun execute(command: String, onChunk: (String) -> Unit): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        engine.execute(command, onChunk)
    }

    fun cancel() {
        engine.cancel()
    }

    fun sendInput(text: String): Boolean = engine.sendInput(text)

    suspend fun vocabulary(onlyAvailable: Boolean = true): List<String> = withContext(Dispatchers.IO) {
        ensureReady()
        if (usingDemo) {
            demoEngine.vocabulary(onlyAvailable)
        } else if (nativeEngine.isNativeAvailable) {
            nativeEngine.vocabulary(onlyAvailable)
        } else {
            emptyList()
        }
    }

    suspend fun graphBuffer(maxSamples: Int = 65_536): IntArray = withContext(Dispatchers.IO) {
        ensureReady()
        engine.graphBuffer(maxSamples)
    }

    suspend fun demodBuffer(maxBits: Int = 8192): ByteArray = withContext(Dispatchers.IO) {
        ensureReady()
        engine.demodBuffer(maxBits)
    }

    /**
     * Flashes firmware over USB OTG using a ReconnectableSocketBridge so upstream `pm3_flash`
     * can trigger `CMD_START_FLASH`, close connection #1, and reconnect to the re-enumerated
     * bootloader device on connection #2.
     */
    suspend fun flashOverUsb(
        linkProvider: (attempt: Int) -> HardwareLink?,
        imagePaths: List<String>,
        unlockBootloader: Boolean,
        force: Boolean,
        onChunk: (String) -> Unit
    ): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        closeInternal()
        usingDemo = false
        val flashBridge = ReconnectableSocketBridge(linkProvider)
        bridge = flashBridge
        flashBridge.start()
        try {
            nativeEngine.flash(flashBridge.pm3PortSpec, imagePaths, unlockBootloader, force, onChunk)
        } finally {
            closeInternal()
        }
    }

    suspend fun flashOverTcp(
        host: String,
        port: Int,
        imagePaths: List<String>,
        unlockBootloader: Boolean,
        force: Boolean,
        onChunk: (String) -> Unit
    ): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        if (usingDemo) {
            return@withContext demoEngine.flash("demo", imagePaths, unlockBootloader, force, onChunk)
        }
        closeInternal()
        usingDemo = false
        nativeEngine.flash("tcp:${host.trim()}:$port", imagePaths, unlockBootloader, force, onChunk)
    }

    /**
     * Non-blocking abort safe to call from the Android Main Thread: signals soft cancel and
     * tears down the underlying transport bridge immediately so blocked native I/O unblocks.
     */
    fun abortBridgeNonBlocking() {
        runCatching { engine.cancel() }
        val activeBridge = bridge
        bridge = null
        runCatching { activeBridge?.close() }
    }

    /** Full close on Dispatchers.IO: aborts bridge first, then closes the native engine without blocking UI. */
    suspend fun closeAsync() = withContext(Dispatchers.IO) {
        closeInternal()
    }

    fun close() {
        closeInternal()
    }

    private fun closeInternal() {
        // Order matters (P0-2): cancel + close the socket bridge FIRST so any blocked native
        // read/uart_receive unblocks and releases g_api_lock BEFORE engine.close() acquires it.
        abortBridgeNonBlocking()
        val currentEngine = engine
        runCatching { currentEngine.close() }
        activeTransport = TransportKind.OFFLINE
        usingDemo = false
    }
}
