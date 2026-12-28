package dev.proxmark.pocket

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.nativebridge.Pm3Graph
import dev.proxmark.pocket.plot.PlotMath
import dev.proxmark.pocket.terminal.AnsiParser
import java.util.Locale
import kotlin.math.abs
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

/** Pure helper calculating oscilloscope A/B cursor deltas and inferred LF RFID bit-clock rates. */
object WaveformCursorMath {
    private val standardClocks = listOf(8, 16, 32, 40, 50, 64, 100, 128)

    fun deltaSamples(a: Int, b: Int): Int = abs(b - a)

    fun nearestRfClock(delta: Int): Int? {
        if (delta <= 0) return null
        val best = standardClocks.minByOrNull { abs(it - delta) } ?: return null
        val tolerance = max(2, (best * 0.18).roundToInt())
        return if (abs(best - delta) <= tolerance) best else null
    }

    fun formatMeasurement(a: Int, b: Int): String {
        val delta = deltaSamples(a, b)
        if (delta == 0) return "A=$a  B=$b  ·  Δ 0 samples"
        val khzAt125 = 125.0 / delta.toDouble()
        val rf = nearestRfClock(delta)
        val halfRf = if (rf == null) nearestRfClock(delta * 2) else null
        val clockHint = when {
            rf != null -> "≈ RF/$rf"
            halfRf != null -> "≈ half-bit of RF/$halfRf"
            else -> String.format(Locale.US, "%.2f kHz @125k", khzAt125)
        }
        return "A=$a  B=$b  ·  Δ $delta samples ($clockHint)"
    }
}

@Composable
fun LiveTuneCard(
    state: LiveTuneState,
    onResetPeak: () -> Unit,
    onDismiss: () -> Unit,
    hapticRadarEnabled: Boolean = true,
    onToggleHapticRadar: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val volts = state.latestMv / 1000.0
    val peakVolts = state.peakMv / 1000.0
    val scaleMaxMv = max(state.peakMv, if (state.band == "HF") 30_000 else 45_000).coerceAtLeast(1000)
    val fraction = (state.latestMv.toFloat() / scaleMaxMv.toFloat()).coerceIn(0f, 1f)
    val dropMv = (state.peakMv - state.latestMv).coerceAtLeast(0)
    val couplingActive = state.active && state.peakMv >= 4_000 && dropMv >= 1_500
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
                if (onToggleHapticRadar != null) {
                    TextButton(
                        onClick = onToggleHapticRadar,
                        contentPadding = PaddingValues(horizontal = 6.dp)
                    ) {
                        Text(
                            if (hapticRadarEnabled) "Haptic ON" else "Haptic OFF",
                            fontSize = 11.sp,
                            color = if (hapticRadarEnabled) colorScheme.primary else colorScheme.onSurfaceVariant
                        )
                    }
                }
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
            if (couplingActive) {
                Text(
                    String.format(Locale.US, "Tag coupling detected: -%.2f V drop", dropMv / 1000.0),
                    style = typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colorScheme.primary
                )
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

private enum class CursorTool(val label: String) {
    PAN("Pan"),
    SET_A("Cursor A"),
    SET_B("Cursor B")
}

/**
 * Oscilloscope-grade LF waveform plotter displaying real samples from upstream
 * `g_GraphBuffer[0..g_GraphTraceLen)` with pinch-zoom/pan, RFID bit-clock grid lines,
 * interactive A/B tap measurement cursors (Δ samples + inferred RF/N clock), and a
 * synchronized digital logic overlay from upstream `g_DemodBuffer`.
 */
@Composable
fun WaveformPlotCard(
    samples: IntArray,
    demodBits: ByteArray = ByteArray(0),
    onRefresh: () -> Unit,
    onSaveWave: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    plot: Pm3Graph? = null,
    onOpenPlot: (() -> Unit)? = null
) {
    val total = samples.size
    var zoom by remember(total) { mutableFloatStateOf(1f) }
    var panOffset by remember(total) { mutableFloatStateOf(0f) } // in samples
    var gridClock by remember { mutableIntStateOf(64) } // 0 = off, or 16/32/40/50/64 samples/bit
    var cursorTool by remember { mutableStateOf(CursorTool.PAN) }
    var cursorA by remember(total) { mutableStateOf<Int?>(null) }
    var cursorB by remember(total) { mutableStateOf<Int?>(null) }
    var showDemod by remember(demodBits.size) { mutableStateOf(demodBits.isNotEmpty()) }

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
                        else "$total samples  ·  [$startIdx..$endIdx]  ·  [$minVal..$maxVal]" +
                            if (demodBits.isNotEmpty()) "  ·  ${demodBits.size} demod bits" else "",
                        style = typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFFB5A9A1)
                    )
                }
                if (onSaveWave != null && total > 0) {
                    TextButton(
                        onClick = onSaveWave,
                        colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFF69DB7C)),
                        contentPadding = PaddingValues(horizontal = 6.dp)
                    ) { Text("Save .pm3", fontSize = 11.sp) }
                }
                if (onOpenPlot != null && total > 0) {
                    TextButton(
                        onClick = onOpenPlot,
                        colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFF69DB7C)),
                        contentPadding = PaddingValues(horizontal = 6.dp)
                    ) { Text("Full plot", fontSize = 11.sp) }
                }
                TextButton(
                    onClick = onRefresh,
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFFB693)),
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("Reload", fontSize = 11.sp) }
                TextButton(
                    onClick = onDismiss,
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFFB693)),
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("Close", fontSize = 11.sp) }
            }

            // A/B Cursor measurement readout bar
            val aIdx = cursorA
            val bIdx = cursorB
            if (aIdx != null || bIdx != null) {
                Spacer(Modifier.height(4.dp))
                val readout = when {
                    aIdx != null && bIdx != null -> WaveformCursorMath.formatMeasurement(aIdx, bIdx)
                    aIdx != null -> "Cursor A = sample $aIdx (val ${samples.getOrNull(aIdx) ?: 0})  ·  Tap Cursor B to measure Δ"
                    bIdx != null -> "Cursor B = sample $bIdx (val ${samples.getOrNull(bIdx) ?: 0})  ·  Tap Cursor A to measure Δ"
                    else -> ""
                }
                Text(
                    readout,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = Color(0xFFFFD43B)
                )
            }

            Spacer(Modifier.height(8.dp))

            if (total >= 2) {
                val dashed = remember { PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f) }
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(174.dp)
                        .pointerInput(total, cursorTool, startIdx, endIdx) {
                            detectTapGestures { offset ->
                                if (cursorTool != CursorTool.PAN && size.width > 0) {
                                    val frac = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                                    val sampleAtTap = (startIdx + frac * (endIdx - startIdx)).roundToInt()
                                        .coerceIn(0, total - 1)
                                    if (cursorTool == CursorTool.SET_A) cursorA = sampleAtTap
                                    else if (cursorTool == CursorTool.SET_B) cursorB = sampleAtTap
                                }
                            }
                        }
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
                            // the scale of the grid, cursors and demod strip
                            val x = ((i - startIdx).toFloat() / count) * w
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

                    // Draw Cursor A (Amber) & Cursor B (Cyan) with translucent span highlight
                    val xA = aIdx?.takeIf { it in startIdx..endIdx }?.let { ((it - startIdx).toFloat() / count) * w }
                    val xB = bIdx?.takeIf { it in startIdx..endIdx }?.let { ((it - startIdx).toFloat() / count) * w }
                    if (xA != null && xB != null) {
                        val left = min(xA, xB)
                        val widthSpan = abs(xB - xA)
                        drawRect(
                            color = Color(0x22FFD43B),
                            topLeft = Offset(left, 0f),
                            size = androidx.compose.ui.geometry.Size(widthSpan, h)
                        )
                    }
                    if (xA != null) {
                        drawLine(Color(0xFFFFD43B), Offset(xA, 0f), Offset(xA, h), 2.5f, pathEffect = dashed)
                    }
                    if (xB != null) {
                        drawLine(Color(0xFF66D9E8), Offset(xB, 0f), Offset(xB, h), 2.5f, pathEffect = dashed)
                    }
                }

                // Synchronized g_DemodBuffer digital bitstream logic strip
                if (showDemod && demodBits.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "DemodBuffer (${demodBits.size} bits): " +
                            demodBits.take(48).joinToString("") { if (it.toInt() != 0) "1" else "0" } +
                            if (demodBits.size > 48) "…" else "",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = Color(0xFF66D9E8)
                    )
                    val spacing = plot?.gridX ?: 0.0
                    if (spacing >= 1) {
                        val demodStart = plot?.demodStart ?: 0
                        Spacer(Modifier.height(3.dp))
                        Canvas(
                            Modifier
                                .fillMaxWidth()
                                .height(32.dp)
                        ) {
                            val w = size.width
                            val hiY = 5f
                            val loY = size.height - 5f
                            // bit i sits under samples demodStart + i * gridX, as on the desktop
                            val count = (endIdx - startIdx).coerceAtLeast(2)
                            fun x(sample: Int) = (sample - startIdx).toFloat() / count * w
                            val path = Path()
                            PlotMath.demodSegments(demodBits.size, demodStart, spacing, startIdx, endIdx)
                                .forEachIndexed { index, segment ->
                                    val y = if (demodBits[segment.bit].toInt() != 0) hiY else loY
                                    if (index == 0) path.moveTo(x(segment.from), y) else path.lineTo(x(segment.from), y)
                                    path.lineTo(x(segment.to), y)
                                }
                            drawPath(path, Color(0xFF66D9E8), style = Stroke(width = 2.0f))
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                // Cursor + Demod toolbar
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    CursorTool.entries.forEach { tool ->
                        FilterChip(
                            selected = cursorTool == tool,
                            onClick = { cursorTool = tool },
                            label = { Text(tool.label, fontSize = 11.sp) }
                        )
                    }
                    if (cursorA != null || cursorB != null) {
                        TextButton(
                            onClick = { cursorA = null; cursorB = null },
                            colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFFB693)),
                            contentPadding = PaddingValues(horizontal = 6.dp)
                        ) { Text("Clear A/B", fontSize = 11.sp) }
                    }
                    if (demodBits.isNotEmpty()) {
                        FilterChip(
                            selected = showDemod,
                            onClick = { showDemod = !showDemod },
                            label = { Text("Demod", fontSize = 11.sp) }
                        )
                    }
                }

                // Zoom + Grid toolbar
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
