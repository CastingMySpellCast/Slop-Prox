package dev.proxmark.pocket

import dev.proxmark.pocket.firmware.newStagingDirectory
import dev.proxmark.pocket.firmware.FlashSource
import dev.proxmark.pocket.tools.CardVault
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
import android.os.Parcelable
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.proxmark.pocket.firmware.stageImages
import dev.proxmark.pocket.transport.UsbReaderDevice
import dev.proxmark.pocket.transport.UsbSerialFinder
import dev.proxmark.pocket.transport.isReplayedAttach
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Safe file staging utilities guarding untrusted Android DocumentProvider DISPLAY_NAME
 * values against path traversal, null InputStreams, and unbounded memory reads.
 */
internal object FileStaging {
    const val MAX_IMPORT_BYTES = 16L * 1024L * 1024L   // 16 MiB
    const val MAX_FIRMWARE_BYTES = 8L * 1024L * 1024L  // 8 MiB per .elf image

    fun sanitizeFileName(raw: String?, fallback: String): String {
        val base = raw
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            .orEmpty()
        val cleaned = CardVault.shortened(base.replace(Regex("[^a-zA-Z0-9._-]"), "_").trimStart('.'), 128)
        return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") fallback else cleaned
    }

    /** `dir/name`, or `name-001` and so on when a file with other contents already has that name. */
    fun unusedFile(dir: File, name: String, contents: ByteArray): File {
        val stem = name.substringBeforeLast('.')
        val extension = name.removePrefix(stem)
        var n = 0
        while (true) {
            val file = File(dir, if (n == 0) name else "$stem-${n.toString().padStart(3, '0')}$extension")
            if (!file.exists() || (file.isFile && file.readBytes().contentEquals(contents))) return file
            n++
        }
    }

    fun stageStream(
        stream: InputStream?,
        targetDir: File,
        rawName: String?,
        fallbackName: String,
        maxBytes: Long
    ): File? {
        if (stream == null) return null
        targetDir.mkdirs()
        val safeName = sanitizeFileName(rawName, fallbackName)
        val canonicalDir = targetDir.canonicalFile
        val out = File(canonicalDir, safeName).canonicalFile
        if (!out.path.startsWith(canonicalDir.path + File.separator)) {
            return null
        }
        return try {
            var total = 0L
            val buf = ByteArray(16 * 1024)
            stream.use { input ->
                out.outputStream().use { output ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) {
                            throw IllegalStateException("File exceeds maximum allowed size ($maxBytes bytes)")
                        }
                        output.write(buf, 0, n)
                    }
                }
            }
            out
        } catch (_: Throwable) {
            runCatching { out.delete() }
            null
        }
    }

    fun readBoundedBytes(stream: InputStream?, maxBytes: Long): ByteArray? {
        if (stream == null) return null
        return try {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            stream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) {
                        return null
                    }
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } catch (_: Throwable) {
            null
        }
    }
}

private const val STATE_PAGES = "pages"
private const val STATE_FLASH_UNLOCK = "flash_unlock"
private const val STATE_FLASH_FORCE = "flash_force"
private const val STATE_PREVIEW = "preview"

private const val ASKED_NOTIFICATIONS = "asked_notifications"

class MainActivity : ComponentActivity() {
    private val model: PocketModel by viewModels()
    private var pendingFlashUnlock = false
    private var pendingFlashForce = false

    private var requestedNotifications = false
    // a second copy that only handed its attach on and left
    private var forwarded = false

    private companion object {
        var live = java.lang.ref.WeakReference<MainActivity>(null)
    }

    /** Whether Android would have explained the permission last asked for, before it was asked. */
    private var explaining = false
    private val scanPermission
        get() = if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_SCAN
        else Manifest.permission.ACCESS_FINE_LOCATION

    private val nearby = registerForActivityResult(RequestPermission()) { granted ->
        model.showDevices(PickerTab.CLASSIC)
        if (!granted && Build.VERSION.SDK_INT >= 31) settingsIfRefusedForGood(Manifest.permission.BLUETOOTH_CONNECT, explaining)
    }

    // Android stops asking after two refusals, and the button would then seem to do nothing. A first
    // question that was only dismissed looks the same afterwards, so a real refusal is remembered.
    internal fun settingsIfRefusedForGood(permission: String, wasExplaining: Boolean) {
        val prefs = getSharedPreferences("permissions", MODE_PRIVATE)
        if (shouldShowRequestPermissionRationale(permission)) {
            prefs.edit().putBoolean(permission, true).apply()
            return
        }
        // only when Android showed no question at all: it was already refused for good
        if (wasExplaining || !prefs.getBoolean(permission, false)) return
        settings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    private val notificationsPermission = registerForActivityResult(RequestPermission()) { /* non-blocking */ }

    private val blePermissions = registerForActivityResult(RequestMultiplePermissions()) {
        if (model.bleScanPermitted()) {
            model.startBleScanning()
        } else {
            settingsIfRefusedForGood(scanPermission, explaining)
        }
    }

    private val importDocument = registerForActivityResult(OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val imported = withContext(Dispatchers.IO) {
                val name = FileStaging.sanitizeFileName(resolveFileName(uri), "imported.bin")
                val bytes = runCatching {
                    FileStaging.readBoundedBytes(contentResolver.openInputStream(uri), FileStaging.MAX_IMPORT_BYTES)
                }.getOrNull()
                if (bytes != null) name to bytes else null
            }
            if (imported != null) {
                model.importWorkspaceFile(imported.first, imported.second)
            } else {
                model.vaultNotice = "Could not import file (unreadable or larger than 16 MiB)."
            }
        }
    }

    private val pickFirmwareDocuments: ActivityResultLauncher<Array<String>> =
        registerForActivityResult(OpenMultipleDocuments()) { uris ->
            if (uris.isNullOrEmpty()) return@registerForActivityResult
            val unlock = pendingFlashUnlock
            val force = pendingFlashForce
            lifecycleScope.launch {
                val images = withContext(Dispatchers.IO) {
                    // the last job's files stay: "Try again" flashes them
                    val source = model.controller.firmware.job?.source as? FlashSource.Files
                    val stagedDir = newStagingDirectory(
                        File(cacheDir, "pm3-flash/tools"), source?.images.orEmpty().map { it.file }
                    )
                    stageImages(contentResolver, uris, stagedDir)
                }
                // never flash part of a selection, and nothing before the user confirms
                val problem = images.error ?: model.offerFlash(images.images, unlock, force)
                if (problem != null) model.actionFailed(problem) { pickFirmware() }
            }
        }

    private fun pickFirmware() =
        pickFirmwareDocuments.launchOr(arrayOf("*/*")) { model.actionFailed(NO_FILE_PICKER) }

    /** System Bluetooth & USB attach/detach broadcasts (require RECEIVER_EXPORTED on Android 13+). */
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
                    // Do not kill an active USB firmware flash: CMD_START_FLASH intentionally resets USB into bootloader.
                    if (!model.flashing && detached != null && model.activeUsbDevice?.deviceId == detached.deviceId) {
                        model.lostConnection()
                    }
                }
            }
        }
    }

    /** App-internal USB permission callback registered RECEIVER_NOT_EXPORTED to block broadcast spoofing. */
    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != UsbSerialFinder.ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (model.flashing) {
                if (!granted) {
                    model.notDone("Bootloader USB permission was denied — firmware flash cannot continue.")
                }
                // SessionController.openBootloaderUsbLink polls UsbSerialFinder.hasPermission() and resumes.
                return
            }
            val target = model.pendingUsbReader ?: return
            // a late answer about another device, such as a bootloader prompt, leaves this one waiting
            @Suppress("DEPRECATION")
            val answered = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            if (answered != null && answered.deviceId != target.device.deviceId) return
            model.pendingUsbReader = null
            if (granted && UsbSerialFinder.hasPermission(context, target.device)) {
                model.connectUsb(target)
            } else {
                model.usbRefused(target.name)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A reader plugged in while a picker, the camera or a settings screen covers the app starts
        // another copy on top of it. Two would take each other's callbacks, so this one steps aside.
        val running = live.get()?.takeIf { it !== this && !it.isFinishing && !it.isDestroyed }
        if (running != null && intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            forwarded = true
            running.handleUsbAttachIntent(intent)
            finish()
            return
        }
        live = java.lang.ref.WeakReference(this)
        // a rotation must not ask again right after the user said no
        requestedNotifications = savedInstanceState?.getBoolean(ASKED_NOTIFICATIONS) == true
        savedInstanceState?.let { restore(it) }
        // Keep private content out of Overview while allowing intentional screenshots.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setRecentsScreenshotEnabled(false)
        }
        ContextCompat.registerReceiver(this, hardwareReceiver, IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }, ContextCompat.RECEIVER_EXPORTED)

        ContextCompat.registerReceiver(
            this,
            usbPermissionReceiver,
            IntentFilter(UsbSerialFinder.ACTION_USB_PERMISSION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        model.setUsbBootloaderPermissionHandler { dev -> requestBootloaderUsbPermission(dev) }
        model.setUsbConnectHandler { reader -> requestAndConnectUsb(reader) }
        if (!isReplayedAttach(savedInstanceState != null, intent.flags)) handleUsbAttachIntent(intent)

        val app = AppScope(
            model = model,
            connect = { model.showDevices(null) },
            connectTab = { tab -> model.showDevices(tab) },
            openBluetooth = { settings(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
            openPermissions = {
                settings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            },
            requestBluetoothPermission = {
                if (Build.VERSION.SDK_INT >= 31) {
                    explaining = shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)
                    nearby.launch(Manifest.permission.BLUETOOTH_CONNECT)
                } else {
                    model.showDevices(PickerTab.CLASSIC)
                }
            },
            requestBleScanPermission = {
                explaining = shouldShowRequestPermissionRationale(scanPermission)
                if (Build.VERSION.SDK_INT >= 31) {
                    blePermissions.launch(
                        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT))
                } else {
                    blePermissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION))
                }
            },
            connectUsb = { reader -> requestAndConnectUsb(reader) },
            pickImportFile = { importDocument.launchOr(arrayOf("*/*")) { model.vaultNotice = NO_FILE_PICKER } },
            pickFirmwareFiles = { unlock, force ->
                pendingFlashUnlock = unlock
                pendingFlashForce = force
                pickFirmware()
            },
            share = { report -> sharePlainText(report.shareText(), "Share diagnostic report") },
            shareText = { text -> sharePlainText(text, "Share Proxmark output") },
            shareFile = { file -> shareWorkspaceFile(file) }
        )

        setContent {
            val dark = resolveEffectiveDark(model.theme, model.themeStyle, isSystemInDarkTheme())
            LaunchedEffect(dark) {
                val bar = if (dark) SystemBarStyle.dark(0) else SystemBarStyle.light(0, 0x22000000)
                enableEdgeToEdge(bar, bar)
            }
            // Keep screen awake during long RF operations (hardnested, sniff) and firmware flashing.
            LaunchedEffect(model.busy, model.flashing) {
                if (model.busy || model.flashing) {
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            // Request POST_NOTIFICATIONS once on Android 13+ when a live hardware session begins
            // so the active foreground service notification with its Stop action is visible.
            LaunchedEffect(model.hardwareConnected, model.flashing) {
                if ((model.hardwareConnected || model.flashing) &&
                    !requestedNotifications &&
                    Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    requestedNotifications = true
                    notificationsPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            PocketTheme(night = dark, style = model.themeStyle) {
                PocketApp(app)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(ASKED_NOTIFICATIONS, requestedNotifications)
        outState.putStringArray(STATE_PAGES, model.openPages.map { it.name }.toTypedArray())
        outState.putBoolean(STATE_FLASH_UNLOCK, pendingFlashUnlock)
        outState.putBoolean(STATE_FLASH_FORCE, pendingFlashForce)
        model.savePreview()?.let { outState.putBundle(STATE_PREVIEW, it) }
    }

    private fun restore(state: Bundle) {
        // the file picker can outlive this activity; what was ticked before it opened still counts
        pendingFlashUnlock = state.getBoolean(STATE_FLASH_UNLOCK)
        pendingFlashForce = state.getBoolean(STATE_FLASH_FORCE)
        state.getBundle(STATE_PREVIEW)?.let(model::restorePreview)
        // Android may end the process behind a camera or file picker. Reopen the pages, so that the
        // answer finds the screen that asked. A model that outlived the activity still has its own.
        if (model.openPages.size > 1) return
        // Not the first page, which is open already: going to it again would close an open sheet.
        state.getStringArray(STATE_PAGES)?.drop(1)?.forEach { name ->
            Page.available.firstOrNull { it.name == name }?.let(model::navigate)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsbAttachIntent(intent)
    }

    private fun handleUsbAttachIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        // the activity is exported: another app can send this action with anything as the device
        @Suppress("DEPRECATION")
        val attached = runCatching { intent.getParcelableExtra<Parcelable>(UsbManager.EXTRA_DEVICE) }
            .getOrNull() as? UsbDevice ?: return
        model.refreshUsbDevices()
        val match = model.usbDevices.firstOrNull { it.device.deviceName == attached.deviceName }
            ?: UsbSerialFinder.connectedDevices(this).firstOrNull { it.device.deviceName == attached.deviceName }
            ?: return
        // docks and modems are serial devices too: only a Proxmark is taken without asking
        if (!match.isKnownProxmark && match.adapter == null) return
        // a restarting reader attaches again while it is flashed
        if (model.flashing) return
        // on the Firmware page a replugged reader is usually waiting in its bootloader, which cannot be connected
        if (model.firmwareScreen) return
        when {
            model.demo -> model.notice = Notice("Reader plugged in. Leave the demo to connect it.", "Leave demo", model::disconnect)
            model.connected -> return
            model.busy && model.listening == null -> model.notice = Notice("Reader plugged in. Connect it when this command has finished.", null) {}
            // the port and speed of a serial adapter are the user's choice, so only offer it
            match.adapter != null -> model.showDevices(PickerTab.USB)
            else -> requestAndConnectUsb(match)
        }
    }

    private fun requestAndConnectUsb(reader: UsbReaderDevice) {
        val manager = getSystemService(UsbManager::class.java)
        if (manager == null) {
            model.connectFailed("USB Host is unavailable on this device.")
            return
        }
        if (manager.hasPermission(reader.device)) {
            model.connectUsb(reader)
        } else {
            model.pendingUsbReader = reader
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val intent = Intent(UsbSerialFinder.ACTION_USB_PERMISSION).setPackage(packageName)
            val pi = PendingIntent.getBroadcast(this, 0, intent, flags)
            manager.requestPermission(reader.device, pi)
        }
    }

    private fun requestBootloaderUsbPermission(device: UsbDevice) {
        val manager = getSystemService(UsbManager::class.java) ?: return
        if (manager.hasPermission(device)) return
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val intent = Intent(UsbSerialFinder.ACTION_USB_PERMISSION).setPackage(packageName)
        val pi = PendingIntent.getBroadcast(this, 1, intent, flags)
        manager.requestPermission(device, pi)
    }

    private fun resolveFileName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/')
    }.getOrNull()

    private fun shareWorkspaceFile(file: File) {
        if (!file.isFile) {
            model.actionFailed("${file.name} is no longer there to share.")
            return
        }
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this,
                "$packageName.fileprovider",
                file
            )
            val mime = FileViewerKind.mimeType(file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startChooser(intent, "Export ${file.name}")
        } catch (t: Throwable) {
            model.actionFailed("Could not export ${file.name}: ${t.message ?: t::class.java.simpleName}") {
                shareWorkspaceFile(file)
            }
        }
    }

    private fun sharePlainText(text: String, chooserTitle: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, forTransfer(text))
        }
        startChooser(intent, chooserTitle)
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
        model.onAppForegrounded()
        model.resumePendingUsb { UsbSerialFinder.hasPermission(this, it) }
    }

    override fun onStop() {
        // a rotation stops the activity too, and a scan goes on through that
        if (!isChangingConfigurations) model.onAppBackgrounded()
        super.onStop()
    }

    override fun onDestroy() {
        if (forwarded) {
            super.onDestroy()
            return
        }
        if (live.get() === this) live.clear()
        model.setUsbBootloaderPermissionHandler(null)
        model.setUsbConnectHandler(null)
        unregisterReceiver(hardwareReceiver)
        unregisterReceiver(usbPermissionReceiver)
        super.onDestroy()
    }
}
