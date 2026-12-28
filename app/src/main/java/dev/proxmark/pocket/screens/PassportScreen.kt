package dev.proxmark.pocket.screens

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.proxmark.pocket.PocketModel
import dev.proxmark.pocket.R
import dev.proxmark.pocket.passport.*
import dev.proxmark.pocket.ui.*
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.Pm3Runtime
import java.io.File

/**
 * The passport viewer: what tools/ePassport does on the desktop. A page body that
 * scrolls itself; the shell supplies the title and the way out.
 */
@Composable
fun PassportPage(model: PocketModel) {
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
    PassportView(controller)
}

private val ON_SHARE = { context: Context, file: File ->
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, "Share ${file.name}"))
    }
}

@Composable
internal fun PassportView(controller: PassportController) {
    var deleting by remember { mutableStateOf<File?>(null) }
    val record = controller.record
    LaunchedEffect(Unit) { controller.refresh() }
    // on the entry form with nothing running, Back belongs to the shell
    BackHandler(controller.reading || record != null) {
        if (controller.reading) controller.cancel() else controller.close()
    }

    Column(Modifier.fillMaxSize()) {
        controller.working?.let { working ->
            Body {
                Progress(working)
                if (controller.reading) TextButton(onClick = controller::cancel) { Text("Cancel") }
            }
        }
        controller.error?.let { error ->
            Body(Modifier.padding(vertical = Space.gap)) {
                Banner("${error.title}. ${error.remedy}", icon = R.drawable.ic_info)
                TextButton(onClick = { controller.error = null }) { Text("Dismiss") }
            }
        }
        if (record == null) Entry(controller) { deleting = it } else Document(controller, record) { deleting = record.directory }
    }

    deleting?.let { dir ->
        Confirm(
            "Delete this dump?",
            "A dump holds the holder's photo, name and MRZ. Deleting removes its files from the workspace for good.",
            confirm = "Delete", dismiss = "Keep", danger = true, onDismiss = { deleting = null }
        ) {
            deleting = null
            controller.delete(dir)
        }
    }
}

@Composable
private fun Entry(controller: PassportController, delete: (File) -> Unit) {
    val context = LocalContext.current
    val key = controller.key
    val idle = controller.working == null
    val photo = remember { File(context.cacheDir, "passport/photo.jpg") }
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

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("passport_entry").padding(bottom = Space.section)) {
        Body(Modifier, content = {
            Note("Reads a passport or ID chip with the MRZ or CAN its holder provides. Everything stays on this phone.")
            SectionTitle("Fill from the data page")
            Column(verticalArrangement = Arrangement.spacedBy(Space.gap)) {
                Action("Scan MRZ with camera", quiet = true) {
                    if (idle) {
                        photo.parentFile?.mkdirs()
                        runCatching {
                            camera.launch(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", photo))
                        }.onFailure { controller.scanNote = "No camera app is available." }
                    }
                }
                Action("Use a photo", quiet = true) { if (idle) picker.launch(arrayOf("image/*")) }
                if (controller.scanNote.isNotEmpty()) Banner(controller.scanNote)
            }
            SectionTitle("Key")
            Column(verticalArrangement = Arrangement.spacedBy(Space.gap)) {
                CodeField(key.documentNumber, "Document number", Modifier.testTag("passport_number"), enabled = idle) {
                    controller.key = key.copy(documentNumber = PassportKey.documentInput(it))
                }
                CodeField(key.dateOfBirth, "Date of birth, YYMMDD", Modifier.testTag("passport_birth"), digits = true, enabled = idle) {
                    controller.key = key.copy(dateOfBirth = PassportKey.digits(it, 6))
                }
                CodeField(key.dateOfExpiry, "Date of expiry, YYMMDD", Modifier.testTag("passport_expiry"), digits = true, enabled = idle) {
                    controller.key = key.copy(dateOfExpiry = PassportKey.digits(it, 6))
                }
                CodeField(key.line2, "Or MRZ line 2 (44 characters)", enabled = idle) {
                    controller.key = key.copy(line2 = PassportKey.lineInput(it))
                }
                CodeField(key.can, "Or CAN (card access number)", digits = true, enabled = idle) {
                    controller.key = key.copy(can = PassportKey.digits(it, 14))
                }
                Choice(AuthMode.entries, key.mode, AuthMode::label, Modifier.fillMaxWidth(), enabled = idle) {
                    controller.key = key.copy(mode = it)
                }
            }
            val problem = key.problem()
            val unavailable = controller.unavailableReason()
            Spacer(Modifier.height(Space.section))
            Button(
                onClick = controller::read, enabled = idle && problem == null && unavailable == null,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = Corner.control
            ) { Text("Read passport", style = typography.titleMedium) }
            val hint = unavailable ?: problem.takeIf { key != PassportKey(mode = key.mode) }
            if (hint != null) Note(hint, Modifier.padding(top = Space.gap))
            if (controller.log.isNotEmpty()) {
                SectionTitle("Last read")
                Output(controller.log)
            }
        })
        if (controller.dumps.isNotEmpty()) {
            SectionTitle("Saved reads", Modifier.padding(horizontal = Space.edge))
            RowList(controller.dumps) { dir ->
                val name = if (dir == controller.store.userDir) "Workspace (terminal dump)" else dir.name
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        ListRow(R.drawable.ic_badge, name, "Passport dump") { if (idle) controller.open(dir) }
                    }
                    IconButton(onClick = { delete(dir) }) { Symbol(R.drawable.ic_delete_outline, "Delete $name") }
                }
            }
        }
    }
}

private enum class Tab(val title: String) {
    DATA("Data page"), PERSONAL("Personal"), ISSUER("Issuer"), SECURITY("Security"), FILES("Files"), LOG("Log")
}

@Composable
private fun Document(controller: PassportController, record: PassportRecord, delete: () -> Unit) {
    var tab by rememberSaveable(record.directory.path) { mutableStateOf(Tab.DATA) }
    key(record.directory, tab) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("passport_document")
            .padding(bottom = Space.section)) {
            Body {
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                    TextButton(onClick = controller::close) { Text("All reads") }
                    TextButton(onClick = delete) { Text("Delete dump", color = colorScheme.error) }
                }
                Choice(Tab.entries, tab, Tab::title, Modifier.fillMaxWidth(), columns = 3) { tab = it }
                Spacer(Modifier.height(Space.gap))
                Column(verticalArrangement = Arrangement.spacedBy(Space.gap)) {
                    when (tab) {
                        Tab.DATA -> DataPage(record)
                        Tab.PERSONAL -> Personal(record)
                        Tab.ISSUER -> Issuer(record)
                        Tab.SECURITY -> Security(record)
                        Tab.FILES -> Files(record)
                        Tab.LOG -> {
                            if (controller.log.isNotEmpty()) {
                                SectionTitle("Read log")
                                Output(controller.log)
                            }
                            if (controller.report.isNotEmpty()) {
                                SectionTitle("hf emrtd info")
                                Output(controller.report)
                            }
                            if (controller.log.isEmpty() && controller.report.isEmpty()) Note("Nothing logged.")
                        }
                    }
                }
            }
        }
    }
}

private fun picture(file: File?): Bitmap? = file?.let { runCatching { BitmapFactory.decodeFile(it.path) }.getOrNull() }

@Composable
private fun DataPage(record: PassportRecord) {
    for (warning in record.warnings) Banner(warning)
    val mrz = record.mrz
    val portrait = remember(record) { picture(record.images[2]) }
    val signature = remember(record) { picture(record.images[7]) }
    if (mrz != null) {
        val failed = mrz.failedChecks
        if (failed.isNotEmpty()) Banner("Check digits failed: ${failed.joinToString()}.")
        if (mrz.expired()) Banner("This document has expired.")
    }
    val mismatches = record.sod.hashes.count { it.status == SodHash.MISMATCH }
    if (mismatches > 0) Banner("$mismatches data group hash mismatch, see Security.")
    Panel {
        Column(Modifier.padding(Space.row), verticalArrangement = Arrangement.spacedBy(Space.gap)) {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.row)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.gap)) {
                    val frame = Modifier.fillMaxWidth().aspectRatio(35f / 45f).clip(Corner.chip)
                        .background(colorScheme.surfaceContainerHighest)
                    if (portrait != null) {
                        Image(portrait.asImageBitmap(), "Portrait", frame, contentScale = ContentScale.Fit)
                    } else {
                        Box(frame, contentAlignment = Alignment.Center) { Note("No portrait") }
                    }
                    if (signature != null) {
                        Image(signature.asImageBitmap(), "Signature", Modifier.fillMaxWidth().heightIn(max = 56.dp), contentScale = ContentScale.Fit)
                    }
                }
                Column(Modifier.weight(2f), verticalArrangement = Arrangement.spacedBy(Space.gap)) {
                    Text(mrz?.documentType ?: "No MRZ", style = typography.labelLarge)
                    if (mrz != null) {
                        Text(countryName(mrz.issuingState), style = typography.titleMedium)
                        Datum("Surname", mrz.surname)
                        Datum("Given names", mrz.givenNames)
                    }
                }
            }
            if (mrz != null) MrzStrip(mrz.lines)
        }
    }
    if (mrz != null) {
        Column {
            Fact("Document number", mrz.documentNumber.value + verdict(mrz.documentNumber.ok))
            Fact("Nationality", countryName(mrz.nationality))
            Fact("Date of birth", record.fullDateOfBirth + verdict(mrz.dateOfBirth.ok))
            Fact("Sex", mrz.sexLabel)
            Fact("Date of expiry", mrz.expiryText + verdict(mrz.dateOfExpiry.ok))
            Fact("Type and issuing code", "${mrz.documentCode} ${mrz.issuingState}")
            Fact("Place of birth", record.placeOfBirth.ifEmpty { "-" })
            val source = record.personalNumberSource
            Fact(
                if (source == "MRZ" || source == "DG13") "Personal number (from $source)" else "Personal number",
                record.personalNumber.ifEmpty { "-" }
            )
            Fact("Date of issue", record.dateOfIssue.ifEmpty { "-" })
            Fact("Issuing authority", record.issuingAuthority.ifEmpty { "-" })
        }
        if (mrz.failedChecks.isEmpty()) Note("All MRZ check digits are valid.")
    }
}

/** The verdict of a field's check digit, in words as well as a mark. */
private fun verdict(ok: Boolean?) = when (ok) {
    true -> " ✓"
    false -> " ✗ check digit"
    null -> ""
}

@Composable
private fun Datum(label: String, value: String) {
    Column {
        Note(label)
        Text(value.ifEmpty { "-" }, style = typography.titleSmall)
    }
}

/** The two or three MRZ lines at the size that fits them, as printed on a document. */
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
    SectionTitle(title)
    val shown = rows.filter { it.second.isNotEmpty() }
    if (shown.isEmpty()) Note(empty)
    SelectionContainer {
        Column {
            for ((label, value) in shown) Fact(label, value, block = value.length > 24 || '\n' in value)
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
    Text(
        when {
            !sod.available -> sod.message
            mismatches > 0 -> "$mismatches data group hash MISMATCH: contents do not match the signature"
            sod.hashes.isEmpty() -> "EF_SOD carries no data group hash table."
            checked < sod.hashes.size -> "$checked of ${sod.hashes.size} data groups hash-matched"
            else -> "All ${sod.hashes.size} data groups hash-matched"
        },
        style = typography.titleMedium, color = if (mismatches > 0) colorScheme.error else colorScheme.onSurface
    )
    Column {
        for (hash in sod.hashes) Fact("DG${hash.dg}", "${hash.status} · ${hash.expected.take(12)}…")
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
    Note(
        "Hashes are checked against the dumped files. The signature and the signer certificate chain are NOT " +
            "validated: that needs the issuing country's CSCA certificate."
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
    Column {
        for (entry in record.files.filter { it.state != FileState.ABSENT }) {
            HorizontalDivider(color = colorScheme.outlineVariant)
            Column(Modifier.fillMaxWidth().clickable(role = Role.Button) { selected = entry.name.takeIf { selected != it } }
                .heightIn(min = 48.dp).padding(vertical = Space.row)) {
                Row {
                    Text(entry.name, Modifier.weight(1f), style = typography.titleSmall)
                    Note(if (entry.state == FileState.PRESENT) "${entry.file?.length() ?: 0} B" else entry.state.label)
                }
                Note(entry.note)
            }
            val file = entry.file
            if (selected == entry.name && file != null && file.isFile) {
                val dg = entry.name.removePrefix("EF_DG").toIntOrNull()
                val image = remember(file) { picture(dg?.let { record.images[it] }) }
                if (image != null) Image(image.asImageBitmap(), entry.note, Modifier.fillMaxWidth().height(240.dp), contentScale = ContentScale.Fit)
                val dump = remember(file) { hex(file.readBytes()) }
                Output(dump)
                Spacer(Modifier.height(Space.gap))
                Action("Export ${file.name}", quiet = true) { ON_SHARE(context, file) }
                Spacer(Modifier.height(Space.gap))
            }
        }
    }
    Note("Dump folder: ${record.directory.name}")
}
