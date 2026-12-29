package dev.proxmark.pocket

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import androidx.compose.runtime.saveable.listSaver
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
import dev.proxmark.pocket.firmware.newStagingDirectory
import dev.proxmark.pocket.firmware.pinned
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
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FirmwareScreen(model: PocketModel, shareFile: (File) -> Unit, back: () -> Unit) {
    // Home shows nothing of a flash, so the page stays until the writing is over
    val writing = model.controller.flashing && !model.controller.firmware.oneShot
    BackHandler { if (!writing) back() }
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
    var askOtherReader by rememberSaveable { mutableStateOf(false) }

    // after a flash, reboot or backup the reader is gone for a while: what it said stays in
    // force, so the chosen platform and its warnings do not change behind the user's back
    val live = controller.readerTraits
    var held by rememberSaveable(stateSaver = TraitsSaver) { mutableStateOf<ReaderTraits?>(null) }
    LaunchedEffect(live) { if (live.connected) held = live }
    val traits = if (live.connected) live else held ?: live
    val recalled = !live.connected && held != null
    val suggested = PlatformAdvisor.suggest(traits, bundle?.manifest?.platforms.orEmpty(), icopyx, remembered)
    val certain = PlatformAdvisor.isCertain(traits, suggested, remembered)
    val platform = bundle?.manifest?.platform(chosenPlatform ?: suggested.takeIf { certain })
    val icopyxBundled = remember { ClientVariant.icopyxBundled(app) }

    val choices = targetChoices(model)
    val choice = choices.firstOrNull { it.key == targetKey } ?: choices.first()
    fun target(): FirmwareTarget =
        choice.target ?: FirmwareTarget.Tcp(tcpHost.trim(), tcpPort.trim().toIntOrNull() ?: 0)
    // see [pinned]: how a job finds this reader again once it has left
    fun kept(way: FirmwareTarget): FirmwareTarget {
        val link = controller.attemptedConnection?.takeIf { it.kind == model.transport && model.hardwareConnected }
        return pinned(
            way, traits.isPm5, model.activeUsbDevice != null, model.transport,
            link?.address, link?.label.orEmpty(), link?.port ?: FlashJob.DEFAULT_TCP_PORT
        )
    }
    /** Which reader and address a job would reach, for its confirmation. */
    fun describe(way: FirmwareTarget, attempt: Any? = null): String = when {
        way == FirmwareTarget.Current && !model.hardwareConnected ->
            controller.wirelessCurrentReader(attempt) ?: "the one on USB"
        else -> choices.firstOrNull { it.target == way }?.let { "${it.label} (${it.detail})" }
            ?: when (way) {
                is FirmwareTarget.Tcp -> "${way.host}:${way.port}"
                is FirmwareTarget.Bluetooth -> "Bluetooth: ${way.peer.name} (${way.peer.address})"
                is FirmwareTarget.Ble -> "Bluetooth LE: ${way.name} (${way.address})"
                else -> "the same connection as before"
            }
    }
    // the way the last reboot or backup took, which "Try again" and "Flash firmware" keep
    // kept with the job's status, so it outlives leaving the screen and a rotation
    val oneShotWay = controller.firmware.way.takeIf { controller.firmware.operation != null }
    val modelPort = model.tcpPort.toIntOrNull() ?: FlashJob.DEFAULT_TCP_PORT
    val wireless = FirmwareTargets.isWireless(choice, model.activeUsbDevice != null, model.transport)

    fun plan(source: FlashSource) = FirmwarePlanner.plan(
        FlashJob(source, FlashOptions(unlock, force, skipFpga, skipBwm), target(), model.tcpHost, modelPort),
        bundle, traits, wireless, icopyxBundled, controller.bootromAtRisk
    )

    fun ask(plan: FlashPlan, through: String) {
        plan.blocker?.let {
            model.notDone(it)
            return
        }
        confirmation = Confirmation(
            title = plan.title,
            text = "Images: ${plan.images.joinToString(", ")}\nThrough: $through\n\n" +
                "Keep the reader connected and the app open until it finishes.",
            warnings = plan.warnings + listOfNotNull(
                "The platform was chosen for the reader that was connected before. Check this is still that one."
                    .takeIf { recalled && plan.job.platform != null }
            ),
            action = "Flash",
            reader = controller.readerKey
        ) {
            plan.job.platform?.let { remembered = it }
            controller.flashFirmware(plan.job.copy(target = kept(plan.job.target)))
        }
    }

    fun confirmFlash(source: FlashSource) = ask(
        plan(source),
        if (choice.target == FirmwareTarget.Current && !model.hardwareConnected) {
            controller.wirelessCurrentReader(source) ?: "${choice.label} (${choice.detail})"
        } else describe(target())
    )

    fun isWireless(way: FirmwareTarget) = when (way) {
        FirmwareTarget.Current -> FirmwareTargets.currentIsWireless(model.activeUsbDevice != null, model.transport)
        is FirmwareTarget.Usb -> false
        else -> true
    }

    // a job the last run's outcome proposes keeps that run's images and way to the reader
    fun confirmAgain(job: FlashJob) {
        val way = job.target
        val through = if (way == FirmwareTarget.Current) {
            controller.wirelessCurrentReader(job.source)
                ?: choices.firstOrNull { it.target == way }?.let { "${it.label} (${it.detail})" }.orEmpty()
        } else {
            describe(way)
        }
        ask(FirmwarePlanner.plan(job, bundle, traits, isWireless(way), icopyxBundled, controller.bootromAtRisk), through)
    }

    // "the reader in use" may still be the wireless one that just refused, so a plugged one is named
    fun overUsb(job: FlashJob): FlashJob? {
        if (model.demo || model.activeUsbDevice != null || job.target is FirmwareTarget.Usb) return job
        val plugged = model.usbDevices.filter { it.adapter == null }
        val reader = plugged.singleOrNull() ?: plugged.singleOrNull { it.isKnownProxmark }
        return reader?.let { job.copy(target = FirmwareTarget.Usb(it.device)) }
    }

    // a reset starts the bootrom, so nothing that ends in one runs while it is half written
    fun refusedForBootrom(): Boolean {
        if (controller.bootromAtRisk) model.notDone(FirmwarePlanner.BOOTROM_UNFINISHED_BLOCKER)
        return controller.bootromAtRisk
    }

    fun askReboot(way: FirmwareTarget = target()) {
        if (refusedForBootrom()) return
        confirmation = Confirmation(
            title = "Reboot to bootloader?",
            text = "Reader: ${describe(way, Pm3OneShot.RebootToBootloader)}\n\n" +
                "The reader stops working until it is flashed, replugged or its button is pressed.",
            // the way this job takes, which need not be how the app is connected now
            warnings = if (isWireless(way) && !traits.isPm5) {
                listOf("Only a Proxmark5's bootloader answers over Bluetooth or its Wi-Fi module. Others need USB.")
            } else emptyList(),
            action = "Reboot",
            reader = controller.readerKey
        ) {
            val through = kept(way)
            controller.runOneShot(Pm3OneShot.RebootToBootloader, through, model.tcpHost, modelPort)
        }
    }

    fun dump(operation: Pm3OneShot.DumpMemory, way: FirmwareTarget = target()) {
        if (refusedForBootrom()) return
        val through = kept(way)
        controller.runOneShot(operation, through, model.tcpHost, modelPort)
    }

    var pickImages by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val platformView = remember { BringIntoViewRequester() }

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
            NextStep.FLASH -> platform?.let {
                fun() {
                    val source = FlashSource.Bundled(it.id, parts)
                    val way = oneShotWay
                    if (way == null || way == FirmwareTarget.Current) confirmFlash(source)
                    else confirmAgain(plan(source).job.copy(target = way))
                }
            }
            NextStep.RETRY -> last.job?.let { job -> fun() { confirmAgain(job) } }
                ?: when (val operation = last.operation) {
                    Pm3OneShot.RebootToBootloader -> fun() { askReboot(oneShotWay ?: target()) }
                    is Pm3OneShot.DumpMemory -> fun() { dump(operation, oneShotWay ?: target()) }
                    null -> null
                }
            NextStep.FORCE, NextStep.UNLOCK_BOOTLOADER, NextStep.SKIP_UPGRADES ->
                last.job?.after(step)?.let { job -> fun() { confirmAgain(job) } }
            NextStep.FLASH_FULLIMAGE -> last.job?.after(step)?.let { job -> fun() { confirmAgain(job) } }
            NextStep.FLASH_BOOTROM -> last.job?.after(step)?.let { job -> fun() { confirmAgain(overUsb(job) ?: job) } }
            NextStep.USE_USB -> last.job?.after(step)?.let { job ->
                fun() {
                    val cabled = overUsb(job)
                    if (cabled != null) confirmAgain(cabled)
                    else model.notDone("Plug the reader in by USB, then tap Use USB again.")
                }
            }
            // for bundled firmware the wrong choice is the platform, not a file
            NextStep.CHOOSE_IMAGE -> if (last.job?.platform == null) fun() { pickImages++ }
                else fun() { scope.launch { platformView.bringIntoView() } }
            // the backup has its own button, and pressing the reader's is for the user
            NextStep.SHARE_BACKUP, NextStep.PRESS_BUTTON -> null
        }
    }

    // progress, the result and the flasher's question are at the top: show them when they change
    val scroll = rememberScrollState()
    val status = controller.firmware
    val news = "${status.title}|${status.waitingForEnter}|${status.outcome?.message}"
    var seen by rememberSaveable { mutableStateOf(news) }
    LaunchedEffect(news) {
        if (news != seen) {
            seen = news
            scroll.animateScrollTo(0)
        }
    }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 8.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = back, enabled = !writing) { Symbol(R.drawable.ic_arrow_back, "Back") }
                Text("Firmware", style = typography.headlineSmall)
            }
            Column(
                Modifier
                    .weight(1f)
                    .align(Alignment.CenterHorizontally)
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .verticalScroll(scroll)
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 22.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (controller.bootromAtRisk && !model.busy) {
                    Warning(
                        "The last bootrom write did not finish. Do not unplug the reader or press its button: " +
                            "flash the bootrom again first."
                    )
                    Button(
                        onClick = {
                            unlock = true
                            parts = FlashParts.BOOTROM
                            val board = platform
                            if (board != null) confirmFlash(FlashSource.Bundled(board.id, FlashParts.BOOTROM))
                            else scope.launch { platformView.bringIntoView() }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Repair start-up code") }
                    if (platform == null) Note(
                        if (bundle != null) "Choose your board below first."
                        else "Then choose your own bootrom.elf below."
                    )
                    TextButton(onClick = { askOtherReader = true }) { Text("This is another reader") }
                }
                JobSection(model, shareFile, ::action) { step ->
                    if (step == NextStep.CHOOSE_IMAGE && controller.firmware.job?.platform != null) "Check the platform"
                    else step.label
                }
                ReaderSection(model, live, bundle?.manifest?.version)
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
                    Check(unlock, { unlock = it }, "Allow replacing the start-up code",
                        "Leave off for a normal update.\nUnlock bootloader · --unlock-bootloader")
                    if (unlock) {
                        Warning("The bootrom can be overwritten. If that fails or the image is wrong, only a JTAG programmer can restore the reader.")
                    }
                    Check(force, { force = it }, "Flash even if the versions differ", "For firmware not made for this version of the app.\nForce · --force")
                    if (platform?.isPm5 == true || traits.isPm5) {
                        Check(skipFpga, { skipFpga = it }, "Skip FPGA", "Leave the Proxmark5's radio chip (FPGA) as it is after flashing")
                        Check(skipBwm, { skipBwm = it }, "Skip BWM", "Leave the Proxmark5's wireless module (BWM) as it is after flashing")
                    }
                }

                val current = bundle
                if (bundleLoaded && current == null) {
                    Section("Bundled firmware", Modifier.bringIntoViewRequester(platformView)) {
                        Note("This build has no bundled firmware. Your own .elf files can still be flashed below.")
                    }
                }
                if (current != null) {
                    Section("Platform", Modifier.bringIntoViewRequester(platformView)) {
                        // while the bootrom is at risk nothing connects, so the note must not ask for it
                        PlatformChoices(current.manifest.platforms, platform?.id, suggested,
                            live.connected || controller.bootromAtRisk,
                            mark = when {
                                !certain -> "Possible: generic and Easy boards look the same to the app. " +
                                    "Check the name your seller gave it"
                                live.connected -> "Matches the connected reader"
                                recalled -> "Matches the reader connected before"
                                else -> "Flashed last"
                            }
                        ) { chosenPlatform = it }
                        if (platform == null) Note("Choose the hardware you have: the app cannot tell which one it is.")
                        platform?.let { PlatformAdvisor.warnings(it, traits).forEach { warning -> Warning(warning) } }
                    }
                    if (platform != null) {
                        val source = FlashSource.Bundled(platform.id, parts)
                        val blocker = plan(source).blocker
                        Section("Flash bundled firmware") {
                            Note("Version ${current.manifest.version}")
                            FlashPartChoices(parts) { parts = it }
                            blocker?.let { Warning(it) }
                            Button(
                                onClick = { confirmFlash(source) },
                                enabled = !model.busy && blocker == null,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Symbol(R.drawable.ic_flash, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Flash ${parts.plainTitle.lowercase()}")
                            }
                        }
                        StandaloneSection(current, platform, !model.busy) { mode ->
                            confirmFlash(FlashSource.Standalone(platform.id, mode))
                        }
                    } else {
                        // so that the next step is in sight under a long list of boards
                        Section("Flash bundled firmware") {
                            Button(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth()) {
                                Text("Choose your hardware above first")
                            }
                        }
                    }
                }

                val keep = (controller.firmware.job?.source as? FlashSource.Files)?.images?.map { it.file }.orEmpty()
                OwnImagesSection(app, !model.busy, pickImages, keep) { images -> confirmFlash(FlashSource.Files(images)) }
                ToolsSection(
                    app = app,
                    traits = traits,
                    enabled = !model.busy,
                    onReboot = { askReboot() },
                    onDump = { dump(it) }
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

    if (askOtherReader) {
        AlertDialog(
            onDismissRequest = { askOtherReader = false },
            title = { Text("A different reader?") },
            text = {
                Text(
                    "Only say yes if this is not the reader whose start-up code was being written. " +
                        "On that reader, anything but the repair can leave it unable to start."
                )
            },
            dismissButton = { TextButton(onClick = { askOtherReader = false }) { Text("Cancel") } },
            confirmButton = {
                TextButton(onClick = {
                    askOtherReader = false
                    controller.forgetBootromRisk()
                }) { Text("It is another reader") }
            }
        )
    }

    controller.bootromQuestion?.takeIf { !model.busy }?.let { more ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Was that the same reader?") },
            text = {
                Text(
                    "Was this the reader whose start-up code write had failed? If not, the warning stays for that one. " +
                        "To go on with this reader, tap This is another reader, which drops the warning. " +
                        more
                )
            },
            dismissButton = { TextButton(onClick = { controller.answerBootromQuestion(false) }) { Text("No, keep the warning") } },
            confirmButton = { TextButton(onClick = { controller.answerBootromQuestion(true) }) { Text("Yes, that one") } }
        )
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
                        if (pending.reader == controller.readerKey) pending.run() else model.notDone(READER_CHANGED)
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
        connected = if (!model.hardwareConnected) null else listOfNotNull(
            model.deviceName,
            model.linkLabel,
            // two wireless readers can share a name
            model.controller.attemptedConnection?.takeIf {
                it.kind == model.transport && model.activeUsbDevice == null
            }?.address
        ).joinToString(" · "),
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
private fun JobSection(
    model: PocketModel,
    shareFile: (File) -> Unit,
    action: (NextStep) -> (() -> Unit)?,
    label: (NextStep) -> String
) {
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
            val offers = it.next.mapNotNull { step -> action(step)?.let { run -> label(step) to run } }
            if (offers.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                offers.forEach { (label, run) ->
                    OutlinedButton(onClick = run, enabled = !model.busy) { Text(label) }
                }
            }
        }
        // cancelling takes a moment; the bootrom job is offered once it has stopped
        var bootromFirst by remember { mutableStateOf<(() -> Unit)?>(null) }
        LaunchedEffect(model.busy, bootromFirst) {
            if (!model.busy) bootromFirst?.let {
                bootromFirst = null
                it()
            }
        }
        if (status.waitingForEnter) {
            Warning(
                "The reader's start-up code (bootloader) is old, so the flasher asks before it writes. " +
                    "The safe way is to update the bootloader by itself first, then flash the firmware. " +
                    "Nothing has been written yet."
            )
            action(NextStep.FLASH_BOOTROM)?.let { bootrom ->
                Button(onClick = { bootromFirst = bootrom; model.cancel() }) { Text("Update the bootloader first") }
            }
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
            Text("${model.deviceName} · ${if (model.linkLabel == model.transport.shortLabel) model.transport.label else model.linkLabel}", style = typography.bodyMedium)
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
        val regular = platform.defaultStandalone?.let { "the regular one has $it" }
            ?: "the regular one has no mode built in"
        Note("A full image with the mode built in; $regular. Hold the reader's button for a second to start it.")
        var selected by rememberSaveable(platform.id) { mutableStateOf<String?>(null) }
        platform.standalone.forEach { mode ->
            val detail = listOfNotNull(mode.description.ifBlank { null }, mode.warning).joinToString("\n")
            Choice(selected == mode.name, { selected = mode.name }, mode.name, detail.ifBlank { null })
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
private fun OwnImagesSection(
    app: Context,
    enabled: Boolean,
    pick: Int,
    keep: List<File>,
    onFlash: (List<StagedImage>) -> Unit
) {
    val scope = rememberCoroutineScope()
    var staged by remember { mutableStateOf<StagedImages?>(null) }
    var noPicker by remember { mutableStateOf(false) }
    val kept by rememberUpdatedState(keep)
    val picker = rememberLauncherForActivityResult(OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            staged = withContext(Dispatchers.IO) {
                val directory = newStagingDirectory(File(app.cacheDir, "pm3-flash/picked"), kept)
                stageImages(app.contentResolver, uris, directory)
            }
        }
    }
    // [pick] counts the taps elsewhere on the screen that ask for other images
    val choose = { picker.launchOr(arrayOf("*/*")) { noPicker = true } }
    LaunchedEffect(pick) { if (pick > 0) choose() }
    Section("Your own images") {
        Note("Firmware you built or downloaded yourself: .elf files such as bootrom.elf and fullimage.elf, up to 8 MiB each.")
        OutlinedButton(
            onClick = choose,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Choose firmware files") }
        if (noPicker) Warning(NO_FILE_PICKER)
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
        // a guessed length would report part of a bigger flash as a complete backup
        var length by rememberSaveable(detected) { mutableStateOf(detected.orEmpty()) }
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
                supportingText = request.addressError?.let { error -> { Text(error) } },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = length,
                onValueChange = { length = it },
                label = { Text("Length") },
                isError = request.lengthError != null && length.isNotBlank(),
                supportingText = request.lengthError?.takeIf { length.isNotBlank() }?.let { error -> { Text(error) } },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
        }
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("File name") },
            isError = request.nameError != null,
            supportingText = request.nameError?.let { error -> { Text(error) } },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        if (detected == null && length.isBlank()) {
            Note("The flash size is not known. Connect the reader to fill it in, or type it: 256K or 512K for a Proxmark3.")
        }
        Check(raw, { raw = it }, "Raw address", "Read any address, not only flash (--dumpraw)")
        Note("Saved to ${FlashBackups.FOLDER} in your files. A backup that reaches past the end of the flash stops there.")
        Button(
            onClick = { request.operation?.let(onDump) },
            enabled = enabled && request.operation != null,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Back up") }
    }
}

// the boards most people have, and what tells them apart
private val commonBoards = linkedMapOf(
    "easy" to "The small, low-cost board sold as Proxmark3 Easy.",
    "generic" to "Other copies, and the older RDV1 to RDV3 boards.",
    "rdv4" to "Has RDV4 printed on it, without the Bluetooth add-on.",
    "rdv4-bt" to "RDV4 with the Blue Shark Bluetooth add-on fitted.",
    "pm5" to "Has Proxmark5 printed on it, without the wireless module.",
    "pm5-bwm" to "Proxmark5 with its wireless module."
)

/** The hardware to flash for: the common boards first, every other one behind "Other boards". */
@Composable
internal fun PlatformChoices(
    platforms: List<FirmwarePlatform>,
    selected: String?,
    suggested: String?,
    connected: Boolean,
    mark: String,
    onSelect: (String) -> Unit
) {
    var others by rememberSaveable { mutableStateOf(false) }
    // nothing on this page connects a reader, and plugging one in here does not either
    if (!connected) Note("To have the app pick this, go back and connect your reader first. If it will not connect, choose it here.")
    Note("The name of your board is often printed on it, or in the seller's listing.")
    val shown = commonBoards.keys.mapNotNull { id -> platforms.firstOrNull { it.id == id } }
    // the one in use or proposed is never out of sight
    val (kept, rest) = platforms.filter { it !in shown }.partition { it.id == selected || it.id == suggested }
    @Composable
    fun board(entry: FirmwarePlatform) {
        val detail = listOfNotNull(mark.takeIf { entry.id == suggested }, commonBoards[entry.id])
        Choice(selected == entry.id, { onSelect(entry.id) }, entry.name, detail.joinToString("\n").ifEmpty { null })
    }
    (kept + shown).forEach { board(it) }
    if (rest.isNotEmpty()) {
        TextButton(onClick = { others = !others }) { Text(if (others) "Hide other boards" else "Other boards") }
        if (others) rest.forEach { board(it) }
    }
}

private val FlashParts.plainTitle: String
    get() = when (this) {
        FlashParts.FULLIMAGE -> "Normal update"
        FlashParts.BOOTROM -> "Start-up code only"
        FlashParts.ALL -> "Start-up code and normal update"
    }

/** What to write, in plain words; the client's own names are the small print. */
@Composable
internal fun FlashPartChoices(selected: FlashParts, onSelect: (FlashParts) -> Unit) {
    FlashParts.entries.forEach { entry ->
        val what = when (entry) {
            FlashParts.FULLIMAGE -> "What you want almost every time."
            FlashParts.BOOTROM -> "Rarely needed. Also tick \"Allow replacing the start-up code\"."
            FlashParts.ALL -> "For a very old reader. Also tick \"Allow replacing the start-up code\"."
        }
        Choice(selected == entry, { onSelect(entry) }, entry.plainTitle, "$what\n${entry.title} · ${entry.script}")
    }
}

@Composable
private fun Section(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier.fillMaxWidth(),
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

private val TraitsSaver = listSaver<ReaderTraits?, Any>(
    save = { traits ->
        if (traits == null) emptyList() else listOf(
            traits.isPm5, traits.isRdv4, traits.hasBwm, traits.hasBtAddon, traits.hasFlash, traits.hasSmartcard,
            traits.flashKb ?: -1, traits.fpga?.name.orEmpty()
        )
    },
    restore = { saved ->
        ReaderTraits(
            connected = true,
            isPm5 = saved[0] as Boolean, isRdv4 = saved[1] as Boolean, hasBwm = saved[2] as Boolean,
            hasBtAddon = saved[3] as Boolean, hasFlash = saved[4] as Boolean, hasSmartcard = saved[5] as Boolean,
            flashKb = (saved[6] as Int).takeIf { it >= 0 },
            fpga = ReaderTraits.Fpga.entries.firstOrNull { it.name == saved[7] }
        )
    }
)

@Composable
private fun Note(text: String) {
    Text(text, style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
}

@Composable
private fun Warning(text: String) {
    Text(text, style = typography.bodySmall, color = colorScheme.error)
}
