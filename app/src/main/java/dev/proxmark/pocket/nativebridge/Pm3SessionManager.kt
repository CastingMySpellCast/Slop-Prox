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
 * Coordinates the Iceman client (or the demo engine), its files and any active
 * socket bridge (Bluetooth Classic SPP, USB OTG, BLE, or Wi-Fi TCP).
 */
class Pm3SessionManager(
    private val context: Context,
    private val nativeEngine: Pm3Engine = ProcessPm3Engine(Pm3Runtime(context)),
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

    /** While true the link belongs to the flasher or another one-shot run and nothing may close it. */
    @Volatile var isFlashing: Boolean = false
        private set

    val hasNativeEngine: Boolean get() = nativeEngine.isNativeAvailable
    val currentTransport: TransportKind get() = activeTransport
    val isDemoActive: Boolean get() = usingDemo
    val isBusy: Boolean get() = engine.isBusy

    /**
     * Never silently fall back to DemoPm3Engine when the client is unavailable:
     * only use demoEngine when the user explicitly entered Demo mode.
     */
    private val engine: Pm3Engine
        get() = if (usingDemo) demoEngine else nativeEngine

    /** Prompts, device capabilities, plot and picture requests and unsolicited output. */
    fun observe(observer: Pm3Observer?) = nativeEngine.observe(observer)

    suspend fun ensureReady(onExtractProgress: ((Int) -> Unit)? = null): File = withContext(Dispatchers.IO) {
        initializedHome?.let { return@withContext it }
        initMutex.lock()
        try {
            initializedHome?.let { return@withContext it }
            val home = resourceExtractor?.invoke(context) ?: Pm3Resources.homeDir(context).also {
                File(it, ".proxmark3").mkdirs()
            }
            if (nativeEngine.isNativeAvailable) nativeEngine.ensureInitialized(home, onExtractProgress)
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
        checkNotFlashing()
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
        checkNotFlashing()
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
        checkNotFlashing()
        closeInternal()
        usingDemo = false
        activeTransport = TransportKind.OFFLINE
        if (!nativeEngine.isNativeAvailable) {
            return@withContext Pm3Result(
                -1,
                "",
                "Proxmark3 client unavailable: ${nativeEngine.unavailableReason ?: "unsupported ABI"}"
            )
        }
        nativeEngine.open(null, onChunk)
    }

    suspend fun openDemo(onChunk: (String) -> Unit = {}): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        checkNotFlashing()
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

    /** Stops the client; it starts again, offline, with the next command. */
    fun killClient() {
        if (!isFlashing) engine.kill()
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

    suspend fun graph(): Pm3Graph? = withContext(Dispatchers.IO) {
        ensureReady()
        engine.graph()
    }

    suspend fun lastGraph(): Pm3Graph? = withContext(Dispatchers.IO) {
        engine.lastGraph()
    }

    suspend fun graphBuffer(maxSamples: Int = 65_536): IntArray = withContext(Dispatchers.IO) {
        ensureReady()
        engine.graphBuffer(maxSamples)
    }

    suspend fun demodBuffer(maxBits: Int = 8192): ByteArray = withContext(Dispatchers.IO) {
        ensureReady()
        engine.demodBuffer(maxBits)
    }

    suspend fun runTool(name: String, args: List<String>, onChunk: (String) -> Unit): Pm3Result =
        withContext(Dispatchers.IO) {
            ensureReady()
            engine.runTool(name, args, onChunk)
        }

    /**
     * Flashes over USB OTG through a [ReconnectableSocketBridge], so the flasher can
     * send CMD_START_FLASH, close the port and find the bootloader again.
     * [request]'s port is replaced by the bridge's.
     */
    suspend fun flashOverUsb(
        linkProvider: (attempt: Int) -> HardwareLink?,
        request: Pm3FlashRequest,
        onChunk: (String) -> Unit
    ): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        flashOverBridge(linkProvider, request, onChunk)
    }

    /**
     * Flashes over Bluetooth or BLE, which needs a BWM capable bootloader on the
     * reader. The flasher reconnects after the reader reboots, so the link is
     * opened again by [linkProvider].
     */
    suspend fun flashWireless(
        linkProvider: (attempt: Int) -> HardwareLink?,
        request: Pm3FlashRequest,
        onChunk: (String) -> Unit
    ): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        flashOverBridge(linkProvider, request.copy(wireless = true), onChunk)
    }

    private fun flashOverBridge(
        linkProvider: (attempt: Int) -> HardwareLink?,
        request: Pm3FlashRequest,
        onChunk: (String) -> Unit
    ): Pm3Result = overBridge(linkProvider) { port ->
        nativeEngine.flash(request.copy(port = port), onChunk)
    }

    private fun overBridge(
        linkProvider: (attempt: Int) -> HardwareLink?,
        run: (port: String) -> Pm3Result
    ): Pm3Result {
        checkNotFlashing()
        closeInternal()
        usingDemo = false
        val flashBridge = ReconnectableSocketBridge(linkProvider)
        bridge = flashBridge
        isFlashing = true
        flashBridge.start()
        return try {
            run(flashBridge.pm3PortSpec)
        } finally {
            isFlashing = false
            closeInternal()
        }
    }

    /** Reboot to bootloader or a memory dump over the same reconnectable bridge as flashing. */
    suspend fun oneShotOverBridge(
        linkProvider: (attempt: Int) -> HardwareLink?,
        operation: Pm3OneShot,
        wireless: Boolean,
        onChunk: (String) -> Unit
    ): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        overBridge(linkProvider) { port -> nativeEngine.oneShot(operation, port, wireless, onChunk) }
    }

    suspend fun oneShotOverTcp(
        host: String,
        port: Int,
        operation: Pm3OneShot,
        onChunk: (String) -> Unit
    ): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        if (usingDemo) {
            return@withContext demoEngine.oneShot(operation, "demo", false, onChunk)
        }
        checkNotFlashing()
        closeInternal()
        usingDemo = false
        isFlashing = true
        try {
            nativeEngine.oneShot(operation, "tcp:${host.trim()}:$port", false, onChunk)
        } finally {
            isFlashing = false
        }
    }

    suspend fun flashOverTcp(
        host: String,
        port: Int,
        request: Pm3FlashRequest,
        onChunk: (String) -> Unit
    ): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        if (usingDemo) {
            return@withContext demoEngine.flash(request, onChunk)
        }
        checkNotFlashing()
        closeInternal()
        usingDemo = false
        isFlashing = true
        try {
            nativeEngine.flash(request.copy(port = "tcp:${host.trim()}:$port"), onChunk)
        } finally {
            isFlashing = false
        }
    }

    /**
     * Non-blocking abort safe to call from the Android Main Thread: asks the running
     * command to stop and tears down the transport bridge so blocked I/O unblocks.
     */
    fun abortBridgeNonBlocking() {
        if (isFlashing) return
        runCatching { engine.interrupt() }
        val activeBridge = bridge
        bridge = null
        runCatching { activeBridge?.close() }
    }

    /** Full close on Dispatchers.IO: aborts the bridge first, then the engine, without blocking UI. */
    suspend fun closeAsync() = withContext(Dispatchers.IO) {
        closeInternal()
    }

    fun close() {
        closeInternal()
    }

    private fun checkNotFlashing() {
        if (isFlashing) throw IOException("Firmware flashing is in progress.")
    }

    private fun closeInternal() {
        if (isFlashing) return
        // the bridge goes first so a command waiting on the link can return
        abortBridgeNonBlocking()
        val currentEngine = engine
        runCatching { currentEngine.close() }
        activeTransport = TransportKind.OFFLINE
        usingDemo = false
    }
}
