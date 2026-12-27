package dev.proxmark.pocket

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.core.content.ContextCompat
import dev.proxmark.pocket.transport.UsbReaderDevice
import dev.proxmark.pocket.transport.UsbSerialFinder
import java.io.File

class MainActivity : ComponentActivity() {
    private val model: PocketModel by viewModels()
    private var pendingUsbReader: UsbReaderDevice? = null
    private var pendingFlashUnlock = false
    private var pendingFlashForce = false

    private val nearby = registerForActivityResult(RequestPermission()) { model.showDevices(PickerTab.CLASSIC) }

    private val blePermissions = registerForActivityResult(RequestMultiplePermissions()) {
        if (model.bleScanPermitted()) {
            model.startBleScanning()
        }
    }

    private val importDocument = registerForActivityResult(OpenDocument()) { uri ->
        if (uri != null) {
            val name = resolveFileName(uri) ?: "imported.bin"
            val bytes = runCatching { contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            if (bytes != null) {
                model.importWorkspaceFile(name, bytes)
            }
        }
    }

    private val pickFirmwareDocuments = registerForActivityResult(OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        val stagedDir = File(cacheDir, "pm3-flash").apply { mkdirs() }
        val paths = mutableListOf<String>()
        for (uri in uris) {
            val name = resolveFileName(uri) ?: "firmware.elf"
            val out = File(stagedDir, name)
            val copied = runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    out.outputStream().use { input.copyTo(it) }
                }
                true
            }.getOrDefault(false)
            if (copied) paths.add(out.absolutePath)
        }
        if (paths.isNotEmpty()) {
            model.flashFirmware(paths, pendingFlashUnlock, pendingFlashForce)
        }
    }

    private val hardwareReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> model.refresh()
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val peer = model.peer ?: return
                    @Suppress("DEPRECATION")
                    val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    if (device?.address == peer.address) model.lostConnection()
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    model.refreshUsbDevices()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    @Suppress("DEPRECATION")
                    val detached = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    model.refreshUsbDevices()
                    if (detached != null && model.activeUsbDevice?.deviceId == detached.deviceId) {
                        model.lostConnection()
                    }
                }
                UsbSerialFinder.ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val target = pendingUsbReader
                    pendingUsbReader = null
                    if (granted && target != null) {
                        model.connectUsb(target)
                    } else if (!granted && target != null) {
                        model.error = "USB permission was denied for ${target.name}."
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ContextCompat.registerReceiver(this, hardwareReceiver, IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(UsbSerialFinder.ACTION_USB_PERMISSION)
        }, ContextCompat.RECEIVER_EXPORTED)

        setContent {
            val dark = when (model.theme) {
                Theme.System -> isSystemInDarkTheme()
                Theme.Light -> false
                Theme.Dark -> true
            }
            LaunchedEffect(dark) {
                val bar = if (dark) SystemBarStyle.dark(0) else SystemBarStyle.light(0, 0x22000000)
                enableEdgeToEdge(bar, bar)
            }
            PocketTheme(dark) {
                PocketApp(
                    model = model,
                    connect = {
                        if (Build.VERSION.SDK_INT >= 31 && !model.permitted()) {
                            nearby.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        } else model.showDevices(PickerTab.CLASSIC)
                    },
                    connectTab = { tab ->
                        if (tab == PickerTab.CLASSIC && Build.VERSION.SDK_INT >= 31 && !model.permitted()) {
                            nearby.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        } else {
                            model.showDevices(tab)
                        }
                    },
                    bluetooth = { settings(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
                    permissions = {
                        settings(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:$packageName")
                            )
                        )
                    },
                    requestBleScanPermission = {
                        if (Build.VERSION.SDK_INT >= 31) {
                            blePermissions.launch(
                                arrayOf(
                                    Manifest.permission.BLUETOOTH_SCAN,
                                    Manifest.permission.BLUETOOTH_CONNECT
                                )
                            )
                        } else {
                            blePermissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION))
                        }
                    },
                    connectUsb = { reader -> requestAndConnectUsb(reader) },
                    pickImportFile = { importDocument.launch(arrayOf("*/*")) },
                    pickFirmwareFiles = { unlock, force ->
                        pendingFlashUnlock = unlock
                        pendingFlashForce = force
                        pickFirmwareDocuments.launch(arrayOf("*/*"))
                    },
                    share = { report -> sharePlainText(report.shareText(), "Share diagnostic report") },
                    shareText = { text -> sharePlainText(text, "Share Proxmark output") }
                )
            }
        }
    }

    private fun requestAndConnectUsb(reader: UsbReaderDevice) {
        val manager = getSystemService(UsbManager::class.java)
        if (manager == null) {
            model.error = "USB Host is unavailable on this device."
            return
        }
        if (manager.hasPermission(reader.device)) {
            model.connectUsb(reader)
        } else {
            pendingUsbReader = reader
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val intent = Intent(UsbSerialFinder.ACTION_USB_PERMISSION).setPackage(packageName)
            val pi = PendingIntent.getBroadcast(this, 0, intent, flags)
            manager.requestPermission(reader.device, pi)
        }
    }

    private fun resolveFileName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/')
    }.getOrNull()

    private fun sharePlainText(text: String, chooserTitle: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, chooserTitle))
    }

    private fun settings(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    override fun onResume() {
        super.onResume()
        model.refresh()
    }

    override fun onDestroy() {
        unregisterReceiver(hardwareReceiver)
        super.onDestroy()
    }
}
