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
import dev.proxmark.pocket.firmware.FirmwarePlanner
import dev.proxmark.pocket.firmware.FirmwarePlatform
import dev.proxmark.pocket.firmware.FirmwarePreferences
import dev.proxmark.pocket.firmware.FirmwareTarget
import dev.proxmark.pocket.firmware.FirmwareTargets
import dev.proxmark.pocket.firmware.NextStep
import dev.proxmark.pocket.firmware.FlashBackups
import dev.proxmark.pocket.firmware.FlashJob
import dev.proxmark.pocket.firmware.FlashOptions
import dev.proxmark.pocket.firmware.FlashParts
import dev.proxmark.pocket.firmware.FlashPlan
import dev.proxmark.pocket.firmware.FlashSource
import dev.proxmark.pocket.firmware.PlatformAdvisor
import dev.proxmark.pocket.firmware.ReaderFirmware
import dev.proxmark.pocket.firmware.ReaderTraits
import dev.proxmark.pocket.firmware.StagedImage
import dev.proxmark.pocket.firmware.StagedImages
import dev.proxmark.pocket.firmware.TargetChoice
import dev.proxmark.pocket.firmware.UsbChoice
import dev.proxmark.pocket.firmware.stageImages
import dev.proxmark.pocket.nativebridge.ClientVariant
import dev.proxmark.pocket.nativebridge.Pm3OneShot
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.transport.TransportKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private class Confirmation(
    val title: String,
    val text: String,
    val warnings: List<String>,
    val action: String,
    /** [SessionController.readerKey] when the question was asked. */
    val reader: Any,
    val run: () -> Unit
)

/** Firmware, standalone modes, reboot and memory backup: the client's `--flash` family of modes. */
@Composable
internal fun FirmwareScreen(model: PocketModel, shareFile: (File) -> Unit, back: () -> Unit) {
    BackHandler(onBack = back)
    val app = LocalContext.current.applicationContext
    val controller = model.controller

    var bundle by remember { mutableStateOf<FirmwareBundle?>(null) }
    var bundleLoaded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        bundle = withContext(Dispatchers.IO) { FirmwareBundle.load(app) }
        bundleLoaded = true
        model.refreshUsbDevices()
    }

    var icopyx by remember { mutableStateOf(controller.iCopyX) }
    var remembered by remember { mutableStateOf(FirmwarePreferences.lastPlatform(app)) }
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

    val traits = controller.readerTraits
    val suggested = PlatformAdvisor.suggest(traits, bundle?.manifest?.platforms.orEmpty(), icopyx, remembered)
    val platform = bundle?.manifest?.platform(chosenPlatform ?: suggested)
    val icopyxBundled = remember { ClientVariant.icopyxBundled(app) }

    val choices = targetChoices(model)
    val choice = choices.firstOrNull { it.key == targetKey } ?: choices.first()
    fun target(): FirmwareTarget =
        choice.target ?: FirmwareTarget.Tcp(tcpHost.trim(), tcpPort.trim().toIntOrNull() ?: 0)
    val modelPort = model.tcpPort.toIntOrNull() ?: FlashJob.DEFAULT_TCP_PORT
    val wireless = FirmwareTargets.isWireless(choice, model.activeUsbDevice != null, model.transport)

    fun plan(source: FlashSource) = FirmwarePlanner.plan(
        FlashJob(source, FlashOptions(unlock, force, skipFpga, skipBwm), target(), model.tcpHost, modelPort),
        bundle, traits, wireless, icopyxBundled
    )

    fun ask(plan: FlashPlan, through: String) {
        plan.blocker?.let {
            model.error = it
            return
        }
        confirmation = Confirmation(
            title = plan.title,
            text = "Images: ${plan.images.joinToString(", ")}\nThrough: $through\n\n" +
                "Keep the reader connected and the app open until it finishes.",
            warnings = plan.warnings,
            action = "Flash",
            reader = controller.readerKey
        ) {
            plan.job.platform?.let { remembered = it }
            controller.flashFirmware(plan.job)
        }
    }

    fun confirmFlash(source: FlashSource) = ask(plan(source), "${choice.label} (${choice.detail})")

    // a job the last run's outcome proposes keeps that run's images and way to the reader
    fun confirmAgain(job: FlashJob) {
        val way = job.target
        val wirelessly = when (way) {
            FirmwareTarget.Current -> FirmwareTargets.currentIsWireless(model.activeUsbDevice != null, model.transport)
            is FirmwareTarget.Usb -> false
            else -> true
        }
        val through = if (way is FirmwareTarget.Tcp) "${way.host}:${way.port}"
            else choices.firstOrNull { it.target == way }?.let { "${it.label} (${it.detail})" }
                ?: "the same connection as before"
        ask(FirmwarePlanner.plan(job, bundle, traits, wirelessly, icopyxBundled), through)
    }

    // "the reader in use" may still be the wireless one that just refused, so a plugged one is named
    fun overUsb(job: FlashJob): FlashJob? {
        if (model.demo || model.activeUsbDevice != null || job.target is FirmwareTarget.Usb) return job
        val plugged = model.usbDevices.filter { it.adapter == null }
        val reader = plugged.singleOrNull() ?: plugged.singleOrNull { it.isKnownProxmark }
        return reader?.let { job.copy(target = FirmwareTarget.Usb(it.device)) }
    }

    fun askReboot() {
        confirmation = Confirmation(
            title = "Reboot to bootloader?",
            text = "The reader stops working until it is flashed, replugged or its button is pressed.",
            warnings = if (wireless && !traits.isPm5) {
                listOf("Only a Proxmark5's bootloader answers over Bluetooth or its Wi-Fi module. Others need USB.")
            } else emptyList(),
            action = "Reboot",
            reader = controller.readerKey
        ) { controller.runOneShot(Pm3OneShot.RebootToBootloader, target(), model.tcpHost, modelPort) }
    }

    fun dump(operation: Pm3OneShot.DumpMemory) =
        controller.runOneShot(operation, target(), model.tcpHost, modelPort)

    var pickImages by remember { mutableIntStateOf(0) }

    /** What tapping a proposed [step] does, or null when there is nothing to tap for it. */
    fun action(step: NextStep): (() -> Unit)? {
        val last = controller.firmware
        return when (step) {
            NextStep.CONNECT -> if (model.hardwareConnected) null else fun() {
                back()
                model.showDevices(null)
            }
            NextStep.START_STANDALONE -> if (!model.hardwareConnected) null else fun() {
                back()
                model.runTerminalCommand("hw standalone", switchToTerminal = true)
            }
            NextStep.FLASH -> platform?.let { fun() { confirmFlash(FlashSource.Bundled(it.id, parts)) } }
            NextStep.RETRY -> last.job?.let { job -> fun() { confirmAgain(job) } }
                ?: when (val operation = last.operation) {
                    Pm3OneShot.RebootToBootloader -> fun() { askReboot() }
                    is Pm3OneShot.DumpMemory -> fun() { dump(operation) }
                    null -> null
                }
            NextStep.FORCE, NextStep.UNLOCK_BOOTLOADER, NextStep.SKIP_UPGRADES ->
                last.job?.after(step)?.let { job -> fun() { confirmAgain(job) } }
            NextStep.FLASH_BOOTROM -> last.job?.after(step)?.let { job -> fun() { confirmAgain(overUsb(job) ?: job) } }
            NextStep.USE_USB -> last.job?.after(step)?.let { job ->
                fun() {
                    val cabled = overUsb(job)
                    if (cabled != null) confirmAgain(cabled)
                    else model.error = "Plug the reader in by USB, then tap Use USB again."
                }
            }
            NextStep.CHOOSE_IMAGE -> fun() { pickImages++ }
            // the backup has its own button, and pressing the reader's is for the user
            NextStep.SHARE_BACKUP, NextStep.PRESS_BUTTON -> null
        }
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
                JobSection(model, shareFile, ::action)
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
                if (choice.target == FirmwareTarget.Current) model.flashRefusal()?.let { Warning(it) }

                Section("Flasher options") {
                    Check(unlock, { unlock = it }, "Unlock bootloader", "--unlock-bootloader, needed to write the bootrom")
                    if (unlock) {
                        Warning("The bootrom can be overwritten. If that fails or the image is wrong, only a JTAG programmer can restore the reader.")
                    }
                    Check(force, { force = it }, "Force", "Flash even if the image was not built for this client")
                    if (platform?.isPm5 == true || traits.isPm5) {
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
                        platform?.let { PlatformAdvisor.warnings(it, traits).forEach { warning -> Warning(warning) } }
                    }
                    if (platform != null) {
                        val source = FlashSource.Bundled(platform.id, parts)
                        val blocker = plan(source).blocker
                        Section("Flash bundled firmware") {
                            Note("Version ${current.manifest.version}")
                            FlashParts.entries.forEach { entry ->
                                Choice(parts == entry, { parts = entry }, entry.title, entry.script)
                            }
                            blocker?.let { Warning(it) }
                            Button(
                                onClick = { confirmFlash(source) },
                                enabled = !model.busy && blocker == null,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Symbol(R.drawable.ic_flash, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Flash ${parts.title.lowercase()}")
                            }
                        }
                        StandaloneSection(current, platform, !model.busy) { mode ->
                            confirmFlash(FlashSource.Standalone(platform.id, mode))
                        }
                    }
                }

                OwnImagesSection(app, !model.busy, pickImages) { images -> confirmFlash(FlashSource.Files(images)) }
                ToolsSection(
                    app = app,
                    traits = traits,
                    enabled = !model.busy,
                    onReboot = ::askReboot,
                    onDump = ::dump
                )
                if (icopyxBundled) {
                    Section("Client") {
                        val select = { value: Boolean ->
                            if (value != icopyx) {
                                controller.setICopyX(value)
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
                        if (pending.reader == controller.readerKey) pending.run() else model.error = READER_CHANGED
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
    val paired = remember(model.busy, model.hardwareConnected) {
        if (!model.permitted()) emptyList()
        else runCatching { model.controller.radio.paired() }.getOrDefault(emptyList())
    }
    return FirmwareTargets.list(
        connected = if (model.hardwareConnected) "${model.deviceName} · ${model.transport.shortLabel}" else null,
        activeUsbId = model.activeUsbDevice?.deviceId,
        // the bootloader only answers on the Proxmark's own port, never through a serial adapter
        usb = model.usbDevices.filter { it.adapter == null }.map {
            UsbChoice(it.device.deviceId, it.name, it.vidPid, FirmwareTarget.Usb(it.device))
        },
        last = model.controller.attemptedConnection ?: model.lastConnection,
        paired = paired,
        connectedAddress = model.peer?.address
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JobSection(model: PocketModel, shareFile: (File) -> Unit, action: (NextStep) -> (() -> Unit)?) {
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
            val offers = it.next.mapNotNull { step -> action(step)?.let { run -> step.label to run } }
            if (offers.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                offers.forEach { (label, run) ->
                    OutlinedButton(onClick = run, enabled = !model.busy) { Text(label) }
                }
            }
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
            when (PlatformAdvisor.readerFirmware(traits, bundled)) {
                ReaderFirmware.BUNDLED -> Note("The reader runs the bundled firmware.")
                ReaderFirmware.OTHER -> Warning("The reader runs other firmware than this app bundles.")
                ReaderFirmware.UNKNOWN -> {}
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
        if (selected == FirmwareTargets.TYPED) {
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
private fun OwnImagesSection(app: Context, enabled: Boolean, pick: Int, onFlash: (List<StagedImage>) -> Unit) {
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
    // [pick] counts the taps elsewhere on the screen that ask for other images
    LaunchedEffect(pick) { if (pick > 0) picker.launch(arrayOf("*/*")) }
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
                Button(onClick = { onFlash(images.images) }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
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
    onDump: (Pm3OneShot.DumpMemory) -> Unit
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
        var name by rememberSaveable { mutableStateOf(FlashBackups.defaultName()) }
        val workspace = remember { Pm3Resources.pm3Dir(app) }
        val request = FlashBackups.request(workspace, name, address, length, raw)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                label = { Text(if (raw) "Address" else "Offset") },
                isError = request.addressError != null,
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = length,
                onValueChange = { length = it },
                label = { Text("Length") },
                isError = request.lengthError != null,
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
            onClick = { request.operation?.let(onDump) },
            enabled = enabled && request.operation != null,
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
