package dev.proxmark.pocket

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import dev.proxmark.pocket.terminal.AnsiParser

enum class TraceCrcState { OK, ERROR, NONE }

data class TraceFrame(
    val index: Int,
    val startTime: Long,
    val endTime: Long,
    val deltaFromPrev: Long?,
    val source: String,
    val isReader: Boolean,
    val dataHex: String,
    val hasParityError: Boolean,
    val crcState: TraceCrcState,
    val annotation: String
)

/**
 * Parses verbatim upstream RRG/Iceman `trace list` 6-column tables
 * (`Start | End | Src | Data | CRC | Annotation`) into structured directional RF frames,
 * merging continuation lines for long APDUs/blocks.
 */
object TraceTimelineParser {
    fun parse(rawOutput: String): List<TraceFrame> {
        val frames = mutableListOf<TraceFrame>()
        var lastEnd: Long? = null

        for (rawLine in rawOutput.lineSequence()) {
            val clean = AnsiParser.stripAnsi(rawLine).trimEnd()
            if (!clean.contains('|')) continue
            if (clean.contains("---+---")) continue
            val cols = clean.split('|')
            if (cols.size < 5) continue

            val cStart = cols[0].trim()
            val cEnd = cols[1].trim()
            val cSrc = cols[2].trim()
            val cData = cols[3].trim()
            val cCrc = cols.getOrNull(4)?.trim().orEmpty()
            val cAnn = if (cols.size > 5) cols.drop(5).joinToString("|").trim() else ""

            if (cStart.equals("Start", ignoreCase = true) && cSrc.equals("Src", ignoreCase = true)) {
                continue
            }

            // Continuation line for long frames: empty Start/End/Src with additional hex bytes.
            if (cStart.isEmpty() && cSrc.isEmpty() && cData.isNotEmpty() && frames.isNotEmpty()) {
                val prev = frames.removeAt(frames.lastIndex)
                val mergedHex = (prev.dataHex + " " + normalizeHexSpacing(cData)).trim()
                val mergedCrc = if (prev.crcState == TraceCrcState.NONE) parseCrc(cCrc) else prev.crcState
                val mergedAnn = listOf(prev.annotation, cAnn).filter { it.isNotBlank() }.joinToString(" ")
                frames += prev.copy(
                    dataHex = mergedHex,
                    hasParityError = prev.hasParityError || cData.contains('!'),
                    crcState = mergedCrc,
                    annotation = mergedAnn
                )
                continue
            }

            val startVal = cStart.toLongOrNull() ?: continue
            val endVal = cEnd.toLongOrNull() ?: startVal
            if (cSrc.isEmpty()) continue

            val isRdr = cSrc.equals("Rdr", ignoreCase = true) ||
                cSrc.equals("PCD", ignoreCase = true) ||
                cSrc.equals("Reader", ignoreCase = true)
            val delta = lastEnd?.let { (startVal - it).coerceAtLeast(0L) }
            lastEnd = endVal

            frames += TraceFrame(
                index = frames.size + 1,
                startTime = startVal,
                endTime = endVal,
                deltaFromPrev = delta,
                source = cSrc,
                isReader = isRdr,
                dataHex = normalizeHexSpacing(cData),
                hasParityError = cData.contains('!'),
                crcState = parseCrc(cCrc),
                annotation = cAnn
            )
        }
        return frames
    }

    private fun normalizeHexSpacing(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ").uppercase()

    private fun parseCrc(raw: String): TraceCrcState = when {
        raw.equals("ok", ignoreCase = true) -> TraceCrcState.OK
        raw.contains("err", ignoreCase = true) || raw.contains("!") || raw.equals("bad", ignoreCase = true) -> TraceCrcState.ERROR
        else -> TraceCrcState.NONE
    }
}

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
            TraceFilter.ERRORS -> frames.filter { it.hasParityError || it.crcState == TraceCrcState.ERROR }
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
                        label = { Text(f.label, fontSize = 11.sp) }
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 260.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (visible.isEmpty()) {
                    Text(
                        "No trace frames match this filter.",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFFAFA49C)
                    )
                } else {
                    visible.take(200).forEach { frame ->
                        TraceBubbleRow(frame)
                    }
                    if (visible.size > 200) {
                        Text(
                            "… showing first 200 of ${visible.size} frames",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = Color(0xFFAFA49C)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TraceBubbleRow(frame: TraceFrame) {
    val align = if (frame.isReader) Alignment.Start else Alignment.End
    val bg = when {
        frame.hasParityError || frame.crcState == TraceCrcState.ERROR -> Color(0xFF421E1E)
        frame.isReader -> Color(0xFF1F3242)
        else -> Color(0xFF21382B)
    }
    val accent = when {
        frame.hasParityError || frame.crcState == TraceCrcState.ERROR -> Color(0xFFFF8787)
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
                        "${frame.startTime}–${frame.endTime}" + (frame.deltaFromPrev?.let { " (+$it)" } ?: ""),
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
            }
        }
    }
}
