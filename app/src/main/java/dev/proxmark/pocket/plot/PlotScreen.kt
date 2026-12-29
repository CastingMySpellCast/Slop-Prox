package dev.proxmark.pocket.plot

import android.graphics.Paint
import android.graphics.Typeface
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.proxmark.pocket.PocketModel
import dev.proxmark.pocket.R
import dev.proxmark.pocket.Symbol
import dev.proxmark.pocket.nativebridge.Pm3Graph
import dev.proxmark.pocket.ui.Confirm
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The colors of the desktop plot window. */
internal object PlotColors {
    val frame = Color(60, 60, 60)
    val plot = Color(0, 0, 0)
    val grid = Color(100, 100, 100)
    val graph = Color(100, 255, 100)
    val overlay = Color(255, 100, 100)
    val demod = Color(100, 100, 255)
    val markerA = Color(255, 255, 0)
    val markerB = Color(255, 0, 255)
    val markerC = Color(255, 153, 0)
    val markerD = Color(100, 209, 246)
}

private const val AXIS_WIDTH = 48
private const val OVERLAY_AXIS_WIDTH = 84

/** What a tap places and where a one finger drag goes. */
internal enum class TouchMode(val label: String) { PAN("Pan"), A("Marker A"), B("Marker B") }

/** The plot and picture windows, above whatever screen is showing. */
@Composable
fun PlotWindows(model: PocketModel) {
    val controller = model.controller
    if (controller.plot.isOpen) {
        FullScreenWindow(onDismiss = { controller.plot.close() }) {
            PlotScreen(controller.plot) { model.runTerminalCommand(it) }
        }
    }
    if (controller.gallery.shown && controller.gallery.pictures.isNotEmpty()) {
        FullScreenWindow(onDismiss = { controller.gallery.close() }) { PictureScreen(controller) }
    }
}

@Composable
internal fun FullScreenWindow(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        content = content
    )
}

@Composable
internal fun PlotScreen(plot: PlotSession, run: (String) -> Unit = {}) {
    var confirmTrim by remember { mutableStateOf<String?>(null) }
    // every way to trim, keys included, asks first: the rest of an unsaved capture is gone for good
    val act: (PlotShortcut) -> Unit = { shortcut ->
        val graph = plot.graph
        val plan = if (shortcut.action != PlotAction.TRIM || graph == null || graph.samples.isEmpty()) null
            else PlotMath.planTrim(graph, PlotMath.clamp(plot.viewport, graph.samples.size, plot.width), plot.width)
        if (plan == null) plot.perform(shortcut)
        else confirmTrim = "Keep samples ${plan.from} to ${plan.to} and remove the other " +
            "${graph!!.samples.size - (plan.to - plan.from)}? This cannot be undone. Save .pm3 first to keep " +
            "the whole capture."
    }
    val focus = remember { FocusRequester() }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var touch by rememberSaveable { mutableStateOf(TouchMode.PAN) }
    var byFive by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { handleKey(it, act) }
            .focusRequester(focus)
            .focusable()
            .testTag("plot-window"),
        color = colorScheme.surface
    ) {
        Column(Modifier.safeDrawingPadding()) {
            PlotTopBar(plot)
            PlotNotices(plot)
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val controls: @Composable (Modifier) -> Unit = { modifier ->
                    PlotControls(plot, tab, { tab = it }, touch, { touch = it }, byFive, { byFive = it }, act, modifier)
                }
                if (maxWidth > maxHeight) {
                    Row {
                        PlotArea(plot, touch, run, Modifier.weight(1f).fillMaxHeight())
                        controls(Modifier.width(260.dp).fillMaxHeight())
                    }
                } else {
                    Column {
                        PlotArea(plot, touch, run, Modifier.weight(1f).fillMaxWidth())
                        controls(Modifier.fillMaxWidth().heightIn(max = 220.dp))
                    }
                }
            }
        }
    }
    if (plot.helpShown) PlotHelp { plot.helpShown = false }
    confirmTrim?.let { text ->
        Confirm("Trim the capture?", text, "Trim", "Cancel", danger = true, onDismiss = { confirmTrim = null }) {
            confirmTrim = null
            plot.perform(PlotShortcut(PlotAction.TRIM))
        }
    }
}

private fun handleKey(event: KeyEvent, act: (PlotShortcut) -> Unit): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    val native = event.nativeKeyEvent
    val char = native.getUnicodeChar(native.metaState and AndroidKeyEvent.META_CTRL_MASK.inv())
    val shortcut = plotShortcut(native.keyCode, char, native.isShiftPressed, native.isCtrlPressed) ?: return false
    act(shortcut)
    return true
}

@Composable
private fun PlotTopBar(plot: PlotSession) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = { plot.close() }) { Symbol(R.drawable.ic_close, "Close plot") }
        Text("Plot", Modifier.weight(1f), style = typography.titleMedium)
        TextButton(onClick = { plot.save("plot_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())) }) {
            Text("Save .pm3")
        }
        TextButton(onClick = { plot.perform(PlotShortcut(PlotAction.HELP)) }) { Text("Help") }
    }
}

@Composable
private fun PlotNotices(plot: PlotSession) {
    plot.message?.let { message ->
        Text(
            message.text,
            Modifier
                .fillMaxWidth()
                .clickable { plot.message = null }
                .padding(horizontal = 12.dp, vertical = 2.dp),
            style = typography.bodySmall,
            color = if (message.error) colorScheme.error else colorScheme.onSurfaceVariant
        )
    }
    if (plot.waiting && plot.pending > 0) {
        Text(
            "${plot.pending} change(s) waiting for the running command to finish.",
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
            style = typography.bodySmall,
            color = colorScheme.tertiary
        )
    }
}

@Composable
private fun PlotArea(plot: PlotSession, touch: TouchMode, run: (String) -> Unit, modifier: Modifier) {
    val graph = plot.graph?.takeIf { it.samples.isNotEmpty() }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current.density
    val axis = if (graph?.overlaysOn == true) OVERLAY_AXIS_WIDTH else AXIS_WIDTH
    val width = (size.width / density - axis).toInt().coerceAtLeast(1)
    val height = (size.height / density).toInt().coerceAtLeast(1)
    val view = graph?.let { PlotMath.clamp(plot.viewport, it.samples.size, width) } ?: plot.viewport
    SideEffect {
        if (size != IntSize.Zero) {
            plot.width = width
            if (graph != null && view != plot.viewport) plot.show(view)
        }
    }

    Column(modifier) {
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(PlotColors.frame)
                .onSizeChanged { size = it }
        ) {
            if (graph == null) {
                Column(Modifier.align(Alignment.Center).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "No signal captured yet. Put a tag on the antenna and read it, or open a saved trace " +
                            "from the terminal with data load.",
                        color = Color.White,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = { run("lf read") }) { Text("Read a 125 kHz tag") }
                    OutlinedButton(
                        onClick = { run("hw tune") },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
                    ) { Text("Check the antennas") }
                }
            } else {
                PlotCanvas(plot, graph, view, width, height, axis, touch)
            }
        }
        if (graph != null) {
            val startMax = PlotMath.startMax(graph.samples.size, view.zoom, width)
            if (startMax > 0) {
                Slider(
                    value = view.start.toFloat().coerceIn(0f, startMax.toFloat()),
                    onValueChange = { plot.scrollTo(it.roundToInt()) },
                    valueRange = 0f..startMax.toFloat(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(32.dp)
                        .padding(horizontal = 8.dp)
                        .semantics { contentDescription = "Plot scroll position" }
                )
            }
            PlotInfo(plot, graph, view, width)
        }
    }
}

@Composable
private fun PlotCanvas(
    plot: PlotSession,
    graph: Pm3Graph,
    view: PlotViewport,
    width: Int,
    height: Int,
    axis: Int,
    touch: TouchMode
) {
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE } }
    Canvas(
        Modifier
            .fillMaxSize()
            .testTag("plot-canvas")
            .semantics { contentDescription = "Plot of ${graph.samples.size} samples" }
            .pointerInput(plot, axis) { mouseInput(plot, axis) }
            .pointerInput(plot, axis, touch) { dragInput(plot, axis, touch) }
    ) {
        drawPlot(graph, view, width, height, axis, paint)
    }
}

// a mouse works as on the desktop: left and right set the markers, the wheel scrolls
private suspend fun PointerInputScope.mouseInput(plot: PlotSession, axis: Int) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull() ?: continue
            if (change.type != PointerType.Mouse) continue
            val x = change.position.x / density - axis
            when (event.type) {
                PointerEventType.Scroll -> {
                    val delta = change.scrollDelta
                    val zoom = event.keyboardModifiers.isShiftPressed || event.keyboardModifiers.isCtrlPressed
                    plot.wheel(if (delta.y != 0f) delta.y else delta.x, x, zoom)
                    change.consume()
                }
                PointerEventType.Press, PointerEventType.Move -> {
                    if (event.buttons.isSecondaryPressed) {
                        plot.placeMarker(1, x)
                        change.consume()
                    } else if (event.buttons.isPrimaryPressed) {
                        plot.placeMarker(0, x)
                        change.consume()
                    }
                }
                PointerEventType.Release -> change.consume()
                else -> {}
            }
        }
    }
}

// A tap places a marker, a long press B; one finger scrolls (or drags a marker), two pinch and scroll.
// The long press counts only when the finger is lifted where it went down, not before a drag.
private suspend fun PointerInputScope.dragInput(plot: PlotSession, axis: Int, touch: TouchMode) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (down.type == PointerType.Mouse) return@awaitEachGesture
        var moving = false
        var travel = Offset.Zero
        var spread = 1f
        var zoom = plot.viewport.zoom
        // the sample under the middle of the fingers, which stays there
        var anchor = 0.0
        var fingers = 0
        var most = 1
        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.count { it.pressed }
            most = max(most, pressed)
            if (event.changes.any { it.isConsumed }) break
            if (pressed == 0) {
                if (!moving && most == 1) {
                    val up = event.changes.first()
                    val long = up.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis
                    plot.placeMarker(if (long || touch == TouchMode.B) 1 else 0, up.position.x / density - axis)
                }
                break
            }
            if (!moving) {
                travel += event.calculatePan()
                spread *= event.calculateZoom()
                val pinch = abs(1 - spread) * event.calculateCentroidSize(useCurrent = false)
                if (travel.getDistance() < viewConfiguration.touchSlop && pinch < viewConfiguration.touchSlop) continue
                moving = true
            }
            val x = event.calculateCentroid().x / density - axis
            // the finger left over from a pinch scrolls: it must not drag a marker to where it happens to be
            if (pressed == 1 && most == 1 && touch != TouchMode.PAN) {
                plot.placeMarker(if (touch == TouchMode.A) 0 else 1, x)
                fingers = 0
            } else {
                if (pressed != fingers) {
                    fingers = pressed
                    zoom = plot.viewport.zoom
                    anchor = plot.viewport.start + x / zoom
                }
                zoom = (zoom * event.calculateZoom()).coerceIn(MIN_ZOOM, ZOOM_LIMIT.toDouble())
                plot.gestureTo(anchor - x / zoom, zoom)
            }
            event.changes.forEach { if (it.positionChanged()) it.consume() }
        }
    }
}

/** Draws like Plot::paintEvent, one logical pixel there is one dp here. */
private fun DrawScope.drawPlot(
    graph: Pm3Graph,
    view: PlotViewport,
    width: Int,
    height: Int,
    axis: Int,
    paint: Paint
) {
    val dp = density
    val left = axis * dp
    val bottom = height * dp
    fun px(column: Int) = left + column * dp
    drawRect(PlotColors.frame)
    drawRect(PlotColors.plot, Offset(left, 0f), Size(width * dp, bottom))

    val length = graph.samples.size
    val stop = PlotMath.stop(length, view, width)
    val scaleMax = PlotMath.scaleMax(graph.samples, view.start, stop)
    val overlayMax = if (graph.overlaysOn) PlotMath.scaleMax(graph.overlay, view.start, stop) else 0

    clipRect(left = left, top = 0f, right = left + width * dp, bottom = bottom) {
        val middle = (height - 1) / 2 * dp
        drawLine(PlotColors.grid, Offset(left, middle), Offset(px(width), middle), dp)
        for (column in PlotMath.gridColumns(graph, view, width)) {
            drawLine(PlotColors.grid, Offset(px(column), 0f), Offset(px(column), bottom), dp)
        }
        for (row in PlotMath.gridRows(graph, scaleMax, height)) {
            drawLine(PlotColors.grid, Offset(left, row * dp), Offset(px(width), row * dp), dp)
        }

        drawTrace(graph.samples, view, stop, scaleMax, height, PlotColors.graph, left)
        if (PlotMath.demodVisible(graph)) drawDemod(graph, view, width, height, left, paint)
        if (graph.overlaysOn) drawTrace(graph.overlay, view, stop, overlayMax, height, PlotColors.overlay, left)

        fun marker(position: Int, color: Color, label: String = "") {
            val column = PlotMath.markerColumn(position, length, view, width) ?: return
            drawLine(color, Offset(px(column), 0f), Offset(px(column), bottom), dp)
            if (label.isNotEmpty()) drawText(label, px(column + 1), 12 * dp, color, paint)
        }
        for ((position, label) in graph.tempMarkers) marker(position, PlotColors.grid, label)
        marker(graph.markerA, PlotColors.markerA)
        marker(graph.markerB, PlotColors.markerB)
        marker(graph.markerC, PlotColors.markerC)
        marker(graph.markerD, PlotColors.markerD)
    }

    drawAxis(5, scaleMax, height, PlotColors.graph, paint)
    if (graph.overlaysOn) drawAxis(44, overlayMax, height, PlotColors.overlay, paint)
}

private fun DrawScope.drawText(text: String, x: Float, baseline: Float, color: Color, paint: Paint) {
    paint.color = color.toArgb()
    paint.textSize = 10.5f * density
    drawContext.canvas.nativeCanvas.drawText(text, x, baseline, paint)
}

private fun DrawScope.drawSquare(x: Float, y: Float, color: Color) {
    drawRect(color, Offset(x - 3 * density, y - 3 * density), Size(7 * density, 7 * density))
}

private fun DrawScope.drawTrace(
    values: IntArray,
    view: PlotViewport,
    stop: Int,
    scaleMax: Int,
    height: Int,
    color: Color,
    left: Float
) {
    val dp = density
    val end = min(stop, values.size)
    if (view.start >= end) return
    // far off values are clipped anyway, keep the path coordinates small
    fun py(v: Int) = PlotMath.y(v, scaleMax, height).coerceIn(-height, 2 * height) * dp
    val path = Path()
    var i = view.start
    while (i < end) {
        val column = PlotMath.x(i, view)
        val x = left + column * dp
        val first = values[i]
        var low = first
        var high = first
        var last = first
        var next = i + 1
        // zoomed out, one column covers many samples: draw their range
        while (next < end && PlotMath.x(next, view) == column) {
            last = values[next]
            low = min(low, last)
            high = max(high, last)
            next++
        }
        if (i == view.start) path.moveTo(x, py(first)) else path.lineTo(x, py(first))
        if (low != high) {
            path.lineTo(x, py(high))
            path.lineTo(x, py(low))
            path.lineTo(x, py(last))
        }
        i = next
    }
    drawPath(path, color, style = Stroke(width = dp))
    if (view.zoom > 10) {
        // the desktop marks samples in green, the overlay's too
        for (index in view.start until end) {
            drawSquare(left + PlotMath.x(index, view) * dp, py(values[index]), PlotColors.graph)
        }
    }
}

private fun DrawScope.drawDemod(
    graph: Pm3Graph,
    view: PlotViewport,
    width: Int,
    height: Int,
    left: Float,
    paint: Paint
) {
    val dp = density
    val segments = PlotMath.demodSegments(
        graph.demod.size, graph.demodStart, graph.gridX, view.start, PlotMath.screenEnd(view, width)
    )
    if (segments.isEmpty()) return
    val path = Path()
    val labels = graph.gridX.toInt() * view.zoom >= 6
    for ((n, segment) in segments.withIndex()) {
        val value = graph.demod[segment.bit].toInt() and 0xff
        val row = PlotMath.y(PlotMath.demodValue(graph.demod[segment.bit]), PlotMath.DEMOD_SCALE, height)
        val y = row.coerceIn(-height, 2 * height) * dp
        val x = left + PlotMath.x(segment.from, view) * dp
        if (n == 0) path.moveTo(x, y) else path.lineTo(x, y)
        path.lineTo(left + PlotMath.x(segment.to - 1, view) * dp, y)
        if (labels && segment.label < segment.to) {
            val labelX = left + (PlotMath.x(segment.label, view) - 8) * dp
            drawText(value.toString(), labelX, (row + if (value > 0) 18 else -6) * dp, PlotColors.demod, paint)
        }
        if (view.zoom > 10) {
            for (index in segment.from until segment.to) {
                drawSquare(left + PlotMath.x(index, view) * dp, y, PlotColors.demod)
            }
        }
    }
    drawPath(path, PlotColors.demod, style = Stroke(width = dp))
}

private fun DrawScope.drawAxis(column: Int, scaleMax: Int, height: Int, color: Color, paint: Paint) {
    val dp = density
    val x = column * dp
    drawLine(color, Offset(x, 0f), Offset(x, (height - 1) * dp), dp)
    for (tick in PlotMath.axisTicks(scaleMax, height)) {
        for ((value, offset) in listOf(tick to 7, -tick to 5)) {
            val row = PlotMath.y(value, scaleMax, height)
            drawLine(color, Offset(x - 5 * dp, row * dp), Offset(x + 5 * dp, row * dp), dp)
            drawText(value.toString(), x + 7 * dp, (row + offset) * dp, color, paint)
        }
    }
}

/** The text the desktop writes under the plot. */
@Composable
private fun PlotInfo(plot: PlotSession, graph: Pm3Graph, view: PlotViewport, width: Int) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(PlotColors.frame)
            .height(100.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .testTag("plot-info")
    ) {
        for (line in PlotMath.infoLines(graph, view, width, plot.operationValue(graph.markerA))) {
            val color = when (line.role) {
                InfoRole.GRAPH -> PlotColors.graph
                InfoRole.OVERLAY -> PlotColors.overlay
                InfoRole.TEXT -> Color.White
            }
            Text(line.text, color = color, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp)
        }
    }
}

@Composable
private fun PlotControls(
    plot: PlotSession,
    tab: Int,
    onTab: (Int) -> Unit,
    touch: TouchMode,
    onTouch: (TouchMode) -> Unit,
    byFive: Boolean,
    onByFive: (Boolean) -> Unit,
    act: (PlotShortcut) -> Unit,
    modifier: Modifier
) {
    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf("View", "Markers", "Edit", "Sliders").forEachIndexed { index, name ->
                FilterChip(selected = tab == index, onClick = { onTab(index) }, label = { Text(name) })
            }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 8.dp)
        ) {
            when (tab) {
                0 -> ViewControls(plot)
                1 -> MarkerControls(plot, touch, onTouch, byFive, onByFive)
                2 -> EditControls(byFive, onByFive, act)
                else -> SliderControls(plot)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Buttons(content: @Composable () -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) { content() }
}

@Composable
private fun Action(label: String, description: String? = null, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = if (description == null) Modifier else Modifier.semantics { contentDescription = description },
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
    ) { Text(label, fontSize = 12.sp) }
}

@Composable
private fun ViewControls(plot: PlotSession) {
    fun press(action: PlotAction) = plot.perform(PlotShortcut(action))
    Buttons {
        Action("Zoom −") { plot.zoomStep(false) }
        Action("Zoom +") { plot.zoomStep(true) }
        Action("Home") { press(PlotAction.HOME) }
        Action("End") { press(PlotAction.END) }
        Action("◀ Page", "Page left") { press(PlotAction.PAGE_UP) }
        Action("Page ▶", "Page right") { press(PlotAction.PAGE_DOWN) }
        Action("◀", "Move left") { press(PlotAction.MOVE_LEFT) }
        Action("▶", "Move right") { press(PlotAction.MOVE_RIGHT) }
        Action("Grid (G)") { press(PlotAction.TOGGLE_GRID) }
        Action("Lock (L)") { press(PlotAction.TOGGLE_LOCK) }
    }
}

@Composable
private fun MarkerControls(
    plot: PlotSession,
    touch: TouchMode,
    onTouch: (TouchMode) -> Unit,
    byFive: Boolean,
    onByFive: (Boolean) -> Unit
) {
    fun press(action: PlotAction, shift: Boolean = false) = plot.perform(PlotShortcut(action, shift, byFive))
    Text("Tap places a marker, long press places B. A drag does:", style = typography.labelSmall)
    Buttons {
        TouchMode.entries.forEach { mode ->
            FilterChip(selected = touch == mode, onClick = { onTouch(mode) }, label = { Text(mode.label) })
        }
    }
    Buttons {
        Action("A ◀", "Move marker A left") { press(PlotAction.A_LEFT) }
        Action("A ▶", "Move marker A right") { press(PlotAction.A_RIGHT) }
        Action("B ◀", "Move marker B left") { press(PlotAction.B_LEFT) }
        Action("B ▶", "Move marker B right") { press(PlotAction.B_RIGHT) }
        FilterChip(selected = byFive, onClick = { onByFive(!byFive) }, label = { Text("×5") })
    }
    Buttons {
        Action("Zoom in at A") { plot.perform(PlotShortcut(PlotAction.ZOOM_IN)) }
        Action("Zoom out at A") { plot.perform(PlotShortcut(PlotAction.ZOOM_OUT)) }
        Action("Zoom in at B") { plot.perform(PlotShortcut(PlotAction.ZOOM_IN, shift = true)) }
        Action("Zoom out at B") { plot.perform(PlotShortcut(PlotAction.ZOOM_OUT, shift = true)) }
        Action("Clear markers") { plot.clearMarkers() }
    }
}

@Composable
private fun EditControls(byFive: Boolean, onByFive: (Boolean) -> Unit, act: (PlotShortcut) -> Unit) {
    val step = if (byFive) 5 else 1
    fun press(action: PlotAction) = act(PlotShortcut(action, ctrl = byFive))
    Buttons {
        Action("Trim (T)") { press(PlotAction.TRIM) }
        Action("Demod ◀", "Move demodulation left") { press(PlotAction.DEMOD_LEFT) }
        Action("Demod ▶", "Move demodulation right") { press(PlotAction.DEMOD_RIGHT) }
    }
    Text("Change the sample at marker A:", style = typography.labelSmall)
    Buttons {
        Action("Graph +$step") { press(PlotAction.GRAPH_UP) }
        Action("Graph −$step") { press(PlotAction.GRAPH_DOWN) }
        Action("Op +$step") { press(PlotAction.OP_UP) }
        Action("Op −$step") { press(PlotAction.OP_DOWN) }
        FilterChip(selected = byFive, onClick = { onByFive(!byFive) }, label = { Text("×5") })
    }
}

/** The desktop's slider window, which applies each change right away. */
@Composable
private fun SliderControls(plot: PlotSession) {
    SliderRow("Autocorrelate window", plot.autocorrWindow, PlotSession.AUTOCORR_RANGE) { plot.autocorrelate(it) }
    SliderRow("AskEdge jump threshold", plot.edgeThreshold, PlotSession.EDGE_RANGE) { plot.askEdge(it) }
    SliderRow("Dirthreshold up", plot.thresholdUp, PlotSession.UP_RANGE) { plot.directionalThreshold(it, plot.thresholdDown) }
    SliderRow("Dirthreshold down", plot.thresholdDown, PlotSession.DOWN_RANGE) { plot.directionalThreshold(plot.thresholdUp, it) }
    Buttons {
        Action("Apply") { plot.applyOverlay() }
        Action("Overlay off") { plot.overlayOff() }
    }
}

@Composable
private fun SliderRow(label: String, value: Int, range: IntRange, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("$label: $value", Modifier.weight(1f), style = typography.labelMedium)
        Action("−", "$label down") { onChange((value - 1).coerceIn(range)) }
        Action("+", "$label up") { onChange((value + 1).coerceIn(range)) }
    }
    Slider(
        value = value.toFloat(),
        onValueChange = {
            val next = it.roundToInt()
            if (next != value) onChange(next)
        },
        valueRange = range.first.toFloat()..range.last.toFloat(),
        modifier = Modifier.fillMaxWidth().height(36.dp).semantics { contentDescription = label }
    )
}

private val PLOT_HELP = listOf(
    "Home / End" to "Move to the start or end of the graph",
    "Left / Right" to "Move left or right, with Ctrl by one sample, with Shift by one window",
    "PgUp / PgDn" to "Move left or right by one window",
    "Mouse wheel" to "Move left or right, with Shift or Ctrl zoom at the pointer",
    "Down / Up" to "Zoom in or out around the yellow marker, with Ctrl in smaller steps, with Shift around the purple one",
    "t" to "Trim to the markers, or to the window when one is unset",
    "g" to "Toggle the grid and demodulation",
    "l" to "Lock or unlock the grid to the samples",
    "< / >" to "Move the demodulation left or right",
    "Left / right click" to "Set the yellow or purple marker",
    "[ / ]" to "Move the yellow marker by one sample, with Ctrl by 5",
    "{ / }" to "Move the purple marker by one sample, with Ctrl by 5",
    "= / -" to "Add or subtract 1 at the yellow marker in the operation buffer, with Ctrl 5",
    "+ / _" to "Add or subtract 1 at the yellow marker in the graph, with Ctrl 5",
    "h" to "Show this help",
    "q" to "Close the plot window",
    "Tap / long press" to "Set the yellow or purple marker",
    "Drag / pinch" to "Scroll or zoom, or drag a marker in a marker mode"
)

@Composable
private fun PlotHelp(onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
        title = { Text("Plot keys and gestures") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for ((keys, action) in PLOT_HELP) {
                    Row(Modifier.padding(vertical = 3.dp)) {
                        Text(keys, Modifier.width(112.dp), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        Text(action, style = typography.bodySmall)
                    }
                }
            }
        }
    )
}
