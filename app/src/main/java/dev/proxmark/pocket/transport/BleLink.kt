package dev.proxmark.pocket.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class BleDeviceInfo(
    val name: String,
    val address: String,
    val rssi: Int
)

/**
 * BLE GATT serial transport supporting Proxmark5 BWM (BLE SPP / FFF0 / FFE0)
 * and Nordic UART Service (NUS) adapters.
 */
@SuppressLint("MissingPermission")
object BleScanner {
    private val likelyBleProxmark = Regex("pm5|pm3|proxmark|bwm|rdv|rfid", RegexOption.IGNORE_CASE)

    fun scan(
        context: Context,
        onFound: (List<BleDeviceInfo>) -> Unit
    ): () -> Unit {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        val scanner = adapter?.bluetoothLeScanner ?: return {}
        val found = LinkedHashMap<String, BleDeviceInfo>()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val rawName = result.scanRecord?.deviceName ?: dev.name
                val name = rawName?.trim().orEmpty()
                if (name.isEmpty()) return
                found[dev.address] = BleDeviceInfo(name, dev.address, result.rssi)
                val sorted = found.values.sortedWith(
                    compareBy<BleDeviceInfo>(
                        { !likelyBleProxmark.containsMatchIn(it.name) },
                        { -it.rssi },
                        { it.name.lowercase() }
                    )
                )
                onFound(sorted)
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        runCatching { scanner.startScan(null, settings, callback) }
        return { runCatching { scanner.stopScan(callback) } }
    }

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
    private val pipeIn: PipedInputStream,
    private val pipeOut: PipedOutputStream,
    private val writeLock: Object,
    private val writeInFlight: AtomicBoolean,
    @Volatile private var maxChunkSize: Int
) : HardwareLink {
    override val kind: TransportKind = TransportKind.BLE
    private val closed = AtomicBoolean(false)

    override val input: InputStream = pipeIn
    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed.get()) throw IOException("BLE link closed")
            var cursor = 0
            while (cursor < len) {
                if (closed.get()) throw IOException("BLE link closed")
                val chunkLen = minOf(len - cursor, maxChunkSize.coerceIn(20, 244))
                val chunk = b.copyOfRange(off + cursor, off + cursor + chunkLen)
                writeChunk(chunk)
                cursor += chunkLen
            }
        }
    }

    private fun writeChunk(chunk: ByteArray) {
        val noResp = (txChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        synchronized(writeLock) {
            val deadline = System.currentTimeMillis() + 3000
            while (writeInFlight.get() && !closed.get()) {
                val wait = deadline - System.currentTimeMillis()
                if (wait <= 0) throw IOException("BLE write timed out")
                writeLock.wait(wait)
            }
            if (closed.get()) throw IOException("BLE link closed")
            writeInFlight.set(true)
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                val writeType = if (noResp) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
                gatt.writeCharacteristic(txChar, chunk, writeType) == 0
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
            if (!ok) {
                writeInFlight.set(false)
                throw IOException("BLE characteristic write rejected")
            }
            val ackDeadline = System.currentTimeMillis() + 3000
            while (writeInFlight.get() && !closed.get()) {
                val wait = ackDeadline - System.currentTimeMillis()
                if (wait <= 0) {
                    writeInFlight.set(false)
                    break
                }
                writeLock.wait(wait)
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(writeLock) {
            writeInFlight.set(false)
            writeLock.notifyAll()
        }
        runCatching { pipeOut.close() }
        runCatching { pipeIn.close() }
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
    }

    companion object {
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

        // Known BLE serial profiles: (Service UUID, TX Write UUID, RX Notify UUID)
        private val KNOWN_PROFILES = listOf(
            // Nordic UART Service (NUS)
            Triple(
                UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E"),
                UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E"),
                UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
            ),
            // Proxmark5 BWM / ESP32-C2 BLE SPP (0xABF0 / 0xABF1 / 0xABF2)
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
            val ready = CountDownLatch(1)
            val pipeOut = PipedOutputStream()
            val pipeIn = PipedInputStream(pipeOut, 65536)
            val writeLock = Object()
            val writeInFlight = AtomicBoolean(false)

            var selectedTx: BluetoothGattCharacteristic? = null
            var negotiatedChunk = 20
            var failure: String? = null
            var linkRef: BleLink? = null

            val callback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        if (!g.requestMtu(247)) {
                            g.discoverServices()
                        }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        failure = failure ?: "BLE disconnected (status $status)"
                        ready.countDown()
                        runCatching { pipeOut.close() }
                        synchronized(writeLock) {
                            writeInFlight.set(false)
                            writeLock.notifyAll()
                        }
                    }
                }

                override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                    if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                        negotiatedChunk = (mtu - 3).coerceIn(20, 244)
                        linkRef?.maxChunkSize = negotiatedChunk
                    }
                    g.discoverServices()
                }

                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        failure = "BLE service discovery failed ($status)"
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

                    // Fallback: find any service with both a writable and a notifiable characteristic.
                    if (tx == null || rx == null) {
                        for (svc in g.services) {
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
                    }
                    ready.countDown()
                }

                @Deprecated("Deprecated in API 33")
                override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                    @Suppress("DEPRECATION")
                    val data = characteristic.value ?: return
                    forwardRx(data)
                }

                override fun onCharacteristicChanged(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
                    forwardRx(value)
                }

                override fun onCharacteristicWrite(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    synchronized(writeLock) {
                        writeInFlight.set(false)
                        writeLock.notifyAll()
                    }
                }

                private fun forwardRx(bytes: ByteArray) {
                    if (bytes.isEmpty()) return
                    try {
                        pipeOut.write(bytes)
                        pipeOut.flush()
                    } catch (_: IOException) {
                        // Closed
                    }
                }
            }

            val gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                ?: throw IOException("Could not open BLE GATT connection.")

            val completed = ready.await(12, TimeUnit.SECONDS)
            if (!completed || failure != null || selectedTx == null) {
                runCatching { gatt.disconnect() }
                runCatching { gatt.close() }
                runCatching { pipeOut.close() }
                runCatching { pipeIn.close() }
                throw IOException(failure ?: "BLE connection timed out.")
            }

            val link = BleLink(label, gatt, selectedTx!!, pipeIn, pipeOut, writeLock, writeInFlight, negotiatedChunk)
            linkRef = link
            return link
        }
    }
}
