package dev.proxmark.pocket.plot

import android.view.KeyEvent
import dev.proxmark.pocket.nativebridge.Pm3Graph
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// zoom steps and limits of the desktop plot window (client/src/proxguiqt.cpp)
internal const val ZOOM_STEP = 1.189207
internal const val ZOOM_LIMIT = 32
internal const val MIN_ZOOM = 1.0 / ZOOM_LIMIT

/** Where the plot window is scrolled and zoomed, the desktop's GraphStart and friends. */
data class PlotViewport(
    val start: Int = 0,
    /** Logical (dp) pixels per sample. */
    val zoom: Double = 1.0,
    /** Where the window was when the grid was last unlocked. */
    val unlockStart: Int = 0,
    /** Set by the L key, null follows the client. */
    val locked: Boolean? = null,
    val offsetShift: Double = 0.0
)

/** The numbers under the plot for one trace, over the visible samples. */
data class TraceStats(val max: Int, val min: Int, val mean: Long, val visible: Int, val total: Int) {
    override fun toString() = "max=$max  min=$min  mean=$mean  n=$visible/$total"
}

/** One demodulated bit on the plot, drawn over samples `from until to` and labelled at `label`. */
data class DemodSegment(val bit: Int, val from: Int, val to: Int, val label: Int)

/** What the T key cuts the graph to, and the zoom that shows it. */
data class TrimPlan(val from: Int, val to: Int, val zoom: Double)

/** What a line under the plot is about, which gives it its colour. */
enum class InfoRole { GRAPH, OVERLAY, TEXT }

data class InfoLine(val text: String, val role: InfoRole)

/**
 * The arithmetic of the desktop plot window. Widths and heights are those of the
 * plot area, without the y axes, in logical pixels.
 */
object PlotMath {
    /** The demodulated bits are drawn at -100 and 100 on an axis of their own, this tall. */
    const val DEMOD_SCALE = 106

    fun pageWidth(zoom: Double, width: Int): Int = (width / zoom).toInt()

    /** The furthest the window scrolls, the last samples stay 40 px short of the right edge. */
    fun startMax(length: Int, zoom: Double, width: Int): Int {
        if (length == 0 || width < 41) return 0
        val room = ((width - 41) / zoom).toInt()
        return if (length >= room) length - room else 0
    }

    fun clamp(view: PlotViewport, length: Int, width: Int): PlotViewport {
        if (length == 0) return view
        val limit = startMax(length, view.zoom, width)
        return if (view.start in 0..limit) view else view.copy(start = view.start.coerceIn(0, limit))
    }

    /** Column of sample [index], counted from the left of the plot area. */
    fun x(index: Int, view: PlotViewport): Int = ((index - view.start) * view.zoom).toInt()

    /** First sample right of the plot area, whether or not the trace reaches it. */
    fun screenEnd(view: PlotViewport, width: Int): Int {
        val right = width - 1
        if (right <= 0) return view.start
        var n = (right / view.zoom).toInt()
        while ((n * view.zoom).toInt() < right) n++
        while (n > 0 && ((n - 1) * view.zoom).toInt() >= right) n--
        return view.start + n
    }

    /** First sample that is not drawn, the desktop's GraphStop. */
    fun stop(length: Int, view: PlotViewport, width: Int): Int = min(length, screenEnd(view, width))

    /** The value at the top of an autoscaled y axis. */
    fun scaleMax(values: IntArray, from: Int, to: Int): Int {
        var largest = 0L
        for (i in max(from, 0) until min(to, values.size)) largest = max(largest, abs(values[i].toLong()))
        return (largest * 1.25 + 1).toInt()
    }

    /** Row of value [v] in a plot [height] tall. */
    fun y(v: Int, scaleMax: Int, height: Int): Int {
        val half = (height - 1) / 2
        return (-(half.toLong() * v) / (if (scaleMax == 0) 1 else scaleMax) + half).toInt()
    }

    fun stats(values: IntArray, from: Int, to: Int): TraceStats? {
        val end = min(to, values.size)
        if (from < 0 || from >= end) return null
        var low = values[from]
        var high = low
        var sum = 0L
        for (i in from until end) {
            val v = values[i]
            if (v < low) low = v
            if (v > high) high = v
            sum += v
        }
        return TraceStats(high, low, sum / (end - from), end - from, values.size)
    }

    /** The values labelled on a y axis, each also labelled negated. */
    fun axisTicks(scaleMax: Int, height: Int): List<Int> {
        val step = (scaleMax - scaleMax % 10) / 5
        val ticks = mutableListOf<Int>()
        var last = 65535
        var v = step
        var n = 0
        while (n < 20 && y(v, scaleMax, height) > 0) {
            val row = y(v, scaleMax, height)
            if (last - row >= 40) {
                ticks.add(v)
                last = row
            }
            v += step
            n++
        }
        return ticks
    }

    fun locked(graph: Pm3Graph, view: PlotViewport): Boolean = view.locked ?: graph.gridLocked

    /** Columns of the vertical grid lines. */
    fun gridColumns(graph: Pm3Graph, view: PlotViewport, width: Int): List<Int> {
        val spacing = graph.gridX
        if (spacing <= 0 || spacing * view.zoom <= 1) return emptyList()
        var offset = graph.gridOffset + view.offsetShift
        if (locked(graph, view)) {
            offset += spacing - view.start % spacing
        } else if (view.start > 0) {
            offset = spacing - (view.start - offset) % spacing + view.start - view.unlockStart
        }
        offset %= spacing
        if (offset < 0) offset += spacing
        val columns = mutableListOf<Int>()
        var at = offset * view.zoom
        while (at < width) {
            columns.add(at.toInt())
            at += spacing * view.zoom
        }
        return columns
    }

    /** Rows of the horizontal grid lines, which only come with a vertical grid. */
    fun gridRows(graph: Pm3Graph, scaleMax: Int, height: Int): List<Int> {
        val step = graph.gridY.toInt()
        if (graph.gridX <= 0 || step <= 0) return emptyList()
        val rows = mutableListOf<Int>()
        var v = 0
        while (rows.size < 1024 && y(v, scaleMax, height) > 0) {
            rows.add(y(v, scaleMax, height))
            rows.add(y(-v, scaleMax, height))
            v += step
        }
        return rows
    }

    /** The desktop draws demodulated bits only with a grid and more than eight of them. */
    fun demodVisible(graph: Pm3Graph): Boolean = graph.demod.size > 8 && graph.gridX > 0

    /** The height a demodulated value is drawn at, on the axis [DEMOD_SCALE] tall. */
    fun demodValue(bit: Byte): Int = (bit.toInt() and 0xff) * 200 - 100

    /**
     * The bits to draw over samples `from until to`, cell by cell as the desktop's
     * PlotDemod does: bit i covers `start + i * spacing` onwards, the first bit on
     * the plot is cut at its left edge, and the cells are whole samples even when
     * the grid is not.
     */
    fun demodSegments(count: Int, start: Int, spacing: Double, from: Int, to: Int): List<DemodSegment> {
        val grid = spacing.toInt()
        if (grid < 1 || from >= to) return emptyList()
        var bit: Int
        var position: Long
        var width: Long
        if (start >= 0) {
            position = max(from, start).toLong()
            val first = grid - max(from - start, 0)
            bit = if (position > start) ((position - start + (spacing - 1)) / spacing).toInt() - 1 else 0
            width = (first + bit * spacing).toLong()
        } else {
            // trim and '<' can move the start left of the data: bit i stays at start + i * grid
            bit = if (from > start) (from - start) / grid else 0
            position = start + bit.toLong() * grid
            width = grid.toLong()
        }
        val segments = mutableListOf<DemodSegment>()
        while (bit < count && position < to) {
            val end = position + width
            val first = max(position, from.toLong())
            if (width > 0 && end > first) {
                val label = first + (end - first) / 2
                segments.add(DemodSegment(bit, first.toInt(), min(end, to.toLong()).toInt(), label.toInt()))
            }
            position = end
            width = grid.toLong()
            bit++
        }
        return segments
    }

    /** The column a marker's line is drawn at, null when the desktop would not draw it. */
    fun markerColumn(position: Int, length: Int, view: PlotViewport, width: Int): Int? {
        val at = if (position < 0 || position > length) 0 else position
        if (at <= view.start) return null
        return x(at, view).takeIf { it < width - 1 }
    }

    /** The sample under a click or tap at column [x], clamped like the desktop's marker placement. */
    fun sampleAt(x: Float, view: PlotViewport, length: Int, width: Int): Int {
        val sample = (x / view.zoom).toInt() + view.start
        val stop = stop(length, view, width)
        return when {
            sample > length -> 0
            sample < view.start -> view.start
            sample > stop -> stop
            else -> sample
        }
    }

    /** Zooms by [factor] keeping sample [ref] in place, refused past the zoom limits. */
    fun zoom(view: PlotViewport, factor: Double, ref: Int): PlotViewport {
        val zoom = view.zoom * factor
        if (factor >= 1 && zoom > ZOOM_LIMIT || factor < 1 && zoom < MIN_ZOOM) return view
        var start = view.start
        if (ref > start) {
            val distance = (ref - start).toDouble()
            start = if (factor >= 1) {
                (start + (distance - distance / factor)).toInt()
            } else {
                max(start - (distance / factor - distance), 0.0).toInt()
            }
        }
        return view.copy(start = start, zoom = zoom)
    }

    /** The desktop's Move: at very high zoom the keys step one sample. */
    fun move(view: PlotViewport, offset: Int, length: Int): PlotViewport {
        if (length == 0 || offset == 0) return view
        val step = if (view.zoom < 20) offset else if (offset > 0) 1 else -1
        return view.copy(start = max(view.start + step, 0))
    }

    /** How far Left and Right move: whole grid cells of a page with Shift, one sample with Ctrl. */
    fun step(graph: Pm3Graph, view: PlotViewport, width: Int, shift: Boolean, ctrl: Boolean): Int {
        val page = pageWidth(view.zoom, width)
        return when {
            shift -> if (graph.gridX != 0.0) (page - page % graph.gridX).toInt() else page
            ctrl -> 1
            else -> (ZOOM_LIMIT / view.zoom).toInt()
        }
    }

    /** The desktop's Trim: between markers A and B, or to the visible samples when one is unset. */
    fun planTrim(graph: Pm3Graph, view: PlotViewport, width: Int): TrimPlan? {
        val length = graph.samples.size
        val stop = stop(length, view, width)
        var zoom = view.zoom
        val from: Int
        val to: Int
        if (graph.markerA == 0 || graph.markerB == 0) {
            from = view.start
            to = stop
        } else {
            from = min(graph.markerA, graph.markerB)
            to = min(max(graph.markerA, graph.markerB), length)
            if (to <= from) return null
            // the selection fills the window, in whole zoom steps
            val target = zoom * (stop - view.start) / (to - from)
            while (zoom < target) zoom *= ZOOM_STEP
            zoom /= ZOOM_STEP
        }
        return if (from >= 0 && to > from && to <= length) TrimPlan(from, to, zoom) else null
    }

    /**
     * The '[' ']' and '{' '}' keys: moves a marker by [delta]. The yellow one
     * ([follow]) takes the window along when it leaves it.
     */
    fun nudge(
        marker: Int,
        delta: Int,
        follow: Boolean,
        view: PlotViewport,
        length: Int,
        width: Int
    ): Pair<Int, PlotViewport> {
        var position = max(marker + delta, 0)
        var next = view
        if (follow && (position >= stop(length, view, width) || position <= view.start)) {
            val half = pageWidth(view.zoom, width) / 2
            val start = if (delta > 0 && position + half >= length) length - half else position - half
            next = view.copy(start = max(start, 0))
        }
        position = if (delta < 0) max(position, next.start) else min(position, length)
        return position to next
    }

    /** "@0..751  dt=64 [0.51 ms]  zoom=1.000", the green line of the desktop window. */
    fun statusText(graph: Pm3Graph, view: PlotViewport, stop: Int): String {
        val dt = graph.markerB - graph.markerA
        val scaled = when {
            graph.cursorScale == 1.0 -> ""
            graph.cursorUnit.isEmpty() -> String.format(Locale.US, "[%2.2f] ", dt / graph.cursorScale)
            else -> String.format(Locale.US, "[%2.2f %s] ", dt / graph.cursorScale, graph.cursorUnit)
        }
        return String.format(Locale.US, "@%d..%d  dt=%d %s zoom=%2.3f", view.start, stop, dt, scaled, view.zoom)
    }

    fun gridText(graph: Pm3Graph, view: PlotViewport): String? {
        if (graph.gridX <= 0) return null
        return String.format(
            Locale.US, "GridX=%f  GridY=%f (%s) GridXoffset=%f",
            graph.defaultGridX, graph.defaultGridY,
            if (locked(graph, view)) "Locked" else "Unlocked",
            graph.gridOffset + view.offsetShift
        )
    }

    /**
     * The text under the plot, in the order the desktop writes it. [operation] is
     * the operation buffer's value at marker A when the app changed it.
     */
    fun infoLines(graph: Pm3Graph, view: PlotViewport, width: Int, operation: Int? = null): List<InfoLine> {
        val stop = stop(graph.samples.size, view, width)
        val lines = mutableListOf<InfoLine>()
        fun add(text: String?, role: InfoRole) {
            if (text != null) lines.add(InfoLine(text, role))
        }
        add(stats(graph.samples, view.start, stop)?.toString(), InfoRole.GRAPH)
        if (graph.overlaysOn) add(stats(graph.overlay, view.start, stop)?.toString(), InfoRole.OVERLAY)
        add(statusText(graph, view, stop), InfoRole.GRAPH)
        add(gridText(graph, view), InfoRole.TEXT)
        add(markerText("A", graph.markerA, graph, operation), InfoRole.TEXT)
        add(markerText("B", graph.markerB, graph), InfoRole.TEXT)
        add(markerText("C", graph.markerC, graph), InfoRole.TEXT)
        add(markerText("D", graph.markerD, graph), InfoRole.TEXT)
        return lines
    }

    /**
     * "MarkerA={Pos=10 Val=5} (+1)", null for an unset marker. Only the yellow one
     * shows how far [operation], the operation buffer value, is from the graph.
     */
    fun markerText(name: String, position: Int, graph: Pm3Graph, operation: Int? = null): String? {
        if (position <= 0) return null
        val value = graph.samples.getOrNull(position)
        val text = "Marker$name={Pos=$position" + (value?.let { " Val=$it" } ?: "") + "}"
        if (name != "A" || value == null) return text
        val difference = (operation ?: value) - value
        return "$text (${if (difference >= 0) "+" else "-"}${abs(difference)})"
    }
}

/** What the keys of the desktop plot window do. */
enum class PlotAction {
    ZOOM_IN, ZOOM_OUT, MOVE_RIGHT, MOVE_LEFT, DEMOD_RIGHT, DEMOD_LEFT, TOGGLE_GRID, HELP,
    TOGGLE_LOCK, CLOSE, TRIM, HOME, END, PAGE_UP, PAGE_DOWN, OP_UP, OP_DOWN, GRAPH_UP,
    GRAPH_DOWN, A_LEFT, A_RIGHT, B_LEFT, B_RIGHT
}

data class PlotShortcut(val action: PlotAction, val shift: Boolean = false, val ctrl: Boolean = false)

/**
 * The keys of Plot::keyPressEvent. [char] is the character typed with Ctrl left
 * out of the modifiers, as symbols sit on different keys on different layouts.
 */
fun plotShortcut(keyCode: Int, char: Int, shift: Boolean, ctrl: Boolean): PlotShortcut? {
    val action = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_DOWN -> PlotAction.ZOOM_IN
        KeyEvent.KEYCODE_DPAD_UP -> PlotAction.ZOOM_OUT
        KeyEvent.KEYCODE_DPAD_RIGHT -> PlotAction.MOVE_RIGHT
        KeyEvent.KEYCODE_DPAD_LEFT -> PlotAction.MOVE_LEFT
        KeyEvent.KEYCODE_MOVE_HOME -> PlotAction.HOME
        KeyEvent.KEYCODE_MOVE_END -> PlotAction.END
        KeyEvent.KEYCODE_PAGE_UP -> PlotAction.PAGE_UP
        KeyEvent.KEYCODE_PAGE_DOWN -> PlotAction.PAGE_DOWN
        KeyEvent.KEYCODE_G -> PlotAction.TOGGLE_GRID
        KeyEvent.KEYCODE_H -> PlotAction.HELP
        KeyEvent.KEYCODE_L -> PlotAction.TOGGLE_LOCK
        KeyEvent.KEYCODE_Q -> PlotAction.CLOSE
        KeyEvent.KEYCODE_T -> PlotAction.TRIM
        else -> when (char) {
            '>'.code -> PlotAction.DEMOD_RIGHT
            '<'.code -> PlotAction.DEMOD_LEFT
            '='.code -> PlotAction.OP_UP
            '-'.code -> PlotAction.OP_DOWN
            '+'.code -> PlotAction.GRAPH_UP
            '_'.code -> PlotAction.GRAPH_DOWN
            '['.code -> PlotAction.A_LEFT
            ']'.code -> PlotAction.A_RIGHT
            '{'.code -> PlotAction.B_LEFT
            '}'.code -> PlotAction.B_RIGHT
            else -> return null
        }
    }
    return PlotShortcut(action, shift, ctrl)
}
