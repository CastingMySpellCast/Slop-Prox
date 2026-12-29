package dev.proxmark.pocket.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class BleDeviceInfo(
    val name: String,
    val address: String,
    val rssi: Int
)

/**
 * Thread-agnostic bounded byte-chunk InputStream replacing PipedInputStream/PipedOutputStream.
 *
 * Immune to Java PipedInputStream's "Write end dead" failure when Android Binder GATT threads
 * exit the thread pool, and never blocks Binder callbacks on full buffers.
 */
internal class ChunkQueueInputStream(
    capacity: Int = 2048
) : InputStream() {
    private val queue = ArrayBlockingQueue<ByteArray>(capacity)
    private val closed = AtomicBoolean(false)
    private var current: ByteArray? = null
    private var pos = 0

    /** Enqueues received bytes from any thread without blocking. Returns false on overflow or close. */
    fun enqueue(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || closed.get()) return false
        val copy = bytes.copyOf()
        if (!queue.offer(copy)) {
            // Buffer overflow: fail the link cleanly instead of silently dropping mid-frame bytes.
            close()
            return false
        }
        return true
    }

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n <= 0) -1 else single[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (true) {
            val cur = current
            if (cur != null && pos < cur.size) {
                val count = minOf(len, cur.size - pos)
                System.arraycopy(cur, pos, b, off, count)
                pos += count
                if (pos >= cur.size) {
                    current = null
                    pos = 0
                }
                return count
            }
            val next = try {
                if (closed.get()) queue.poll() else queue.take()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return -1
            }
            if (next == null || next === EOF_SENTINEL) {
                return -1
            }
            current = next
            pos = 0
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Ensure a blocked reader wakes up even if the queue was full.
        if (!queue.offer(EOF_SENTINEL)) {
            queue.poll()
            queue.offer(EOF_SENTINEL)
        }
    }

    companion object {
        private val EOF_SENTINEL = ByteArray(0)
    }
}

/**
 * Serializes BLE characteristic writes with explicit ack timeout failure so a timed-out chunk
 * throws IOException instead of silently desynchronizing the NG binary protocol stream.
 */
internal class BleWriteGate(
    private val timeoutMs: Long = 3000L
) {
    private val lock = Object()
    private val inFlight = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private var failedStatus = 0

    @Throws(IOException::class)
    fun performWrite(submit: () -> Boolean) {
        synchronized(lock) {
            val startDeadline = System.currentTimeMillis() + timeoutMs
            while (inFlight.get() && !closed.get()) {
                val wait = startDeadline - System.currentTimeMillis()
                if (wait <= 0) throw IOException("BLE write queue timed out")
                lock.wait(wait)
            }
            if (closed.get()) throw IOException("BLE link closed")
            inFlight.set(true)
            failedStatus = 0
            val accepted = try {
                submit()
            } catch (t: Throwable) {
                inFlight.set(false)
                lock.notifyAll()
                throw IOException("BLE characteristic write failed: ${t.message}", t)
            }
            if (!accepted) {
                inFlight.set(false)
                lock.notifyAll()
                throw IOException("BLE characteristic write rejected")
            }
            val ackDeadline = System.currentTimeMillis() + timeoutMs
            while (inFlight.get() && !closed.get()) {
                val wait = ackDeadline - System.currentTimeMillis()
                if (wait <= 0) {
                    inFlight.set(false)
                    lock.notifyAll()
                    throw IOException("BLE write acknowledgment timed out")
                }
                lock.wait(wait)
            }
            if (closed.get()) throw IOException("BLE link closed")
            // part of a frame is missing now, so the link cannot carry on
            if (failedStatus != 0) throw IOException("BLE write failed (GATT status $failedStatus)")
        }
    }

    /** [status] is the GATT status of the write, 0 when the peripheral took it. */
    fun onWriteComplete(status: Int = 0) {
        synchronized(lock) {
            if (inFlight.get()) failedStatus = status
            inFlight.set(false)
            lock.notifyAll()
        }
    }

    fun close() {
        closed.set(true)
        synchronized(lock) {
            inFlight.set(false)
            lock.notifyAll()
        }
    }
}

/**
 * BLE GATT serial transport supporting Proxmark5 BWM (Service 0xAE86 / Char 0xAE88, MTU 517),
 * Nordic UART Service (NUS), and generic BLE SPP (ABF0 / FFF0 / FFE0) adapters.
 */
@SuppressLint("MissingPermission")
object BleScanner {
    private val likelyBleProxmark = Regex("pm5|pm3|proxmark|bwm|rdv|rfid", RegexOption.IGNORE_CASE)

    /** [onFailed] gets a message to show when the scan cannot run. Returns the way to stop it. */
    fun scan(
        context: Context,
        onFailed: (String) -> Unit,
        onFound: (List<BleDeviceInfo>) -> Unit
    ): () -> Unit {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        val scanner = adapter?.bluetoothLeScanner ?: run {
            onFailed("Bluetooth is not ready to scan. Check that it is on, then Rescan.")
            return {}
        }
        val found = LinkedHashMap<String, BleDeviceInfo>()

        val callback = object : ScanCallback() {
            override fun onScanFailed(errorCode: Int) {
                onFailed(
                    // Android allows only a few scan starts in half a minute
                    if (errorCode == SCAN_FAILED_SCANNING_TOO_FREQUENTLY) {
                        "Android is limiting Bluetooth scans. Wait half a minute, then Rescan."
                    } else {
                        "Bluetooth could not scan (error $errorCode). Turn Bluetooth off and on, then Rescan."
                    }
                )
            }

            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val rawName = result.scanRecord?.deviceName ?: dev.name
                val name = rawName?.trim().orEmpty()
                if (name.isEmpty()) return
                found[dev.address] = BleDeviceInfo(name, dev.address, result.rssi)
                onFound(rows(found.values))
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        runCatching { scanner.startScan(null, settings, callback) }.onFailure {
            onFailed("Bluetooth could not scan. Check that it is on and Nearby devices is allowed, then Rescan.")
        }
        return { runCatching { scanner.stopScan(callback) } }
    }

    /**
     * Likely readers first, each group in the order found. Never by signal: that changes with every
     * advertisement, and a row that moves under a finger connects the app to its neighbour.
     */
    internal fun rows(found: Collection<BleDeviceInfo>): List<BleDeviceInfo> =
        found.sortedBy { !likelyBleProxmark.containsMatchIn(it.name) }

    fun connect(context: Context, address: String, label: String): BleLink {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw IOException("Bluetooth adapter unavailable.")
        val device = adapter.getRemoteDevice(address)
        return BleLink.open(context, device, label)
    }
}

@SuppressLint("MissingPermission")
class BleLink private constructor(
    override val label: String,
    private val gatt: BluetoothGatt,
    private val txChar: BluetoothGattCharacteristic,
    private val rxQueue: ChunkQueueInputStream,
    private val writeGate: BleWriteGate,
    @Volatile private var maxChunkSize: Int
) : HardwareLink {
    override val kind: TransportKind = TransportKind.BLE
    private val closed = AtomicBoolean(false)

    override val input: InputStream = rxQueue
    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed.get()) throw IOException("BLE link closed")
            var cursor = 0
            while (cursor < len) {
                if (closed.get()) throw IOException("BLE link closed")
                val chunkLen = minOf(len - cursor, maxChunkSize.coerceIn(20, MAX_CHUNK_BYTES))
                val chunk = b.copyOfRange(off + cursor, off + cursor + chunkLen)
                writeChunk(chunk)
                cursor += chunkLen
            }
        }
    }

    private fun writeChunk(chunk: ByteArray) {
        val noResp = (txChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        writeGate.performWrite {
            if (Build.VERSION.SDK_INT >= 33) {
                val writeType = if (noResp) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
                gatt.writeCharacteristic(txChar, chunk, writeType) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                txChar.writeType = if (noResp) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
                @Suppress("DEPRECATION")
                txChar.value = chunk
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(txChar)
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        writeGate.close()
        runCatching { rxQueue.close() }
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
    }

    companion object {
        internal const val PREFERRED_MTU = 517
        internal const val MAX_CHUNK_BYTES = 512
        internal const val GATT_STATUS_133 = 133
        internal const val MTU_NEGOTIATION_TIMEOUT_MS = 2500L
        internal const val GATT_133_RETRY_DELAY_MS = 300L

        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

        internal val BWM_SERVICE_UUID = UUID.fromString("0000AE86-0000-1000-8000-00805F9B34FB")
        internal val BWM_SPP_CHAR_UUID = UUID.fromString("0000AE88-0000-1000-8000-00805F9B34FB")

        // Standard Bluetooth SIG metadata services excluded from generic UART fallback discovery.
        internal val IGNORED_FALLBACK_SERVICES = setOf(
            UUID.fromString("00001800-0000-1000-8000-00805F9B34FB"), // Generic Access
            UUID.fromString("00001801-0000-1000-8000-00805F9B34FB"), // Generic Attribute
            UUID.fromString("0000180A-0000-1000-8000-00805F9B34FB"), // Device Information
            UUID.fromString("0000180F-0000-1000-8000-00805F9B34FB")  // Battery Service
        )

        // Known BLE serial profiles: (Service UUID, TX Write UUID, RX Notify UUID)
        internal val KNOWN_PROFILES = listOf(
            // Official Proxmark5 BWM BLE SPP (upstream ble_macos.m:42 + ble_posix.h:29)
            Triple(BWM_SERVICE_UUID, BWM_SPP_CHAR_UUID, BWM_SPP_CHAR_UUID),
            // Nordic UART Service (NUS)
            Triple(
                UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E"),
                UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E"),
                UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
            ),
            // ESP32-C2 generic BLE SPP (0xABF0 / 0xABF1 / 0xABF2)
            Triple(
                UUID.fromString("0000ABF0-0000-1000-8000-00805F9B34FB"),
                UUID.fromString("0000ABF1-0000-1000-8000-00805F9B34FB"),
                UUID.fromString("0000ABF2-0000-1000-8000-00805F9B34FB")
            ),
            // Common BLE SPP FFF0 (FFF2 write / FFF1 notify)
            Triple(
                UUID.fromString("0000FFF0-0000-1000-8000-00805F9B34FB"),
                UUID.fromString("0000FFF2-0000-1000-8000-00805F9B34FB"),
                UUID.fromString("0000FFF1-0000-1000-8000-00805F9B34FB")
            ),
            // HM-10 / FFE0 single-characteristic SPP
            Triple(
                UUID.fromString("0000FFE0-0000-1000-8000-00805F9B34FB"),
                UUID.fromString("0000FFE1-0000-1000-8000-00805F9B34FB"),
                UUID.fromString("0000FFE1-0000-1000-8000-00805F9B34FB")
            )
        )

        fun open(context: Context, device: BluetoothDevice, label: String): BleLink {
            var attempt = 0
            while (true) {
                when (val outcome = openOnce(context, device, label)) {
                    is OpenAttempt.Connected -> return outcome.link
                    is OpenAttempt.Failed -> {
                        if (BleHandshakePolicy.shouldRetryGattStatus(outcome.gattStatus, attempt)) {
                            attempt++
                            try {
                                Thread.sleep(GATT_133_RETRY_DELAY_MS)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                throw IOException(BleHandshakePolicy.explain(outcome.message, label))
                            }
                            continue
                        }
                        throw IOException(BleHandshakePolicy.explain(outcome.message, label))
                    }
                }
            }
        }

        private sealed interface OpenAttempt {
            data class Connected(val link: BleLink) : OpenAttempt
            data class Failed(val message: String, val gattStatus: Int?) : OpenAttempt
        }

        private fun openOnce(context: Context, device: BluetoothDevice, label: String): OpenAttempt {
            val ready = CountDownLatch(1)
            val rxQueue = ChunkQueueInputStream()
            val writeGate = BleWriteGate()

            var selectedTx: BluetoothGattCharacteristic? = null
            var negotiatedChunk = 20
            var failure: String? = null
            var failureStatus: Int? = null
            var linkRef: BleLink? = null
            var mtuGuard: MtuFallbackGuard? = null

            val callback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        val guard = MtuFallbackGuard(MTU_NEGOTIATION_TIMEOUT_MS) {
                            runCatching { g.discoverServices() }
                        }
                        mtuGuard = guard
                        if (g.requestMtu(PREFERRED_MTU)) {
                            guard.start()
                        } else {
                            guard.triggerNow()
                        }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        mtuGuard?.cancel()
                        if (failure == null) {
                            failure = "BLE disconnected (status $status)"
                            failureStatus = status
                        }
                        ready.countDown()
                        rxQueue.close()
                        writeGate.close()
                    }
                }

                override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                    if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                        negotiatedChunk = (mtu - 3).coerceIn(20, MAX_CHUNK_BYTES)
                        linkRef?.maxChunkSize = negotiatedChunk
                    }
                    val guard = mtuGuard
                    if (guard != null) {
                        guard.triggerNow()
                    } else {
                        g.discoverServices()
                    }
                }

                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    mtuGuard?.cancel()
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        failure = "BLE service discovery failed ($status)"
                        failureStatus = status
                        ready.countDown()
                        return
                    }
                    var tx: BluetoothGattCharacteristic? = null
                    var rx: BluetoothGattCharacteristic? = null

                    for ((svcUuid, txUuid, rxUuid) in KNOWN_PROFILES) {
                        val svc = g.getService(svcUuid) ?: continue
                        val t = svc.getCharacteristic(txUuid)
                        val r = svc.getCharacteristic(rxUuid)
                        if (t != null && r != null) {
                            tx = t
                            rx = r
                            break
                        }
                    }

                    // Fallback: search non-standard GATT services only (skipping GAP/GATT/DIS/BAS).
                    if (tx == null || rx == null) {
                        for (svc in g.services) {
                            if (svc.uuid in IGNORED_FALLBACK_SERVICES) continue
                            var foundTx: BluetoothGattCharacteristic? = null
                            var foundRx: BluetoothGattCharacteristic? = null
                            for (c in svc.characteristics) {
                                val props = c.properties
                                val writable = (props and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                                val notifiable = (props and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                                    BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
                                if (writable && foundTx == null) foundTx = c
                                if (notifiable && foundRx == null) foundRx = c
                            }
                            if (foundTx != null && foundRx != null) {
                                tx = foundTx
                                rx = foundRx
                                break
                            }
                        }
                    }

                    if (tx == null || rx == null) {
                        failure = "No BLE UART/SPP characteristics found on $label."
                        ready.countDown()
                        return
                    }

                    selectedTx = tx
                    g.setCharacteristicNotification(rx, true)
                    val cccd = rx.getDescriptor(CCCD)
                    if (cccd != null) {
                        val enableVal = if ((rx.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        } else {
                            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        }
                        if (Build.VERSION.SDK_INT >= 33) {
                            g.writeDescriptor(cccd, enableVal)
                        } else {
                            @Suppress("DEPRECATION")
                            cccd.value = enableVal
                            @Suppress("DEPRECATION")
                            g.writeDescriptor(cccd)
                        }
                    } else {
                        ready.countDown()
                    }
                }

                override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        failure = "Failed enabling BLE notifications ($status)"
                        failureStatus = status
                    }
                    ready.countDown()
                }

                @Deprecated("Deprecated in API 33")
                override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                    @Suppress("DEPRECATION")
                    val data = characteristic.value ?: return
                    rxQueue.enqueue(data)
                }

                override fun onCharacteristicChanged(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
                    rxQueue.enqueue(value)
                }

                override fun onCharacteristicWrite(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    writeGate.onWriteComplete(status)
                }
            }

            val gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                ?: return OpenAttempt.Failed("Could not open BLE GATT connection.", null)

            val completed = ready.await(12, TimeUnit.SECONDS)
            mtuGuard?.cancel()
            if (!completed || failure != null || selectedTx == null) {
                runCatching { gatt.disconnect() }
                runCatching { gatt.close() }
                runCatching { rxQueue.close() }
                writeGate.close()
                return OpenAttempt.Failed(failure ?: "BLE connection timed out.", failureStatus)
            }

            val link = BleLink(label, gatt, selectedTx!!, rxQueue, writeGate, negotiatedChunk)
            linkRef = link
            return OpenAttempt.Connected(link)
        }
    }
}

/**
 * Pure retry & timeout helpers for Android BLE GATT connection reliability:
 * - Retries transient Android `GATT_ERROR (133)` once automatically.
 * - Ensures `discoverServices()` runs exactly once even if a peripheral ignores `requestMtu(517)`.
 */
internal object BleHandshakePolicy {
    /** What to do about [failure], which is kept at the end for whoever has to look it up. */
    fun explain(failure: String, label: String): String =
        if ("characteristics" in failure) {
            "$label has no serial link a Proxmark uses. Choose your Proxmark in the list. ($failure)"
        } else {
            "Could not connect to $label over Bluetooth. Check that it is on and close to the phone, " +
                "and that no other phone or app is connected to it, then try again. ($failure)"
        }

    fun shouldRetryGattStatus(status: Int?, attempt: Int, maxRetries: Int = 1): Boolean =
        status == BleLink.GATT_STATUS_133 && attempt < maxRetries
}

internal class MtuFallbackGuard(
    private val timeoutMs: Long,
    private val onDiscover: () -> Unit
) {
    private val fired = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    @Volatile private var watchdog: Thread? = null

    fun start() {
        val t = Thread({
            try {
                Thread.sleep(timeoutMs)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (!cancelled.get() && fired.compareAndSet(false, true)) {
                onDiscover()
            }
        }, "ble-mtu-fallback").apply {
            isDaemon = true
            start()
        }
        watchdog = t
    }

    fun triggerNow() {
        watchdog?.interrupt()
        if (!cancelled.get() && fired.compareAndSet(false, true)) {
            onDiscover()
        }
    }

    fun cancel() {
        cancelled.set(true)
        watchdog?.interrupt()
    }
}
