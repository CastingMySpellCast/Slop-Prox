package dev.proxmark.pocket

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.tools.DumpDiffResult
import dev.proxmark.pocket.tools.FlipperRfidCard
import dev.proxmark.pocket.tools.MifareDumpSummary
import dev.proxmark.pocket.tools.NtagDumpSummary
import dev.proxmark.pocket.tools.T55xxDumpSummary
import java.io.File
import java.util.Locale

@Composable
internal fun MifareInspectView(
    summary: MifareDumpSummary,
    onEditBlock: (Int) -> Unit,
    onEditSector: (Int) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF1A1614),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 180.dp, max = 380.dp)
    ) {
        BoxWithConstraints {
        val blockSize = hexRowSize(constraints.maxWidth - with(LocalDensity.current) { 24.dp.roundToPx() })
        Column(
            Modifier
                .padding(12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                summary.cardSizeLabel,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                color = Color(0xFF69DB7C)
            )
            Text(
                "UID: ${summary.uidHex}  ·  SAK: ${summary.sakHex}  ·  ATQA: ${summary.atqaHex}" +
                    when (summary.bccValid) {
                        true -> "  ·  BCC OK"
                        false -> "  ·  BCC WRONG"
                        null -> ""
                    },
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = Color(0xFFFFD43B)
            )
            Text(
                "Tap any block or sector trailer below to edit it.",
                style = typography.labelSmall,
                color = Color(0xFFAFA49C)
            )
            HorizontalDivider(color = Color(0xFF3E3733))
            summary.sectors.forEach { sector ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { onEditSector(sector.index) },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Sector ${sector.index.toString().padStart(2, '0')} (blocks ${sector.startBlock}–${sector.trailerBlock})",
                            Modifier.weight(1f),
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 11.sp,
                            color = Color(0xFF66D9E8)
                        )
                        Text(
                            "Edit trailer ›",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = Color(0xFFFFB693)
                        )
                    }
                    sector.dataBlocks.forEach { (blk, hex) ->
                        Text(
                            "${blk.toString().padStart(3, ' ')}: $hex",
                            Modifier
                                .fillMaxWidth()
                                .clickable { onEditBlock(blk) }
                                .heightIn(min = 48.dp)
                                .wrapContentHeight(),
                            fontFamily = FontFamily.Monospace,
                            fontSize = blockSize,
                            color = Color(0xFFF4EEE8)
                        )
                    }
                    Text(
                        "KeyA ${sector.keyA} | Acc ${sector.accessBytes} (${sector.userByte}) | KeyB ${sector.keyB}",
                        Modifier
                            .fillMaxWidth()
                            .clickable { onEditSector(sector.index) }
                            .heightIn(min = 48.dp)
                            .wrapContentHeight(),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = if (sector.accessValid) Color(0xFFFFB693) else Color(0xFFFF6B6B)
                    )
                    Text(
                        "  ${sector.accessSummary}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = if (sector.accessValid) Color(0xFFAFA49C) else Color(0xFFFF6B6B)
                    )
                }
                HorizontalDivider(color = Color(0xFF2D2724))
            }
        }
        }
    }
}

/** The text size at which a block's 16 bytes stay on one line of [width] pixels, 10 sp where they fit. */
@Composable
private fun hexRowSize(width: Int): TextUnit {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    // what Text draws with, its letter spacing included
    val base = LocalTextStyle.current
    return remember(measurer, density, base, width) {
        val row = "000: " + List(16) { "00" }.joinToString(" ")
        // measured at each size, as glyph widths round to whole pixels; never smaller than can be read
        generateSequence(10f) { it - 0.5f }.takeWhile { it > 7.5f }.firstOrNull { size ->
            val style = base.merge(TextStyle(fontFamily = FontFamily.Monospace, fontSize = size.sp))
            measurer.measure(row, style, softWrap = false).size.width <= width
        }?.sp ?: 7.5.sp
    }
}

@Composable
internal fun NtagInspectView(
    summary: NtagDumpSummary,
    onEditPage: (Int) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF1A1614),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 180.dp, max = 380.dp)
    ) {
        Column(
            Modifier
                .padding(12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                summary.cardLabel,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                color = Color(0xFF69DB7C)
            )
            Text(
                "UID: ${summary.uidHex}",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = Color(0xFFFFD43B)
            )
            Text(
                (if (summary.bccRead) {
                    "BCC0 ${if (summary.bcc0Valid) "OK" else "ERR"}  ·  BCC1 ${if (summary.bcc1Valid) "OK" else "ERR"}"
                } else "BCC not read") + "  ·  Lock: ${summary.staticLockHex}  ·  CC: ${summary.capabilityContainerHex}",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = if (!summary.bccRead || summary.bcc0Valid && summary.bcc1Valid) Color(0xFF66D9E8) else Color(0xFFFF6B6B)
            )
            summary.ndefPreview?.let { preview ->
                Text(
                    "Text/NDEF: $preview",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = Color(0xFFFFB693)
                )
            }
            HorizontalDivider(color = Color(0xFF3E3733))
            summary.pages.forEach { page ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onEditPage(page.index) }
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "P%03d".format(Locale.US, page.index),
                        Modifier.width(42.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = Color(0xFF66D9E8)
                    )
                    Text(
                        page.hex,
                        Modifier.width(102.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = Color(0xFFF4EEE8)
                    )
                    Text(
                        "|${page.ascii}|",
                        Modifier.width(50.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = Color(0xFFAFA49C)
                    )
                    Text(
                        page.role,
                        Modifier.weight(1f),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = if (page.role in setOf("PWD", "PACK", "CFG0", "CFG1")) Color(0xFFFFB693) else Color(0xFF8C827B),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
internal fun T55xxInspectView(
    summary: T55xxDumpSummary,
    onEditBlock: (Int) -> Unit
) {
    val cfg = summary.config
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF1A1614),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 180.dp, max = 380.dp)
    ) {
        Column(
            Modifier
                .padding(12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                summary.cardLabel,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                color = Color(0xFF69DB7C)
            )
            Text(
                "Config 0x${cfg.rawHex}: ${cfg.modulationLabel}  ·  ${cfg.bitrateLabel}  ·  MaxBlock ${cfg.maxBlock}",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = Color(0xFFFFD43B)
            )
            val flags = buildList {
                if (cfg.passwordMode) add("PWD")
                if (cfg.sequenceTerminator) add("ST")
                if (cfg.xMode) add("X-Mode")
                if (cfg.aorMode) add("AOR")
                if (cfg.porDelay) add("POR")
            }.ifEmpty { listOf("Standard (no password)") }
            Text(
                "Flags: ${flags.joinToString(" · ")}",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = if (cfg.passwordMode) Color(0xFFFF8787) else Color(0xFF66D9E8)
            )
            HorizontalDivider(color = Color(0xFF3E3733))
            summary.blocks.forEach { blk ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onEditBlock(blk.index) }
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "P${blk.page} B${blk.block}",
                        Modifier.width(48.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFF66D9E8)
                    )
                    Text(
                        blk.hex,
                        Modifier.width(96.dp),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.sp,
                        color = Color(0xFFF4EEE8)
                    )
                    Text(
                        blk.role,
                        Modifier.weight(1f),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = Color(0xFFFFB693)
                    )
                }
            }
        }
    }
}

@Composable
internal fun FlipperRfidInspectView(
    card: FlipperRfidCard,
    onRunCommand: (String) -> Unit
) {
    var confirmClone by remember(card) { mutableStateOf<String?>(null) }
    confirmClone?.let { command ->
        AlertDialog(
            onDismissRequest = { confirmClone = null },
            title = { Text("Write to a T5577 tag?") },
            text = { Text("This overwrites the tag on the antenna.\n\n$command") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClone = null
                    onRunCommand(command)
                }) { Text("Write", color = colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClone = null }) { Text("Cancel") } }
        )
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF1A1614),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "Flipper Zero LF RFID Key",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                color = Color(0xFF69DB7C)
            )
            Text(
                "Protocol: ${card.keyType}",
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                color = Color(0xFFFFD43B)
            )
            Text(
                "Data: ${card.dataHex}",
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                color = Color(0xFFF4EEE8)
            )
            card.note?.let { Text(it, fontSize = 12.sp, color = Color(0xFFAFA49C)) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                card.cloneCommand?.let { cmd ->
                    Button(
                        onClick = { confirmClone = cmd },
                        modifier = Modifier.weight(1f)
                    ) { Text("Clone to T5577", fontSize = 12.sp) }
                }
                card.simCommand?.let { cmd ->
                    FilledTonalButton(
                        onClick = { onRunCommand(cmd) },
                        modifier = Modifier.weight(1f)
                    ) { Text("Emulate (Sim)", fontSize = 12.sp) }
                }
            }
        }
    }
}

@Composable
internal fun DumpDiffView(
    otherDumps: List<File>,
    selectedTarget: File?,
    onSelectTarget: (File) -> Unit,
    onlyChanged: Boolean,
    onToggleOnlyChanged: () -> Unit,
    diff: DumpDiffResult?,
    /** The name of the chosen file when it holds no card the app can read. */
    unreadable: String? = null
) {
    Text("Compare against:", style = typography.labelMedium, color = colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(4.dp))
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        otherDumps.forEach { file ->
            FilterChip(
                selected = selectedTarget?.absolutePath == file.absolutePath,
                onClick = { onSelectTarget(file) },
                label = { Text(file.name, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
            )
        }
    }
    Spacer(Modifier.height(8.dp))
    if (diff == null) {
        Text(
            unreadable?.let { "$it cannot be read as a card dump, so there is nothing to compare. Choose another file." }
                ?: if (selectedTarget == null) "Choose a file to compare with." else "Comparing…",
            style = typography.bodySmall,
            color = if (unreadable != null) colorScheme.error else colorScheme.onSurfaceVariant
        )
        return
    }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Surface(
            shape = CircleShape,
            color = if (diff.identical) Color(0xFF214A34) else colorScheme.errorContainer
        ) {
            Text(
                when {
                    diff.identical -> "Identical (${diff.sizeA} B)"
                    diff.differingBytes == 0 && diff.sizeA == diff.sizeB -> "No difference in what was read"
                    else -> "${diff.differingBytes} B changed across ${diff.differingRows} rows"
                },
                Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                style = typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (diff.identical) Color(0xFF9DF0B8) else colorScheme.onErrorContainer
            )
        }
        FilterChip(
            selected = onlyChanged,
            onClick = onToggleOnlyChanged,
            label = { Text(if (onlyChanged) "Changed only" else "All rows", fontSize = 11.sp) }
        )
    }
    Text(
        "A = ${diff.nameA} (this file)\nB = ${diff.nameB}" +
            if (diff.unreadBytes > 0) "\n${diff.unreadBytes} bytes marked ?? were never read and are not compared." else "",
        Modifier.padding(top = 4.dp),
        style = typography.labelSmall,
        color = colorScheme.onSurfaceVariant
    )
    if (diff.sizeA != diff.sizeB) {
        Text(
            "Size differs: ${diff.nameA} (${diff.sizeA} B) vs ${diff.nameB} (${diff.sizeB} B)",
            Modifier.padding(top = 4.dp),
            style = typography.labelSmall,
            color = colorScheme.error
        )
    }
    Spacer(Modifier.height(6.dp))
    val rowsToShow = remember(diff, onlyChanged) {
        if (onlyChanged) diff.rows.filter { it.hasDifference } else diff.rows
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF1A1614),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 140.dp, max = 340.dp)
    ) {
        LazyColumn(
            Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (rowsToShow.isEmpty()) {
                item {
                    Text(
                        "No byte differences found.",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFF69DB7C)
                    )
                }
            } else {
                items(rowsToShow, key = { it.rowIndex }) { row ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "Row ${row.rowIndex} (0x${row.offsetHex})",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 10.sp,
                            color = Color(0xFF66D9E8)
                        )
                        Text(
                            highlightDiffBytes("A: ", row.bytesA, row.unreadA, row.changedByteIndices, Color(0xFFFF8787)),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp
                        )
                        Text(
                            highlightDiffBytes("B: ", row.bytesB, row.unreadB, row.changedByteIndices, Color(0xFF69DB7C)),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp
                        )
                        HorizontalDivider(color = Color(0xFF2D2724))
                    }
                }
            }
        }
    }
}

private fun highlightDiffBytes(
    prefix: String,
    bytes: ByteArray?,
    unread: Set<Int>,
    changed: Set<Int>,
    accent: Color
) = buildAnnotatedString {
    withStyle(SpanStyle(color = Color(0xFFAFA49C))) { append(prefix) }
    if (bytes == null) {
        withStyle(SpanStyle(color = accent)) { append("(missing)") }
        return@buildAnnotatedString
    }
    bytes.forEachIndexed { idx, b ->
        if (idx > 0) append(" ")
        val hex = if (idx in unread) "??" else "%02X".format(b.toInt() and 0xFF)
        if (idx in changed) {
            withStyle(SpanStyle(color = accent, fontWeight = FontWeight.Bold)) { append(hex) }
        } else {
            withStyle(SpanStyle(color = Color(0xFFD9CFC8))) { append(hex) }
        }
    }
}

@Composable
internal fun RawHexBox(content: String) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF1A1614),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 140.dp, max = 340.dp)
    ) {
        SelectionContainer {
            Text(
                content.ifBlank { "(empty file)" },
                Modifier
                    .padding(10.dp)
                    .verticalScroll(rememberScrollState()),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = Color(0xFFF4EEE8)
            )
        }
    }
}
