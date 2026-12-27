package dev.proxmark.pocket

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.terminal.AnsiParser
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Live voltage reading extracted from streaming `lf tune`, `hf tune`, or `hw tune` output. */
data class TuneReading(
    val mv: Int,
    val maxMv: Int
)

data class LiveTuneState(
    val active: Boolean = false,
    val band: String = "LF",
    val latestMv: Int = 0,
    val peakMv: Int = 0,
    val historyMv: List<Int> = emptyList()
)

/**
 * Extracts live antenna voltage samples from verbatim upstream RRG/Iceman output:
 * - `ui.c:print_progress` (`lf tune` / `hf tune` STYLE_VALUE and STYLE_MIXED):
 *     `[=] 24580 mV / 24 V / 24 Vmax`
 * - `cmdhw.c` (`hw tune`):
 *     `125.00 kHz ........... 24.10 V` / `13.56 MHz............. 18.42 V`
 */
object TuneStreamParser {
    private val progressMvRe = Regex("""(\d+)\s*mV\s*/\s*\d+\s*V\s*/\s*(\d+)\s*Vmax""", RegexOption.IGNORE_CASE)
    private val hwTuneVoltRe = Regex("""(?:125\.00\s*kHz|134\.00\s*kHz|optimal|13\.56\s*MHz)[^0-9]*([0-9]+(?:\.[0-9]+)?)\s*V""", RegexOption.IGNORE_CASE)

    fun extractReadings(chunk: String): List<TuneReading> {
        val out = mutableListOf<TuneReading>()
        // Split on CR/LF before stripping ANSI so batched `\r`-delimited readings all feed the sparkline.
        for (segment in chunk.split('\r', '\n')) {
            if (segment.isBlank()) continue
            val clean = AnsiParser.stripAnsi(segment)
            var matchedProgress = false
            for (m in progressMvRe.findAll(clean)) {
                val mv = m.groupValues[1].toIntOrNull() ?: continue
                val vmaxV = m.groupValues[2].toIntOrNull() ?: 0
                out += TuneReading(mv = mv, maxMv = max(mv, vmaxV * 1000))
                matchedProgress = true
            }
            if (!matchedProgress) {
                for (m in hwTuneVoltRe.findAll(clean)) {
                    val v = m.groupValues[1].toDoubleOrNull() ?: continue
                    val mv = (v * 1000.0).roundToInt()
                    if (mv > 0) out += TuneReading(mv = mv, maxMv = mv)
                }
            }
        }
        return out
    }
}

@Composable
fun LiveTuneCard(
    state: LiveTuneState,
    onResetPeak: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val volts = state.latestMv / 1000.0
    val peakVolts = state.peakMv / 1000.0
    val scaleMaxMv = max(state.peakMv, if (state.band == "HF") 30_000 else 45_000).coerceAtLeast(1000)
    val fraction = (state.latestMv.toFloat() / scaleMaxMv.toFloat()).coerceIn(0f, 1f)
    val gaugeColor = when {
        fraction >= 0.55f -> Color(0xFF2E9E5B)
        fraction >= 0.25f -> Color(0xFFE09F1F)
        else -> Color(0xFFD94A38)
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colorScheme.surfaceContainerLowest
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${state.band} Live Antenna Meter",
                    Modifier.weight(1f),
                    style = typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                TextButton(
                    onClick = onResetPeak,
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) { Text("Reset peak", fontSize = 12.sp) }
                if (!state.active) {
                    TextButton(
                        onClick = onDismiss,
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) { Text("Hide", fontSize = 12.sp) }
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    String.format(Locale.US, "%.2f V", volts),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 28.sp,
                    color = gaugeColor
                )
                Text(
                    String.format(Locale.US, "%d mV  ·  Peak %.2f V", state.latestMv, peakVolts),
                    fontFamily = FontFamily.Monospace,
                    style = typography.labelMedium,
                    color = colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp),
                color = gaugeColor,
                trackColor = colorScheme.surfaceContainerHigh
            )
            if (state.historyMv.size >= 2) {
                Spacer(Modifier.height(10.dp))
                val gridColor = colorScheme.outlineVariant
                Canvas(
                    Modifier
                        .fillMaxWidth()
                        .height(64.dp)
                ) {
                    val samples = state.historyMv
                    val hi = max(samples.maxOrNull() ?: 1000, scaleMaxMv).toFloat().coerceAtLeast(1f)
                    drawLine(gridColor, Offset(0f, size.height * 0.5f), Offset(size.width, size.height * 0.5f), 1f)
                    val path = Path()
                    val stepX = size.width / (samples.size - 1).coerceAtLeast(1)
                    samples.forEachIndexed { idx, mv ->
                        val x = idx * stepX
                        val y = size.height - (mv.toFloat() / hi).coerceIn(0f, 1f) * (size.height - 6f) - 3f
                        if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    drawPath(path, color = gaugeColor, style = Stroke(width = 3f, cap = StrokeCap.Round))
                }
            }
        }
    }
}

/**
 * Touch-zoomable, pannable LF waveform plotter displaying real samples from upstream
 * `g_GraphBuffer[0..g_GraphTraceLen)` with selectable RFID bit-clock grid lines.
 */
@Composable
fun WaveformPlotCard(
    samples: IntArray,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val total = samples.size
    var zoom by remember(total) { mutableFloatStateOf(1f) }
    var panOffset by remember(total) { mutableFloatStateOf(0f) } // in samples
    var gridClock by remember { mutableIntStateOf(64) } // 0 = off, or 16/32/40/50/64 samples/bit

    val minVal = remember(samples) { samples.minOrNull() ?: -128 }
    val maxVal = remember(samples) { samples.maxOrNull() ?: 128 }
    val visibleCount = (total / zoom).coerceIn(32f, total.coerceAtLeast(32).toFloat())
    val maxPan = (total - visibleCount).coerceAtLeast(0f)
    val startIdx = panOffset.coerceIn(0f, maxPan).toInt()
    val endIdx = (startIdx + visibleCount.toInt()).coerceAtMost(total)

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
                        "LF Waveform Plot (GraphBuffer)",
                        style = typography.titleSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        if (total == 0) "No samples in GraphBuffer — run `lf read` first."
                        else "$total samples  ·  window [$startIdx..$endIdx]  ·  range [$minVal..$maxVal]",
                        style = typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFFB5A9A1)
                    )
                }
                TextButton(
                    onClick = onRefresh,
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFFB693)),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) { Text("Reload", fontSize = 12.sp) }
                TextButton(
                    onClick = onDismiss,
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFFB693)),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) { Text("Close", fontSize = 12.sp) }
            }

            Spacer(Modifier.height(8.dp))

            if (total >= 2) {
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(170.dp)
                        .pointerInput(total) {
                            detectTransformGestures { _, pan, gestureZoom, _ ->
                                val nextZoom = (zoom * gestureZoom).coerceIn(1f, (total / 48f).coerceAtLeast(1f))
                                val nextVisible = (total / nextZoom).coerceAtLeast(32f)
                                val samplesPerPx = nextVisible / size.width.coerceAtLeast(1)
                                val center = panOffset + (total / zoom) * 0.5f
                                val nextStart = (center - nextVisible * 0.5f) - pan.x * samplesPerPx
                                zoom = nextZoom
                                panOffset = nextStart.coerceIn(0f, (total - nextVisible).coerceAtLeast(0f))
                            }
                        }
                ) {
                    val w = size.width
                    val h = size.height
                    val span = (maxVal - minVal).coerceAtLeast(1).toFloat()
                    val count = (endIdx - startIdx).coerceAtLeast(2)

                    // Zero baseline
                    if (minVal < 0 && maxVal > 0) {
                        val zeroY = h - ((0 - minVal) / span) * (h - 12f) - 6f
                        drawLine(Color(0xFF473E3A), Offset(0f, zeroY), Offset(w, zeroY), 1.5f)
                    }

                    // Bit-clock grid lines (only draw when lines are >= 6 px apart so it never solid-fills)
                    if (gridClock > 0) {
                        val pxPerGrid = (gridClock.toFloat() / count) * w
                        if (pxPerGrid >= 6f) {
                            val firstGrid = ceil(startIdx.toDouble() / gridClock).toInt() * gridClock
                            var g = firstGrid
                            while (g < endIdx) {
                                val x = ((g - startIdx).toFloat() / count) * w
                                drawLine(Color(0xFF332C28), Offset(x, 0f), Offset(x, h), 1f)
                                g += gridClock
                            }
                        }
                    }

                    // Min/Max envelope per pixel column so 40,000 samples render crisply in O(width)
                    val cols = floor(w).toInt().coerceAtLeast(1)
                    if (count <= cols * 2) {
                        val path = Path()
                        for (i in startIdx until endIdx) {
                            val x = ((i - startIdx).toFloat() / (count - 1).coerceAtLeast(1)) * w
                            val y = h - ((samples[i] - minVal) / span) * (h - 12f) - 6f
                            if (i == startIdx) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        drawPath(path, Color(0xFF69DB7C), style = Stroke(width = 2.2f, cap = StrokeCap.Round))
                    } else {
                        val samplesPerCol = count.toFloat() / cols
                        for (c in 0 until cols) {
                            val s0 = startIdx + (c * samplesPerCol).toInt()
                            val s1 = min(endIdx, startIdx + ((c + 1) * samplesPerCol).toInt().coerceAtLeast(s0 - startIdx + 1))
                            var lo = samples[s0]
                            var hi = lo
                            for (i in s0 + 1 until s1) {
                                val v = samples[i]
                                if (v < lo) lo = v
                                if (v > hi) hi = v
                            }
                            val yHi = h - ((hi - minVal) / span) * (h - 12f) - 6f
                            val yLo = h - ((lo - minVal) / span) * (h - 12f) - 6f
                            drawLine(
                                color = Color(0xFF69DB7C),
                                start = Offset(c.toFloat(), yHi),
                                end = Offset(c.toFloat(), max(yLo, yHi + 1.5f)),
                                strokeWidth = 1.5f
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val btnColors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFFE1D3))
                    OutlinedButton(
                        onClick = {
                            val next = (zoom * 2f).coerceAtMost((total / 48f).coerceAtLeast(1f))
                            zoom = next
                            panOffset = panOffset.coerceIn(0f, (total - total / next).coerceAtLeast(0f))
                        },
                        colors = btnColors,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                    ) { Text("Zoom +", fontSize = 11.sp) }
                    OutlinedButton(
                        onClick = {
                            val next = (zoom / 2f).coerceAtLeast(1f)
                            zoom = next
                            panOffset = panOffset.coerceIn(0f, (total - total / next).coerceAtLeast(0f))
                        },
                        colors = btnColors,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                    ) { Text("Zoom −", fontSize = 11.sp) }
                    OutlinedButton(
                        onClick = { zoom = 1f; panOffset = 0f },
                        colors = btnColors,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                    ) { Text("Reset", fontSize = 11.sp) }
                    Text("Grid:", fontSize = 11.sp, color = Color(0xFFB5A9A1))
                    listOf(0, 16, 32, 40, 50, 64).forEach { clk ->
                        FilterChip(
                            selected = gridClock == clk,
                            onClick = { gridClock = clk },
                            label = { Text(if (clk == 0) "Off" else "$clk", fontSize = 11.sp) }
                        )
                    }
                }
            }
        }
    }
}
