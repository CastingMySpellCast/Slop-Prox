package dev.proxmark.pocket

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private enum class TraceFilter(val label: String) {
    ALL("All"),
    READER("Reader"),
    TAG("Tag"),
    ERRORS("Errors")
}

@Composable
fun TraceTimelineCard(
    frames: List<TraceFrame>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    var filter by remember { mutableStateOf(TraceFilter.ALL) }
    val visible = remember(frames, filter) {
        when (filter) {
            TraceFilter.ALL -> frames
            TraceFilter.READER -> frames.filter { it.isReader }
            TraceFilter.TAG -> frames.filter { !it.isReader }
            TraceFilter.ERRORS -> frames.filter { it.hasError }
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = Color(0xFF1A1614),
        contentColor = Color(0xFFFFF8F4)
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Visual RF Trace Timeline",
                        style = typography.titleSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "${frames.size} frames  ·  Rdr→Tag vs Tag→Rdr",
                        style = typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFFB5A9A1)
                    )
                }
                TextButton(
                    onClick = onDismiss,
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFFB693)),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) { Text("Close", fontSize = 12.sp) }
            }

            Spacer(Modifier.height(6.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TraceFilter.entries.forEach { f ->
                    FilterChip(
                        selected = filter == f,
                        onClick = { filter = f },
                        label = { Text(f.label, fontSize = 11.sp) },
                        // the card is dark in every theme, so the chips cannot take the theme's text colour
                        colors = FilterChipDefaults.filterChipColors(
                            labelColor = Color(0xFFFFF8F4),
                            selectedContainerColor = Color(0xFFFFB693),
                            selectedLabelColor = Color(0xFF1A1614)
                        )
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            // lazy, so a capture of any length scrolls
            LazyColumn(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 260.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (visible.isEmpty()) {
                    item {
                        Text(
                            "No trace frames match this filter.",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = Color(0xFFAFA49C)
                        )
                    }
                }
                items(visible, key = { it.index }) { TraceBubbleRow(it) }
            }
        }
    }
}

private val TraceFrame.hasError: Boolean
    get() = hasParityError || crcState == TraceCrcState.ERROR || decrypted.any { it.crcState == TraceCrcState.ERROR }

@Composable
private fun TraceBubbleRow(frame: TraceFrame) {
    val align = if (frame.isReader) Alignment.Start else Alignment.End
    val bg = when {
        frame.hasError -> Color(0xFF421E1E)
        frame.isReader -> Color(0xFF1F3242)
        else -> Color(0xFF21382B)
    }
    val accent = when {
        frame.hasError -> Color(0xFFFF8787)
        frame.isReader -> Color(0xFF74C0FC)
        else -> Color(0xFF69DB7C)
    }

    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = align
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = bg,
            modifier = Modifier.fillMaxWidth(0.92f)
        ) {
            Column(Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        "#${frame.index} ${if (frame.isReader) "Rdr →" else "← Tag"}",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                        color = accent
                    )
                    Text(
                        "${frame.start}–${frame.end}" + (
                            frame.frameDelay?.let { " (delay $it)" }
                                ?: frame.deltaFromPrev?.let { if (it < 0) " ($it)" else " (+$it)" }
                                ?: ""
                            ),
                        Modifier.weight(1f),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = Color(0xFFB5A9A1),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    when (frame.crcState) {
                        TraceCrcState.OK -> Text(
                            "CRC OK",
                            Modifier
                                .background(Color(0xFF254D32), CircleShape)
                                .padding(horizontal = 6.dp, vertical = 1.dp),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp,
                            color = Color(0xFF8CE99A)
                        )
                        TraceCrcState.ERROR -> Text(
                            "CRC ERR",
                            Modifier
                                .background(Color(0xFF6B2222), CircleShape)
                                .padding(horizontal = 6.dp, vertical = 1.dp),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp,
                            color = Color(0xFFFFA8A8)
                        )
                        TraceCrcState.NONE -> Unit
                    }
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    frame.dataHex.ifBlank { "(empty)" },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = Color(0xFFFFF8F4)
                )
                if (frame.annotation.isNotBlank()) {
                    Text(
                        frame.annotation,
                        Modifier.padding(top = 2.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = Color(0xFFFFD43B)
                    )
                }
                frame.decrypted.forEach { line ->
                    Text(
                        "* ${line.text}" + (if (line.annotation.isBlank()) "" else "  ${line.annotation}"),
                        Modifier.padding(top = 2.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = if (line.crcState == TraceCrcState.ERROR) Color(0xFFFFA8A8) else Color(0xFF99E9F2)
                    )
                }
                frame.notes.forEach { note ->
                    Text(
                        note,
                        Modifier.padding(top = 2.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = Color(0xFFB5A9A1)
                    )
                }
            }
        }
    }
}
