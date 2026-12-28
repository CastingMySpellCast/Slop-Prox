package dev.proxmark.pocket

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.firmware.FirmwareBundle
import dev.proxmark.pocket.firmware.FirmwareImage
import dev.proxmark.pocket.firmware.FirmwarePlatform
import dev.proxmark.pocket.firmware.FirmwareTarget
import dev.proxmark.pocket.firmware.FlashBackups
import dev.proxmark.pocket.firmware.PlatformAdvisor
import dev.proxmark.pocket.firmware.ReaderTraits
import dev.proxmark.pocket.firmware.StagedImages
import dev.proxmark.pocket.firmware.parseByteCount
import dev.proxmark.pocket.firmware.stageImages
import dev.proxmark.pocket.nativebridge.ClientVariant
import dev.proxmark.pocket.nativebridge.Pm3FlashRequest
import dev.proxmark.pocket.nativebridge.Pm3OneShot
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.transport.TransportKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val PLATFORM_PREFERENCE = "firmware_platform"
private const val DEFAULT_PORT = 18888
private val likelyReaderName = Regex("pm3|pm5|proxmark|rdv|bwm|blue ?shark", RegexOption.IGNORE_CASE)

private enum class FlashParts(val label: String, val detail: String, val images: List<FirmwareImage>) {
    FULLIMAGE("Full image", "pm3-flash-fullimage", listOf(FirmwareImage.FULLIMAGE)),
    BOOTROM("Bootrom", "pm3-flash-bootrom", listOf(FirmwareImage.BOOTROM)),
    ALL("Bootrom and full image", "pm3-flash-all", listOf(FirmwareImage.BOOTROM, FirmwareImage.FULLIMAGE))
}

private data class TargetChoice(
    val key: String,
    val label: String,
    val detail: String,
    /** Null for the host and port typed below. */
    val target: FirmwareTarget?,
    /** Bluetooth or the network, which the client only flashes a Proxmark5 over. */
    val wireless: Boolean = false
)

private class Confirmation(
    val title: String,
    val text: String,
    val warnings: List<String>,
    val action: String,
    val run: () -> Unit
)

/** Firmware, standalone modes, reboot and memory backup: the client's `--flash` family of modes. */
@Composable
internal fun FirmwareScreen(model: PocketModel, shareFile: (File) -> Unit, back: () -> Unit) {
    BackHandler(onBack = back)
    val app = LocalContext.current.applicationContext
    val controller = model.controller
    val prefs = remember { app.getSharedPreferences("pocket", Context.MODE_PRIVATE) }

    var bundle by remember { mutableStateOf<FirmwareBundle?>(null) }
    var bundleLoaded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        bundle = withContext(Dispatchers.IO) { FirmwareBundle.load(app) }
        bundleLoaded = true
        model.refreshUsbDevices()
    }

    var icopyx by remember { mutableStateOf(ClientVariant.isIcopyx(app)) }
    var remembered by remember { mutableStateOf(prefs.getString(PLATFORM_PREFERENCE, null)) }
    var chosenPlatform by rememberSaveable { mutableStateOf<String?>(null) }
    var parts by rememberSaveable { mutableStateOf(FlashParts.FULLIMAGE) }
    var unlock by rememberSaveable { mutableStateOf(false) }
    var force by rememberSaveable { mutableStateOf(false) }
    var skipFpga by rememberSaveable { mutableStateOf(false) }
    var skipBwm by rememberSaveable { mutableStateOf(false) }
    var targetKey by rememberSaveable { mutableStateOf("current") }
    var tcpHost by rememberSaveable { mutableStateOf(model.tcpHost) }
    var tcpPort by rememberSaveable { mutableStateOf(model.tcpPort) }
    var confirmation by remember { mutableStateOf<Confirmation?>(null) }

    val traits = PlatformAdvisor.traits(
        connected = model.hardwareConnected,
        isPm5 = model.isPm5,
        capabilities = controller.readerCapabilities,
        hwVersion = controller.hwVersionText,
        bluetoothClassic = model.transport == TransportKind.BLUETOOTH_CLASSIC
    )
    val available = bundle?.manifest?.platforms?.map { it.id }.orEmpty()
    val suggested = PlatformAdvisor.suggest(traits, available, icopyx, remembered)
    val platform = bundle?.manifest?.platform(chosenPlatform ?: suggested)

    val choices = targetChoices(model)
    val choice = choices.firstOrNull { it.key == targetKey } ?: choices.first()
    fun target(): FirmwareTarget =
        choice.target ?: FirmwareTarget.Tcp(tcpHost.trim(), tcpPort.trim().toIntOrNull() ?: 0)
    val modelPort = model.tcpPort.toIntOrNull() ?: DEFAULT_PORT
    val wireless = choice.wireless || (choice.key == "current" && model.activeUsbDevice == null &&
        (model.transport == TransportKind.BLUETOOTH_CLASSIC || model.transport == TransportKind.BLE ||
            model.transport == TransportKind.WIFI_TCP))

    fun flashWarnings(platformId: String?, images: List<String>): List<String> = buildList {
        if (platformId != null) addAll(PlatformAdvisor.warnings(platformId, traits))
        if (wireless && !traits.isPm5) {
            add("Flashing over Bluetooth or the network only works on a Proxmark5 with its wireless module. Other readers stay in their bootloader until you use USB.")
        }
        if (images.any { it.contains("bootrom", ignoreCase = true) }) {
            add("Writing the bootrom: an interrupted or wrong bootrom can only be repaired with a JTAG programmer.")
        }
        if (force) add("Force skips the check that the image was built for this client.")
    }

    // the client built for the platform, whatever the selection says
    fun clientFor(platformId: String?): Boolean? = when {
        platformId == "icopyx" -> true
        platformId != null && ClientVariant.isIcopyx(app) -> false
        else -> null
    }

    fun flash(names: String, platformId: String?, images: suspend () -> List<String>) {
        val unlockNow = unlock
        val forceNow = force
        val skipFpgaNow = skipFpga
        val skipBwmNow = skipBwm
        val client = clientFor(platformId)
        if (platformId != null) {
            prefs.edit().putString(PLATFORM_PREFERENCE, platformId).apply()
            remembered = platformId
        }
        controller.flash(target(), model.tcpHost, modelPort, names) {
            Pm3FlashRequest("", images(), unlockNow, forceNow, skipFpgaNow, skipBwmNow, icopyx = client)
        }
    }

    fun confirmFlash(what: String, platformId: String?, images: List<String>, paths: suspend () -> List<String>) {
        confirmation = Confirmation(
            title = "Flash $what?",
            text = "Images: ${images.joinToString(", ")}\nThrough: ${choice.label} (${choice.detail})\n\n" +
                "Keep the reader connected and the app open until it finishes.",
            warnings = flashWarnings(platformId, images),
            action = "Flash"
        ) { flash(images.joinToString(", "), platformId, paths) }
    }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 8.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = back) { Symbol(R.drawable.ic_arrow_back, "Back") }
                Text("Firmware", style = typography.headlineSmall)
            }
            Column(
                Modifier
                    .weight(1f)
                    .align(Alignment.CenterHorizontally)
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 22.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                JobSection(model, shareFile)
                ReaderSection(model, traits, bundle?.manifest?.version)
                TargetSection(
                    choices = choices,
                    selected = choice.key,
                    onSelect = { targetKey = it },
                    tcpHost = tcpHost,
                    onTcpHost = { tcpHost = it },
                    tcpPort = tcpPort,
                    onTcpPort = { tcpPort = it }
                )

                Section("Flasher options") {
                    Check(unlock, { unlock = it }, "Unlock bootloader", "--unlock-bootloader, needed to write the bootrom")
                    if (unlock) {
                        Warning("The bootrom can be overwritten. If that fails or the image is wrong, only a JTAG programmer can restore the reader.")
                    }
                    Check(force, { force = it }, "Force", "Flash even if the image was not built for this client")
                    if (platform?.id?.startsWith("pm5") == true || traits.isPm5) {
                        Check(skipFpga, { skipFpga = it }, "Skip FPGA", "Do not update the PM5 FPGA after flashing")
                        Check(skipBwm, { skipBwm = it }, "Skip BWM", "Do not update the wireless module after flashing")
                    }
                }

                val current = bundle
                if (bundleLoaded && current == null) {
                    Section("Bundled firmware") {
                        Note("This build has no bundled firmware. Your own .elf files can still be flashed below.")
                    }
                }
                if (current != null) {
                    Section("Platform") {
                        current.manifest.platforms.forEach { entry ->
                            val mark = when (entry.id) {
                                suggested -> if (traits.connected) "Matches the connected reader" else "Flashed last"
                                else -> null
                            }
                            Choice(platform?.id == entry.id, { chosenPlatform = entry.id }, entry.name, mark)
                        }
                        if (platform == null) Note("Choose the hardware you have: the app cannot tell which one it is.")
                        platform?.let { PlatformAdvisor.warnings(it.id, traits).forEach { warning -> Warning(warning) } }
                    }
                    if (platform != null) {
                        val images = remember(current, platform.id) {
                            FirmwareImage.entries.filter { current.has(platform.id, it) }
                        }
                        val complete = parts.images.all { it in images }
                        val needsUnlock = FirmwareImage.BOOTROM in parts.images && !unlock
                        Section("Flash bundled firmware") {
                            Note("Version ${current.manifest.version}")
                            FlashParts.entries.forEach { entry ->
                                Choice(parts == entry, { parts = entry }, entry.label, entry.detail)
                            }
                            if (!complete) Warning("This build lacks an image for ${platform.name}.")
                            if (needsUnlock) Note("Turn on “Unlock bootloader” to write the bootrom.")
                            Button(
                                onClick = {
                                    val chosen = parts.images
                                    val id = platform.id
                                    confirmFlash(platform.name, id, chosen.map { it.file }) {
                                        val directory = FirmwareBundle.unpackDirectory(app)
                                        directory.deleteRecursively()
                                        chosen.map { current.extract(id, it, directory).absolutePath }
                                    }
                                },
                                enabled = !model.busy && complete && !needsUnlock,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Symbol(R.drawable.ic_flash, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Flash ${parts.label.lowercase()}")
                            }
                        }
                        StandaloneSection(current, platform, !model.busy) { mode ->
                            val id = platform.id
                            confirmFlash("$mode on ${platform.name}", id, listOf("$mode.elf")) {
                                val directory = FirmwareBundle.unpackDirectory(app)
                                directory.deleteRecursively()
                                listOf(current.extractStandalone(id, mode, directory).absolutePath)
                            }
                        }
                    }
                }

                OwnImagesSection(app, !model.busy) { files ->
                    confirmFlash("your firmware", null, files.map { it.name }) { files.map { it.absolutePath } }
                }
                ToolsSection(
                    app = app,
                    traits = traits,
                    enabled = !model.busy,
                    onReboot = {
                        confirmation = Confirmation(
                            title = "Reboot to bootloader?",
                            text = "The reader stops working until it is flashed, replugged or its button is pressed.",
                            warnings = if (wireless && !traits.isPm5) {
                                listOf("Only a Proxmark5's bootloader answers over Bluetooth or its Wi-Fi module. Others need USB.")
                            } else emptyList(),
                            action = "Reboot"
                        ) { controller.runOneShot(Pm3OneShot.RebootToBootloader, target(), model.tcpHost, modelPort) }
                    },
                    onDump = { name, address, length, raw ->
                        val file = FlashBackups.file(Pm3Resources.pm3Dir(app), name)
                        controller.runOneShot(
                            Pm3OneShot.DumpMemory(file.absolutePath, address, length, raw),
                            target(), model.tcpHost, modelPort
                        )
                    }
                )
                if (remember { ClientVariant.icopyxBundled(app) }) {
                    Section("Client") {
                        val select = { value: Boolean ->
                            if (value != icopyx) {
                                ClientVariant.setIcopyx(app, value)
                                icopyx = value
                                controller.restartClient()
                            }
                        }
                        Choice(!icopyx, { select(false) }, "Standard client", "Proxmark3 and Proxmark5", !model.busy)
                        Choice(icopyx, { select(true) }, "iCopy-X client", "Built for iCopy-X readers", !model.busy)
                        Note("Changing it restarts the client and disconnects the reader.")
                    }
                }
            }
        }
    }

    confirmation?.let { pending ->
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text(pending.title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(pending.text)
                    pending.warnings.forEach { Warning(it) }
                }
            },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text("Cancel") } },
            confirmButton = {
                TextButton(
                    enabled = !model.busy,
                    onClick = {
                        confirmation = null
                        pending.run()
                    }
                ) { Text(pending.action, color = colorScheme.error) }
            }
        )
    }
    model.error?.let { message ->
        AlertDialog(
            onDismissRequest = { model.error = null },
            title = { Text("Firmware") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { model.error = null }) { Text("Close") } }
        )
    }
}

@Composable
private fun targetChoices(model: PocketModel): List<TargetChoice> {
    val choices = mutableListOf<TargetChoice>()
    choices += if (model.hardwareConnected) {
        TargetChoice("current", "Connected reader", "${model.deviceName} · ${model.transport.shortLabel}", FirmwareTarget.Current)
    } else {
        TargetChoice("current", "Automatic", "The reader on USB, also in its bootloader", FirmwareTarget.Current)
    }
    model.usbDevices
        .filter { it.device.deviceId != model.activeUsbDevice?.deviceId }
        .forEach {
            choices += TargetChoice("usb:${it.device.deviceId}", "USB: ${it.name}", it.vidPid, FirmwareTarget.Usb(it.device))
        }
    val last = model.lastConnection.takeIf { !model.hardwareConnected }
    when (last?.kind) {
        TransportKind.BLUETOOTH_CLASSIC -> choices += TargetChoice(
            "last", "Bluetooth: ${last.label}", "Last connection",
            FirmwareTarget.Bluetooth(Peer(last.label, last.address)), wireless = true
        )
        TransportKind.BLE -> choices += TargetChoice(
            "last", "Bluetooth LE: ${last.label}", "Last connection",
            FirmwareTarget.Ble(last.address, last.label), wireless = true
        )
        TransportKind.WIFI_TCP -> choices += TargetChoice(
            "last", "Wi-Fi: ${last.address}:${last.port}", "Last connection",
            FirmwareTarget.Tcp(last.address, last.port), wireless = true
        )
        else -> {}
    }
    val paired = remember(model.busy, model.hardwareConnected) {
        if (!model.permitted()) emptyList()
        else runCatching { model.controller.radio.paired() }.getOrDefault(emptyList())
    }
    paired
        .filter { likelyReaderName.containsMatchIn(it.name) && it.address != model.peer?.address && it.address != last?.address }
        .forEach {
            choices += TargetChoice(
                "bt:${it.address}", "Bluetooth: ${it.name}", "Paired device",
                FirmwareTarget.Bluetooth(it), wireless = true
            )
        }
    choices += TargetChoice("tcp", "Wi-Fi / TCP", "Proxmark5 wireless module or a serial bridge", null, wireless = true)
    return choices
}

@Composable
private fun JobSection(model: PocketModel, shareFile: (File) -> Unit) {
    val status = model.controller.firmware
    if (status.title == null && status.outcome == null) return
    val extras = LocalPocketExtras.current
    Section(status.title ?: "Last run") {
        if (status.title != null) {
            val percent = model.controller.flashPercent
            if (percent != null && !status.oneShot) {
                LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
                Note("$percent%")
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        status.outcome?.let {
            Text(
                it.message,
                style = typography.bodyMedium,
                color = if (it.ok) colorScheme.primary else colorScheme.error,
                fontWeight = FontWeight.SemiBold
            )
            it.file?.let { file -> OutlinedButton(onClick = { shareFile(file) }) { Text("Share backup") } }
        }
        if (status.waitingForEnter) {
            Warning("The bootloader is outdated and the flasher asks before it writes. Read the log, then continue or cancel.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    model.sendTerminalEnter()
                    status.answered()
                }) { Text("Continue") }
                OutlinedButton(onClick = { model.cancel() }) { Text("Cancel") }
            }
        } else if (status.title != null && status.oneShot) {
            OutlinedButton(onClick = { model.cancel() }) { Text("Stop") }
        }
        if (status.lines.isNotEmpty()) {
            val list = rememberLazyListState()
            LaunchedEffect(status.lines.size, status.lines.lastOrNull()?.raw) {
                if (status.lines.isNotEmpty()) list.scrollToItem(status.lines.lastIndex)
            }
            Surface(
                color = extras.terminalBackground,
                contentColor = extras.terminalText,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, extras.terminalDivider),
                modifier = Modifier.fillMaxWidth().height(220.dp)
            ) {
                LazyColumn(state = list, contentPadding = PaddingValues(10.dp)) {
                    items(status.lines, key = { it.id }) {
                        Text(it.styled, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun ReaderSection(model: PocketModel, traits: ReaderTraits, bundled: String?) {
    Section("Reader") {
        if (!traits.connected) {
            Note("Not connected. A reader on USB, even one waiting in its bootloader or running other firmware, can be flashed without connecting.")
        } else {
            Text("${model.deviceName} · ${model.transport.label}", style = typography.bodyMedium)
            Note("Firmware: ${traits.osVersion ?: "not read yet"}")
            traits.bootromVersion?.let { Note("Bootrom: $it") }
        }
        if (bundled != null) {
            Note("This app bundles: $bundled")
            val os = traits.osVersion
            if (os != null) {
                if (bundled in os) Note("The reader runs the bundled firmware.")
                else Warning("The reader runs other firmware than this app bundles.")
            }
        }
    }
}

@Composable
private fun TargetSection(
    choices: List<TargetChoice>,
    selected: String,
    onSelect: (String) -> Unit,
    tcpHost: String,
    onTcpHost: (String) -> Unit,
    tcpPort: String,
    onTcpPort: (String) -> Unit
) {
    Section("Reach the reader through") {
        choices.forEach { entry ->
            val detail = if (entry.wireless) "${entry.detail} · flashing needs a Proxmark5" else entry.detail
            Choice(selected == entry.key, { onSelect(entry.key) }, entry.label, detail)
        }
        if (selected == "tcp") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = tcpHost,
                    onValueChange = onTcpHost,
                    label = { Text("Host") },
                    singleLine = true,
                    modifier = Modifier.weight(2f)
                )
                OutlinedTextField(
                    value = tcpPort,
                    onValueChange = onTcpPort,
                    label = { Text("Port") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun StandaloneSection(
    bundle: FirmwareBundle,
    platform: FirmwarePlatform,
    enabled: Boolean,
    onFlash: (String) -> Unit
) {
    Section("Standalone modes") {
        if (platform.standalone.isEmpty()) {
            val others = bundle.manifest.platforms.filter { it.standalone.isNotEmpty() }.joinToString { it.name }
            Note(
                if (others.isEmpty()) "This build has no standalone images."
                else "No standalone images for ${platform.name}. There are some for: $others."
            )
            return@Section
        }
        Note("A full image with the mode built in; the regular one has LF_SAMYRUN. Hold the reader's button for a second to start it.")
        var selected by rememberSaveable(platform.id) { mutableStateOf<String?>(null) }
        platform.standalone.forEach { mode ->
            Choice(selected == mode.name, { selected = mode.name }, mode.name, mode.description.ifBlank { null })
        }
        val mode = selected
        Button(
            onClick = { mode?.let(onFlash) },
            enabled = enabled && mode != null,
            modifier = Modifier.fillMaxWidth()
        ) { Text(if (mode == null) "Choose a mode" else "Flash $mode") }
    }
}

@Composable
private fun OwnImagesSection(app: Context, enabled: Boolean, onFlash: (List<File>) -> Unit) {
    val scope = rememberCoroutineScope()
    var staged by remember { mutableStateOf<StagedImages?>(null) }
    var round by rememberSaveable { mutableStateOf(0) }
    val picker = rememberLauncherForActivityResult(OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@rememberLauncherForActivityResult
        round++
        scope.launch {
            staged = withContext(Dispatchers.IO) {
                val directory = File(app.cacheDir, "pm3-flash/screen-$round")
                directory.deleteRecursively()
                stageImages(app.contentResolver, uris, directory)
            }
        }
    }
    Section("Your own images") {
        Note("bootrom.elf and fullimage.elf of any build. Up to 8 MiB each.")
        OutlinedButton(
            onClick = { picker.launch(arrayOf("*/*")) },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Choose .elf files") }
        staged?.let { images ->
            images.error?.let { Warning(it) }
            if (images.error == null && images.files.isNotEmpty()) {
                images.files.forEach { Note(it.name) }
                Button(onClick = { onFlash(images.files) }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                    Text(if (images.files.size == 1) "Flash this file" else "Flash ${images.files.size} files")
                }
            }
        }
    }
}

@Composable
private fun ToolsSection(
    app: Context,
    traits: ReaderTraits,
    enabled: Boolean,
    onReboot: () -> Unit,
    onDump: (name: String, address: Long, length: Long, raw: Boolean) -> Unit
) {
    Section("Bootloader and memory") {
        OutlinedButton(onClick = onReboot, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text("Reboot to bootloader")
        }
        HorizontalDivider()
        Text("Back up flash memory", style = typography.titleSmall)
        val detected = traits.flashKb?.let { "${it}K" }
        var address by rememberSaveable { mutableStateOf("0") }
        var length by rememberSaveable(detected) { mutableStateOf(detected ?: "512K") }
        var raw by rememberSaveable { mutableStateOf(false) }
        var name by rememberSaveable {
            mutableStateOf("flash-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.bin")
        }
        val start = parseByteCount(address)?.takeIf { it <= 0xFFFF_FFFFL }
        val size = parseByteCount(length)?.takeIf { it in 1..Pm3OneShot.DumpMemory.MAX_LENGTH }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                label = { Text(if (raw) "Address" else "Offset") },
                isError = start == null,
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = length,
                onValueChange = { length = it },
                label = { Text("Length") },
                isError = size == null,
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
        }
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("File name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Check(raw, { raw = it }, "Raw address", "Read any address, not only flash (--dumpraw)")
        Note("Saved to ${FlashBackups.FOLDER} in your files. Reads past the end of the flash are zeros.")
        Button(
            onClick = { if (start != null && size != null) onDump(name, start, size, raw) },
            enabled = enabled && start != null && size != null && name.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) { Text("Back up") }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colorScheme.surfaceContainerLowest
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun Choice(selected: Boolean, onSelect: () -> Unit, title: String, detail: String? = null, enabled: Boolean = true) {
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(10.dp))
        Column {
            Text(title, style = typography.bodyMedium)
            if (detail != null) Text(detail, style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Check(checked: Boolean, onChange: (Boolean) -> Unit, title: String, detail: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Spacer(Modifier.width(10.dp))
        Column {
            Text(title, style = typography.bodyMedium)
            Text(detail, style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
}

@Composable
private fun Warning(text: String) {
    Text(text, style = typography.bodySmall, color = colorScheme.error)
}
