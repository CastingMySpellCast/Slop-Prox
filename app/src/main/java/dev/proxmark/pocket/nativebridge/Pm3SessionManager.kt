package dev.proxmark.pocket.nativebridge

import android.content.Context
import dev.proxmark.pocket.transport.AbstractSocketBridge
import dev.proxmark.pocket.transport.HardwareLink
import dev.proxmark.pocket.transport.NetworkEndpoint
import dev.proxmark.pocket.transport.NetworkProtocol
import dev.proxmark.pocket.transport.ReconnectableSocketBridge
import dev.proxmark.pocket.transport.TransportKind
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A reader that did not connect; [output] is what the client printed while trying. */
class Pm3ConnectException(message: String, val output: String) : IOException(message)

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
    },
    private val flashBridgeFactory: ((attempt: Int) -> HardwareLink?) -> ReconnectableSocketBridge =
        { ReconnectableSocketBridge(it) }
) {
    @Volatile private var bridge: Closeable? = null
    @Volatile private var activeTransport: TransportKind = TransportKind.OFFLINE
    @Volatile private var initializedHome: File? = null
    @Volatile private var usingDemo: Boolean = false
    private val initMutex = kotlinx.coroutines.sync.Mutex()
    // held while a link is opened, closed or flashed over
    private val linkLock = ReentrantLock()
    // disconnects asked for, a connect that was in flight then must not stay open
    private val aborts = AtomicLong()
    // cancel() and killClient(), which also drop what has not reached the engine yet
    private val cancels = AtomicLong()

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

    /** Whether the reader is taken to be an iCopy-X, see [setICopyX]. */
    val iCopyX: Boolean get() = nativeEngine.iCopyX

    /**
     * Says whether the reader is an iCopy-X, which it cannot report itself. Kept across
     * restarts. A change closes the link, and the next connect or command starts the client
     * built for that reader.
     */
    suspend fun setICopyX(enabled: Boolean) = withContext(Dispatchers.IO) {
        checkNotFlashing()
        linkLock.withLock {
            if (nativeEngine.iCopyX != enabled) {
                if (!usingDemo) closeLocked()
                nativeEngine.iCopyX = enabled
            }
        }
    }

    /** Why the connected reader can't be flashed without a cable, or null when it can. */
    val wirelessFlashBlock: String? get() = engine.wirelessFlashBlock

    /**
     * Why [request] would be refused, or null; set [Pm3FlashRequest.wireless] for BT, BLE and
     * Wi-Fi. A screen can ask before it gives up the link, which a refused flash does not.
     */
    fun flashRefusal(request: Pm3FlashRequest): String? = engine.flashRefusal(request)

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
    fun viaFpc(): Boolean = engine.viaFpc()

    suspend fun openHardwareLink(
        link: HardwareLink,
        onDisconnected: () -> Unit,
        onChunk: (String) -> Unit
    ): Pm3Result {
        val asked = aborts.get()
        var bridged = false
        try {
            return withContext(Dispatchers.IO) {
                ensureReady()
                checkNotFlashing()
                linkLock.withLock {
                    closeLocked()
                    val (portSpec, newBridge) = bridgeFactory(link, onDisconnected)
                    bridge = newBridge
                    bridged = true
                    val result = engine.open(portSpec, onChunk)
                    checkStillWanted(asked)
                    if (!result.ok) {
                        closeLocked()
                        throw Pm3ConnectException(result.error ?: "Proxmark did not respond on ${link.label}.", result.output)
                    }
                    activeTransport = link.kind
                    result
                }
            }
        } finally {
            // the bridge closes its link, without one it is closed here
            if (!bridged) runCatching { link.close() }
        }
    }

    suspend fun openTcp(host: String, port: Int, onChunk: (String) -> Unit): Pm3Result =
        openNetwork(NetworkEndpoint(NetworkProtocol.TCP, host.trim(), port), onChunk)

    /** A reader the client connects to by itself, over TCP, UDP or WebSocket. */
    suspend fun openNetwork(endpoint: NetworkEndpoint, onChunk: (String) -> Unit): Pm3Result {
        val asked = aborts.get()
        return withContext(Dispatchers.IO) {
            ensureReady()
            checkNotFlashing()
            // re-validates host/port/path/bind the same way NetworkEndpoint.parse() does for a typed
            // one: an endpoint built directly (as openTcp does) skips that constructor-time check, and
            // the host becomes part of a command line, so a stray ';', quote or control character here
            // must not reach the client unchallenged.
            runCatching {
                NetworkEndpoint.parse(endpoint.protocol, endpoint.host, endpoint.port.toString(), endpoint.path, endpoint.bind)
            }.onFailure { throw IOException(it.message ?: "Enter a valid host and port (1–65535).") }
            linkLock.withLock {
                closeLocked()
                val result = engine.open(endpoint.portSpec, onChunk)
                checkStillWanted(asked)
                if (!result.ok) {
                    closeLocked()
                    val reason = result.error ?: "Proxmark3 did not answer."
                    throw Pm3ConnectException("Could not connect to ${endpoint.label}.\n$reason", result.output)
                }
                activeTransport = TransportKind.WIFI_TCP
                result
            }
        }
    }

    /** Waits for a reader to connect to this phone over TCP. [killClient] ends the wait. */
    suspend fun listen(port: Int, onChunk: (String) -> Unit): Pm3Result {
        val asked = aborts.get()
        return withContext(Dispatchers.IO) {
            ensureReady()
            checkNotFlashing()
            if (port !in 1..65535) throw IOException("The port must be a number from 1 to 65535.")
            linkLock.withLock {
                closeLocked()
                // every IPv4 address of the phone, whichever network the reader is on
                val result = engine.listen("tcp:0.0.0.0:$port", onChunk)
                checkStillWanted(asked)
                if (!result.ok) {
                    closeLocked()
                    throw Pm3ConnectException(result.error ?: "No reader connected.", result.output)
                }
                activeTransport = TransportKind.WIFI_TCP
                result
            }
        }
    }

    private fun checkStillWanted(asked: Long) {
        if (aborts.get() == asked) return
        closeLocked()
        throw IOException("Connection cancelled.")
    }

    suspend fun openOffline(onChunk: (String) -> Unit = {}): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        checkNotFlashing()
        linkLock.withLock {
            // a connection made while the caller was still waiting stays
            if (isConnected() || usingDemo) return@withLock Pm3Result(0, "")
            closeLocked()
            if (!nativeEngine.isNativeAvailable) {
                Pm3Result(
                    -1,
                    "",
                    "Proxmark3 client unavailable: ${nativeEngine.unavailableReason ?: "unsupported ABI"}"
                )
            } else {
                nativeEngine.open(null, onChunk)
            }
        }
    }

    suspend fun openDemo(onChunk: (String) -> Unit = {}): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        checkNotFlashing()
        linkLock.withLock {
            closeLocked()
            usingDemo = true
            activeTransport = TransportKind.DEMO
            demoEngine.open("demo", onChunk)
        }
    }

    suspend fun execute(command: String, onChunk: (String) -> Unit): Pm3Result =
        execute(command, null, {}, onChunk)

    /** As [execute], after running [first] quietly on the same thread; Stop ends both. */
    suspend fun execute(
        command: String,
        first: String?,
        onFirst: (Pm3Result) -> Unit,
        onChunk: (String) -> Unit
    ): Pm3Result {
        val asked = cancels.get()
        return unlessCancelled {
            if (first != null) onFirst(engine.execute(first) {})
            if (cancels.get() != asked) Pm3Result(Pm3Client.ABORTED, "") else engine.execute(command, onChunk)
        }
    }

    // the hop to an IO thread takes a moment, a Stop tapped meanwhile has nothing to hit
    private suspend fun unlessCancelled(run: () -> Pm3Result): Pm3Result {
        val asked = cancels.get()
        return withContext(Dispatchers.IO) {
            ensureReady()
            if (cancels.get() != asked) Pm3Result(Pm3Client.ABORTED, "") else run()
        }
    }

    fun cancel() {
        cancels.incrementAndGet()
        engine.cancel()
    }

    /** Stops the client; it starts again, offline, with the next command. */
    fun killClient() {
        if (isFlashing) return
        cancels.incrementAndGet()
        engine.kill()
    }

    /** Stops the Iceman client even while the demo is shown. */
    fun restartNativeClient() {
        if (!isFlashing) nativeEngine.kill()
    }

    fun sendInput(text: String): Boolean = engine.sendInput(text)

    fun sendKey(key: Pm3Key): Boolean = engine.sendKey(key)

    fun inputPrompt(): InputPrompt? = engine.inputPrompt

    fun takesText(): Boolean = engine.takesText

    fun enterAnswers(): Boolean = engine.enterAnswers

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

    suspend fun commandsFile(): File? = withContext(Dispatchers.IO) {
        ensureReady()
        nativeEngine.commandsFile
    }

    suspend fun graph(): Pm3Graph? = withContext(Dispatchers.IO) {
        ensureReady()
        engine.graph()
    }

    suspend fun lastGraph(): Pm3Graph? = withContext(Dispatchers.IO) {
        engine.lastGraph()
    }

    suspend fun runTool(name: String, args: List<String>, onChunk: (String) -> Unit): Pm3Result =
        if (usingDemo) Pm3Result(-1, "", "Host tools are not part of the demo. Leave the demo, then run it again.")
        else unlessCancelled { engine.runTool(name, args, onChunk) }

    /** Names of the bundled host tools, from the real native engine (host tools run outside Demo mode). */
    suspend fun toolNames(): List<String> = withContext(Dispatchers.IO) {
        ensureReady()
        nativeEngine.toolNames()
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
    ): Pm3Result {
        checkNotFlashing()
        // refused before the link is given up
        nativeEngine.flashRefusal(request)?.let { return Pm3Result(-1, "", it) }
        return overBridge(linkProvider) { port -> nativeEngine.flash(request.copy(port = port), onChunk) }
    }

    private fun overBridge(
        linkProvider: (attempt: Int) -> HardwareLink?,
        run: (port: String) -> Pm3Result
    ): Pm3Result {
        checkNotFlashing()
        linkLock.withLock {
            closeLocked()
            val flashBridge = flashBridgeFactory(linkProvider)
            isFlashing = true
            bridge = flashBridge
            flashBridge.start()
            return try {
                run(flashBridge.pm3PortSpec)
            } finally {
                isFlashing = false
                closeLocked()
            }
        }
    }

    /** Reboot to bootloader or a memory dump over the same reconnectable bridge as flashing. */
    suspend fun oneShotOverBridge(
        linkProvider: (attempt: Int) -> HardwareLink?,
        operation: Pm3OneShot,
        wireless: Boolean,
        onChunk: (String) -> Unit
    ): Pm3Result {
        val asked = cancels.get()
        return withContext(Dispatchers.IO) {
            ensureReady()
            overBridge(linkProvider) { port ->
                // a Stop while the link was got ready has nothing else to hit
                if (cancels.get() != asked) Pm3Result(Pm3Client.ABORTED, "")
                else nativeEngine.oneShot(operation, port, wireless, onChunk)
            }
        }
    }

    suspend fun oneShotOverTcp(
        host: String,
        port: Int,
        operation: Pm3OneShot,
        onChunk: (String) -> Unit
    ): Pm3Result {
        val asked = cancels.get()
        return withContext(Dispatchers.IO) {
            ensureReady()
            if (usingDemo) {
                return@withContext demoEngine.oneShot(operation, "demo", false, onChunk)
            }
            checkNotFlashing()
            linkLock.withLock {
                closeLocked()
                if (cancels.get() != asked) return@withContext Pm3Result(Pm3Client.ABORTED, "")
                isFlashing = true
                try {
                    val spec = NetworkEndpoint(NetworkProtocol.TCP, host.trim(), port).portSpec
                    nativeEngine.oneShot(operation, spec, false, onChunk)
                } finally {
                    isFlashing = false
                }
            }
        }
    }

    suspend fun flashOverTcp(
        host: String,
        port: Int,
        request: Pm3FlashRequest,
        onChunk: (String) -> Unit
    ): Pm3Result = flashOverNetwork(NetworkEndpoint(NetworkProtocol.TCP, host.trim(), port).portSpec, request, onChunk)

    suspend fun flashOverNetwork(
        portSpec: String,
        request: Pm3FlashRequest,
        onChunk: (String) -> Unit
    ): Pm3Result = withContext(Dispatchers.IO) {
        ensureReady()
        if (usingDemo) {
            return@withContext demoEngine.flash(request, onChunk)
        }
        checkNotFlashing()
        nativeEngine.flashRefusal(request.copy(port = portSpec))?.let {
            return@withContext Pm3Result(-1, "", it)
        }
        linkLock.withLock {
            closeLocked()
            isFlashing = true
            try {
                nativeEngine.flash(request.copy(port = portSpec), onChunk)
            } finally {
                isFlashing = false
            }
        }
    }

    /**
     * Non-blocking abort safe to call from the Android Main Thread: asks the running
     * command to stop and tears down the transport bridge so blocked I/O unblocks.
     */
    fun abortBridgeNonBlocking() {
        if (isFlashing) return
        aborts.incrementAndGet()
        // meant for the reader being left, they must not run after it
        runCatching { engine.dropQueued() }
        dropLink()
    }

    private fun dropLink() {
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
        abortBridgeNonBlocking()
        // A connect in flight holds the lock. The abort above asked it to stop, but one waiting
        // for a reader takes no notice, and one that had not reached the client yet starts
        // after it. So look again until the lock is free.
        while (!linkLock.tryLock(STOP_GRACE_MS, TimeUnit.MILLISECONDS)) {
            if (isFlashing) return
            runCatching { engine.killRunningCommand() }
        }
        try {
            closeLocked()
        } finally {
            linkLock.unlock()
        }
    }

    // linkLock is held
    private fun closeLocked() {
        // the bridge goes first so a command waiting on the link can return
        dropLink()
        val currentEngine = engine
        runCatching { currentEngine.close() }
        activeTransport = TransportKind.OFFLINE
        usingDemo = false
    }

    private companion object {
        const val STOP_GRACE_MS = 3_000L
    }
}
