package dev.proxmark.pocket.passport

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.proxmark.pocket.PocketModel
import dev.proxmark.pocket.LocalPocketExtras
import dev.proxmark.pocket.R
import dev.proxmark.pocket.Symbol
import dev.proxmark.pocket.startChooser
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.Pm3Runtime
import java.io.File

/** The passport viewer: what tools/ePassport does on the desktop. */
@Composable
fun PassportScreen(model: PocketModel, onClose: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val controller = viewModel<PassportController>(factory = viewModelFactory {
        initializer {
            PassportController(Pm3Runtime(context), File(context.cacheDir, "passport"), object : PassportReaderLink {
                override fun unavailable(): String? = when {
                    !model.hardwareConnected -> "Connect a Proxmark3 to read a passport."
                    model.busy -> "Another command is running on the reader."
                    else -> null
                }

                override suspend fun execute(command: String, onChunk: (String) -> Unit): Pm3Result =
                    model.session.execute(command, onChunk)

                override fun cancel() = model.session.cancel()
            })
        }
    })
    PassportContent(controller, onClose)
}

private val ON_SHARE = { context: Context, file: File ->
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startChooser(send, "Share ${file.name}")
    }
}

@Composable
internal fun PassportContent(controller: PassportController, onClose: () -> Unit) {
    var deleting by remember { mutableStateOf<File?>(null) }
    val record = controller.record
    LaunchedEffect(Unit) { controller.refresh() }
    val back = {
        when {
            controller.reading -> controller.cancel()
            record != null -> controller.close()
            else -> onClose()
        }
    }
    BackHandler { back() }

    Surface(Modifier.fillMaxSize(), color = colorScheme.background) {
        Column(Modifier.statusBarsPadding().navigationBarsPadding().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 560.dp).fillMaxSize()) {
                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = back) { Symbol(R.drawable.ic_arrow_back, "Back") }
                    Text("Passport", Modifier.weight(1f), fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
                    if (record != null) {
                        IconButton(onClick = { deleting = record.directory }) { Symbol(R.drawable.ic_delete_outline, "Delete dump") }
                    }
                }
                controller.working?.let { working ->
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(working, Modifier.weight(1f).padding(top = 6.dp), style = typography.bodySmall)
                            if (controller.reading) TextButton(onClick = controller::cancel) { Text("Cancel") }
                        }
                    }
                }
                controller.error?.let { ErrorCard(it) { controller.error = null } }
                if (record == null) Entry(controller) { deleting = it } else Document(controller, record)
            }
        }
    }

    deleting?.let { dir ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete this dump?") },
            text = { Text("A dump holds the holder's photo, name and MRZ. Deleting removes its files from the workspace for good.") },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Keep") } },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    controller.delete(dir)
                }) { Text("Delete", color = colorScheme.error) }
            }
        )
    }
}

@Composable
private fun ErrorCard(error: ReadError, dismiss: () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(16.dp), color = colorScheme.errorContainer
    ) {
        Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(error.title, Modifier.weight(1f), style = typography.titleSmall, color = colorScheme.onErrorContainer)
                IconButton(onClick = dismiss) { Symbol(R.drawable.ic_close, "Dismiss") }
            }
            Text(error.remedy, Modifier.padding(end = 8.dp), style = typography.bodySmall, color = colorScheme.onErrorContainer)
        }
    }
}

@Composable
private fun Entry(controller: PassportController, delete: (File) -> Unit) {
    val context = LocalContext.current
    val key = controller.key
    val idle = controller.working == null
    val photo = remember { File(context.cacheDir, "passport/camera/photo.jpg") }
    val scratch = remember { File(context.cacheDir, "passport") }
    fun recognise(file: File) = controller.scan { launcher -> recognisePhoto(file, scratch) { tesseract(launcher, it) } }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        if (taken) recognise(photo) else photo.delete()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                photo.parentFile?.mkdirs()
                context.contentResolver.openInputStream(uri)!!.use { input -> photo.outputStream().use { input.copyTo(it) } }
                recognise(photo)
            }.onFailure { controller.scanNote = "The picture could not be opened." }
        }
    }
    val dates = KeyboardOptions(keyboardType = KeyboardType.Number)
    val letters = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("passport_entry").padding(horizontal = 16.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            "Reads a passport or ID chip with the MRZ or CAN its holder provides. Everything stays on this phone.",
            style = typography.bodyMedium, color = colorScheme.onSurfaceVariant
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(
                onClick = {
                    photo.parentFile?.mkdirs()
                    runCatching {
                        camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", photo))
                    }.onFailure { controller.scanNote = "No camera app is available." }
                },
                enabled = idle, modifier = Modifier.weight(1f)
            ) { Text("Scan MRZ with camera") }
            OutlinedButton(onClick = { picker.launch(arrayOf("image/*")) }, enabled = idle) { Text("From a photo") }
        }
        if (controller.scanNote.isNotEmpty()) Text(controller.scanNote, style = typography.bodySmall, color = colorScheme.primary)

        OutlinedTextField(
            key.documentNumber, { controller.key = key.copy(documentNumber = PassportKey.documentInput(it)) },
            Modifier.fillMaxWidth().testTag("passport_number"), enabled = idle, singleLine = true,
            label = { Text("Document number") }, keyboardOptions = letters
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                key.dateOfBirth, { controller.key = key.copy(dateOfBirth = PassportKey.digits(it, 6)) },
                Modifier.weight(1f).testTag("passport_birth"), enabled = idle, singleLine = true,
                label = { Text("Birth YYMMDD") }, keyboardOptions = dates
            )
            OutlinedTextField(
                key.dateOfExpiry, { controller.key = key.copy(dateOfExpiry = PassportKey.digits(it, 6)) },
                Modifier.weight(1f).testTag("passport_expiry"), enabled = idle, singleLine = true,
                label = { Text("Expiry YYMMDD") }, keyboardOptions = dates
            )
        }
        OutlinedTextField(
            key.line2, { controller.key = key.copy(line2 = PassportKey.lineInput(it)) },
            Modifier.fillMaxWidth(), enabled = idle, label = { Text("or MRZ line 2 (44 characters)") },
            textStyle = typography.bodyMedium.copy(fontFamily = FontFamily.Monospace), keyboardOptions = letters
        )
        OutlinedTextField(
            key.can, { controller.key = key.copy(can = PassportKey.digits(it, 14)) },
            Modifier.fillMaxWidth(), enabled = idle, singleLine = true,
            label = { Text("or CAN (Card Access Number)") }, keyboardOptions = dates
        )
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            for (mode in AuthMode.entries) {
                FilterChip(selected = key.mode == mode, onClick = { controller.key = key.copy(mode = mode) }, label = { Text(mode.label) })
            }
        }
        val problem = key.problem()
        val unavailable = controller.unavailableReason()
        Button(
            onClick = controller::read, enabled = idle && problem == null && unavailable == null,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = RoundedCornerShape(14.dp)
        ) { Text("Read passport", fontWeight = FontWeight.SemiBold) }
        val hint = unavailable ?: problem.takeIf { key != PassportKey(mode = key.mode) }
        if (hint != null) Text(hint, style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
        if (controller.log.isNotEmpty()) LogBlock("Last read", controller.log)

        if (controller.dumps.isNotEmpty()) {
            Text("Saved reads", Modifier.padding(top = 10.dp), style = typography.titleMedium)
            for (dir in controller.dumps) {
                val name = if (dir == controller.store.userDir) "Workspace (terminal dump)" else dir.name
                Surface(
                    onClick = { controller.open(dir) }, enabled = idle,
                    shape = RoundedCornerShape(14.dp), color = colorScheme.surfaceContainerLowest
                ) {
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(name, Modifier.weight(1f), style = typography.bodyMedium)
                        IconButton(onClick = { delete(dir) }) { Symbol(R.drawable.ic_delete_outline, "Delete $name") }
                    }
                }
            }
        }
    }
}

private enum class Tab(val title: String) {
    DATA("Data page"), PERSONAL("Personal"), ISSUER("Issuer"), SECURITY("Security"), FILES("Files"), LOG("Log")
}

@Composable
private fun Document(controller: PassportController, record: PassportRecord) {
    var tab by remember(record.directory) { mutableStateOf(Tab.DATA) }
    ScrollableTabRow(tab.ordinal, edgePadding = 8.dp, containerColor = colorScheme.background) {
        for (entry in Tab.entries) {
            Tab(selected = tab == entry, onClick = { tab = entry }, text = { Text(entry.title) })
        }
    }
    key(record.directory, tab) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("passport_document")
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            when (tab) {
                Tab.DATA -> DataPage(record)
                Tab.PERSONAL -> Personal(record)
                Tab.ISSUER -> Issuer(record)
                Tab.SECURITY -> Security(record)
                Tab.FILES -> Files(record)
                Tab.LOG -> {
                    if (controller.log.isNotEmpty()) LogBlock("Read log", controller.log)
                    if (controller.report.isNotEmpty()) LogBlock("hf emrtd info", controller.report)
                    if (controller.log.isEmpty() && controller.report.isEmpty()) Text("Nothing logged.")
                }
            }
        }
    }
}

private val okColor: Color @Composable get() = LocalPocketExtras.current.success
private val warnColor: Color @Composable get() = LocalPocketExtras.current.warning

private fun picture(file: File?): Bitmap? = file?.let { runCatching { BitmapFactory.decodeFile(it.path) }.getOrNull() }

@Composable
private fun DataPage(record: PassportRecord) {
    for (warning in record.warnings) Text(warning, color = colorScheme.error, style = typography.bodySmall)
    val mrz = record.mrz
    val portrait = remember(record) { picture(record.images[2]) }
    val signature = remember(record) { picture(record.images[7]) }
    Surface(
        shape = RoundedCornerShape(18.dp), color = colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, colorScheme.outlineVariant)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row {
                Text(
                    mrz?.let { countryName(it.issuingState).uppercase() } ?: "NO MRZ",
                    Modifier.weight(1f), style = typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Text(mrz?.documentType.orEmpty(), style = typography.labelMedium, color = colorScheme.primary)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.width(112.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val frame = Modifier.fillMaxWidth().aspectRatio(35f / 45f).clip(RoundedCornerShape(8.dp))
                        .background(colorScheme.surfaceContainerHigh)
                    if (portrait != null) {
                        Image(portrait.asImageBitmap(), "Portrait", frame, contentScale = ContentScale.Fit)
                    } else {
                        Box(frame, contentAlignment = Alignment.Center) { Text("No portrait", style = typography.bodySmall) }
                    }
                    if (signature != null) {
                        Image(signature.asImageBitmap(), "Signature", Modifier.fillMaxWidth().heightIn(max = 56.dp), contentScale = ContentScale.Fit)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (mrz != null) {
                        Field("SURNAME", mrz.surname)
                        Field("GIVEN NAMES", mrz.givenNames)
                        Field("DOCUMENT No.", mrz.documentNumber.value, mrz.documentNumber.ok)
                        Field("NATIONALITY", countryName(mrz.nationality))
                        Field("DATE OF BIRTH", record.fullDateOfBirth, mrz.dateOfBirth.ok)
                    }
                }
            }
            if (mrz != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Field("TYPE", mrz.documentCode, modifier = Modifier.weight(1f))
                    Field("CODE", mrz.issuingState, modifier = Modifier.weight(1f))
                    Field("SEX", mrz.sexLabel, modifier = Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Field("PLACE OF BIRTH", record.placeOfBirth, modifier = Modifier.weight(1f))
                    val source = record.personalNumberSource
                    Field(
                        if (source == "MRZ" || source == "DG13") "PERSONAL No. (FROM $source)" else "PERSONAL No.",
                        record.personalNumber, modifier = Modifier.weight(1f)
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Field("DATE OF ISSUE", record.dateOfIssue, modifier = Modifier.weight(1f))
                    Field("DATE OF EXPIRY", mrz.expiryText, mrz.dateOfExpiry.ok, Modifier.weight(1f))
                }
                Field("AUTHORITY", record.issuingAuthority)
                if (mrz.expired()) Text("This document has expired.", color = colorScheme.error, style = typography.labelMedium)
                MrzStrip(mrz.lines)
            }
        }
    }
    if (mrz != null) {
        val failed = mrz.failedChecks
        Text(
            if (failed.isEmpty()) "All MRZ check digits are valid." else "Check digits failed: ${failed.joinToString()}.",
            color = if (failed.isEmpty()) okColor else colorScheme.error, style = typography.bodySmall
        )
    }
    val mismatches = record.sod.hashes.count { it.status == SodHash.MISMATCH }
    if (mismatches > 0) {
        Text("$mismatches data group hash mismatch, see Security.", color = colorScheme.error, style = typography.bodySmall)
    }
}

/** [check] adds the verdict of the field's check digit. */
@Composable
private fun Field(label: String, value: String, check: Boolean? = null, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, fontSize = 10.sp, lineHeight = 13.sp, color = colorScheme.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically) {
            val missing = value.isEmpty() || value == NOT_ON_CHIP
            Text(
                value.ifEmpty { "-" }, Modifier.weight(1f, fill = false), style = typography.bodyMedium,
                fontWeight = if (missing) FontWeight.Normal else FontWeight.SemiBold,
                color = if (missing) colorScheme.onSurfaceVariant else colorScheme.onSurface
            )
            if (check != null) {
                Text(
                    if (check) "  ✓" else "  ✗ check digit", fontSize = 12.sp,
                    color = if (check) okColor else colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun MrzStrip(lines: List<String>) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // a monospace character is at most 0.64 of the font size wide
        val size = with(LocalDensity.current) { (maxWidth / (lines.maxOf { it.length } * 0.64f)).toSp() }
        Column {
            for (line in lines) Text(line, fontFamily = FontFamily.Monospace, fontSize = size, lineHeight = size * 1.35f, softWrap = false)
        }
    }
}

@Composable
private fun Rows(title: String, rows: List<Pair<String, String>>, empty: String) {
    Text(title, style = typography.titleMedium)
    val shown = rows.filter { it.second.isNotEmpty() }
    if (shown.isEmpty()) Text(empty, color = colorScheme.onSurfaceVariant)
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, value) in shown) {
                Column {
                    Text(label, style = typography.labelSmall, color = colorScheme.onSurfaceVariant)
                    Text(value, style = typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun Personal(record: PassportRecord) {
    val p = record.personal
    Rows(
        "Additional personal details", listOf(
            "Full name" to p["full_name"],
            "Other names" to p["other"],
            (if (record.personalNumberSource in listOf("MRZ", "DG13")) "Personal number (${record.personalNumberSource})" else "Personal number")
                to record.personalNumber.takeIf { it != NOT_ON_CHIP }.orEmpty(),
            "Full date of birth" to if (p["full_date_of_birth"].isEmpty()) "" else record.fullDateOfBirth,
            "Place of birth" to p["place_of_birth"],
            "Address" to p["address"],
            "Telephone" to p["telephone"],
            "Profession" to p["profession"],
            "Title" to p["title"],
            "Personal summary" to p["personal_summary"],
            "Custody information" to p["custody_information"]
        ) + record.optional.map { "DG13 tag ${it.first}" to it.second },
        if (record.hasDg(11)) "EF_DG11 is present but held no readable fields." else "EF_DG11 is not present on this document."
    )
}

@Composable
private fun Issuer(record: PassportRecord) {
    val d = record.document
    Rows(
        "Additional document details", listOf(
            "Issuing authority" to d["issuing_authority"],
            "Date of issue" to Mrz.longDate(d["date_of_issue"]),
            "Endorsements / observations" to d["endorsements"],
            "Tax / exit requirements" to d["tax_exit_requirements"],
            "Other persons" to d["other"],
            "Personalization time" to d["personalization_time"],
            "Personalization device" to d["personalization_device"],
            "LDS version" to record.ldsVersion,
            "Unicode version" to record.unicodeVersion,
            "Data groups announced" to record.presentDgs.joinToString { "DG$it" }
        ),
        "Nothing about the issuer is on this chip."
    )
}

@Composable
private fun Security(record: PassportRecord) {
    val sod = record.sod
    val mismatches = sod.hashes.count { it.status == SodHash.MISMATCH }
    val checked = sod.hashes.count { it.status != SodHash.NOT_CHECKED }
    val (headline, color) = when {
        !sod.available -> sod.message to warnColor
        mismatches > 0 -> "$mismatches data group hash MISMATCH - contents do not match the signature" to colorScheme.error
        sod.hashes.isEmpty() -> "EF_SOD carries no data group hash table." to warnColor
        checked < sod.hashes.size -> "$checked of ${sod.hashes.size} data groups hash-matched" to warnColor
        else -> "All ${sod.hashes.size} data groups hash-matched" to okColor
    }
    Text(headline, style = typography.titleMedium, color = color)
    for (hash in sod.hashes) {
        Row(Modifier.fillMaxWidth()) {
            Text("DG${hash.dg}", Modifier.width(52.dp), fontWeight = FontWeight.SemiBold)
            Text(
                hash.status, Modifier.width(96.dp),
                color = when (hash.status) {
                    SodHash.MATCH -> okColor
                    SodHash.MISMATCH -> colorScheme.error
                    else -> warnColor
                }
            )
            Text(hash.expected, Modifier.weight(1f), fontFamily = FontFamily.Monospace, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    Rows(
        "Details", listOf(
            "Hash algorithm" to sod.hashAlgorithm,
            "Signature algorithm" to sod.signatureAlgorithm,
            "LDS security object version" to sod.ldsVersion,
            "Signer subject" to sod.signerSubject,
            "Signer issuer" to sod.signerIssuer,
            "Signer serial" to sod.signerSerial,
            "Certificate valid from" to sod.validFrom,
            "Certificate valid to" to sod.validTo,
            "Note" to sod.message.takeIf { sod.available }.orEmpty(),
            "PACE · EF_CardAccess" to record.pace.joinToString("\n"),
            "DG14 protocols" to record.protocols.joinToString("\n"),
            "DG15 active authentication key" to record.aaKey
        ),
        "No security information was dumped."
    )
    Text(
        "Hashes are checked against the dumped files. The signature and the signer certificate chain are NOT " +
            "validated: that needs the issuing country's CSCA certificate.",
        style = typography.bodySmall, color = colorScheme.onSurfaceVariant
    )
}

private fun hex(data: ByteArray, limit: Int = 1024): String = buildString {
    for (start in 0 until minOf(data.size, limit) step 8) {
        append("%04X  ".format(start))
        val row = data.copyOfRange(start, minOf(start + 8, data.size))
        for (i in 0 until 8) append(if (i < row.size) "%02X ".format(row[i].toInt() and 0xFF) else "   ")
        append(' ')
        for (b in row) append(if (b.toInt() in 32..126) b.toInt().toChar() else '.')
        append('\n')
    }
    if (data.size > limit) append("… ${data.size} bytes in all")
}.trimEnd()

@Composable
private fun Files(record: PassportRecord) {
    val context = LocalContext.current
    var selected by remember(record.directory) { mutableStateOf<String?>(null) }
    for (entry in record.files.filter { it.state != FileState.ABSENT }) {
        Surface(
            onClick = { selected = entry.name.takeIf { selected != it } },
            shape = RoundedCornerShape(12.dp), color = colorScheme.surfaceContainerLowest
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row {
                    Text(entry.name, Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                    Text(
                        if (entry.state == FileState.PRESENT) "${entry.file?.length() ?: 0} B" else entry.state.label,
                        style = typography.labelMedium,
                        color = if (entry.state == FileState.PRESENT) okColor else warnColor
                    )
                }
                Text(entry.note, style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
            }
        }
        val file = entry.file
        if (selected == entry.name && file != null && file.isFile) {
            val dg = entry.name.removePrefix("EF_DG").toIntOrNull()
            val image = remember(file) { picture(dg?.let { record.images[it] }) }
            if (image != null) Image(image.asImageBitmap(), entry.note, Modifier.fillMaxWidth().height(240.dp), contentScale = ContentScale.Fit)
            val dump = remember(file) { hex(file.readBytes()) }
            Box(Modifier.horizontalScroll(rememberScrollState())) {
                Text(dump, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, softWrap = false)
            }
            OutlinedButton(onClick = { ON_SHARE(context, file) }) { Text("Export ${file.name}") }
        }
    }
    Text("Dump folder: ${record.directory.name}", style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
}

@Composable
private fun LogBlock(title: String, text: String) {
    Text(title, style = typography.titleSmall)
    Surface(shape = RoundedCornerShape(12.dp), color = colorScheme.surfaceContainerHigh) {
        SelectionContainer {
            Text(
                text, Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(10.dp),
                fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, softWrap = false
            )
        }
    }
}
