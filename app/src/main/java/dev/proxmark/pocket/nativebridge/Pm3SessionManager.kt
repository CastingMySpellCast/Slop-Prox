package dev.proxmark.pocket.nativebridge

import android.content.Context
import dev.proxmark.pocket.transport.AbstractSocketBridge
import dev.proxmark.pocket.transport.HardwareLink
import dev.proxmark.pocket.transport.TransportKind
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Coordinates the embedded RRG/Iceman Pm3Engine, unpacked resources, and any
 * active AbstractSocketBridge (Bluetooth Classic SPP, USB OTG, BLE, or Wi-Fi TCP).
 */
class Pm3SessionManager(
    private val context: Context,
    private val nativeEngine: Pm3Engine = NativePm3Engine(),
    private val demoEngine: Pm3Engine = DemoPm3Engine()
) {
    @Volatile private var bridge: AbstractSocketBridge? = null
    @Volatile private var activeTransport: TransportKind = TransportKind.OFFLINE
    @Volatile private var initializedHome: File? = null
    @Volatile private var usingDemo: Boolean = false
    private val initMutex = kotlinx.coroutines.sync.Mutex()

    val hasNativeEngine: Boolean get() = nativeEngine.isNativeAvailable
    val currentTransport: TransportKind get() = activeTransport

    private val engine: Pm3Engine
        get() = if (usingDemo || !nativeEngine.isNativeAvailable) demoEngine else nativeEngine

    suspend fun ensureReady(): File = withContext(Dispatchers.IO) {
        initializedHome?.let { return@withContext it }
        initMutex.lock()
        try {
            initializedHome?.let { return@withContext it }
            val home = if (nativeEngine.isNativeAvailable) {
                Pm3Resources.ensureExtracted(context).also {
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

    suspend fun openHardwareLink(
        link: HardwareLink,
        onDisconnected: () -> Unit,
        onChunk: (String) -> Unit
    ): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        closeInternal()
        usingDemo = false
        val newBridge = AbstractSocketBridge(link) {
            onDisconnected()
        }
        bridge = newBridge
        newBridge.start()
        val result = engine.open(newBridge.pm3PortSpec, onChunk)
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
        engine.open(null, onChunk)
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
        val live = engine.vocabulary(onlyAvailable)
        if (live.isNotEmpty()) live else demoEngine.vocabulary(onlyAvailable)
    }

    suspend fun flashOverLink(
        link: HardwareLink,
        imagePaths: List<String>,
        unlockBootloader: Boolean,
        force: Boolean,
        onChunk: (String) -> Unit
    ): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        closeInternal()
        usingDemo = false
        val flashBridge = AbstractSocketBridge(link)
        bridge = flashBridge
        flashBridge.start()
        try {
            engine.flash(flashBridge.pm3PortSpec, imagePaths, unlockBootloader, force, onChunk)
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
        closeInternal()
        usingDemo = false
        engine.flash("tcp:${host.trim()}:$port", imagePaths, unlockBootloader, force, onChunk)
    }

    fun close() {
        closeInternal()
    }

    private fun closeInternal() {
        runCatching { engine.close() }
        val activeBridge = bridge
        bridge = null
        runCatching { activeBridge?.close() }
        activeTransport = TransportKind.OFFLINE
        usingDemo = false
    }
}
