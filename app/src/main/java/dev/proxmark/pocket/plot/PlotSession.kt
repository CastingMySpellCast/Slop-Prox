package dev.proxmark.pocket.plot

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.proxmark.pocket.nativebridge.Pm3Client
import dev.proxmark.pocket.nativebridge.Pm3Graph
import dev.proxmark.pocket.nativebridge.Pm3Result
import java.io.IOException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the plot window needs from the app's engine. */
interface PlotClient {
    /** The demo session has no client, edits stay in the app. */
    val demo: Boolean

    /** A command is running, and a line written to the client now would abort it. */
    val busy: Boolean

    suspend fun execute(command: String): Pm3Result

    /** The client's plot, refreshed from it when it is idle. */
    suspend fun export(): Pm3Graph?

    /** The client ended: asking it anything would start an empty one. */
    val stopped: Boolean get() = false
    /** The graph that was last received, for showing while no client has one. */
    val lastGraph: Pm3Graph? get() = null
}

data class PlotMessage(val text: String, val error: Boolean)

/**
 * The plot window of the session: whether it is open, how it is scrolled and
 * zoomed, and the edits on their way to the client. It belongs to the process
 * wide controller, so it survives rotation and leaving the app.
 */
class PlotSession(
    private val scope: CoroutineScope,
    private val client: PlotClient,
    private val pollMillis: Long = 100
) {
    var isOpen by mutableStateOf(false)
        private set

    /** The client's plot with the edits it has not made yet. */
    var graph by mutableStateOf<Pm3Graph?>(null)
        private set
    var viewport by mutableStateOf(PlotViewport())
        private set
    var message by mutableStateOf<PlotMessage?>(null)

    /** Changes to the data that have not reached the client yet. */
    var pending by mutableStateOf(0)
        private set

    /** True while they wait for a running command to end. */
    var waiting by mutableStateOf(false)
        private set

    /** Everything asked for, showing and hiding included, has reached the client. */
    val idle: Boolean get() = queue.isEmpty() && sending == null
    var helpShown by mutableStateOf(false)

    // the slider window's positions, which it keeps while the plot is closed
    var autocorrWindow by mutableStateOf(4000)
        private set
    var edgeThreshold by mutableStateOf(25)
        private set
    var thresholdUp by mutableStateOf(20)
        private set
    var thresholdDown by mutableStateOf(-20)
        private set

    /** Width of the plot area in logical pixels, from its last layout. */
    var width = 0

    private var base: Pm3Graph? = null
    private val queue = ArrayDeque<PlotEdit>()
    private var sending: PlotEdit? = null
    private var worker: Job? = null
    // plot;show events that answer our own "data gui show"
    private var echoes = 0
    // counts the clients that stopped: what an earlier one answers is stale
    private var clients = 0
    private var rememberedGrid: Pair<Double, Double>? = null
    // the client does not export its operation buffer: our own edits of it, by sample
    private val operationValues = mutableStateMapOf<Int, Int>()

    /** The value of the operation buffer at [index] when the app has changed it. */
    fun operationValue(index: Int): Int? = operationValues[index]

    fun open() {
        message = null
        isOpen = true
        // the window then shows the trace that was last received
        if (client.stopped) {
            client.lastGraph?.let(::accept)
            return
        }
        if (client.demo) {
            scope.launch { client.export()?.let(::accept) }
        } else {
            submit(PlotEdit.Show)
        }
    }

    /** Closing the window drops the overlays, as on the desktop; the Q key only hides it. */
    fun close(overlaysOff: Boolean = true) {
        isOpen = false
        helpShown = false
        if (client.demo) return
        queue.removeAll { it == PlotEdit.Show }
        if (overlaysOff) submit(PlotEdit.OverlayOff)
        submit(PlotEdit.Hide)
    }

    /** The client opened its plot, for `data plot` or a command that shows one. */
    fun onClientShow() {
        if (echoes > 0) {
            echoes--
            return
        }
        queue.removeAll { it == PlotEdit.Hide }
        recompute()
        message = null
        isOpen = true
    }

    fun onClientHide() {
        queue.removeAll { it == PlotEdit.Show }
        recompute()
        isOpen = false
        helpShown = false
    }

    /**
     * The client stopped: its plot window, buffers and the edits on their way went
     * with it. True when changes to the data were lost.
     */
    fun onClientExit(): Boolean {
        val lost = queue.any { it.changesData } || sending?.changesData == true
        clients++
        echoes = 0
        queue.clear()
        base = null
        operationValues.clear()
        message = null
        isOpen = false
        helpShown = false
        recompute()
        return lost
    }

    fun onGraph(fresh: Pm3Graph) {
        // the client reporting our own edit under way, which is read back once it has ended
        if (sending?.changesData == true) return
        accept(fresh)
    }

    fun reset() {
        queue.clear()
        echoes = 0
        base = null
        operationValues.clear()
        viewport = PlotViewport()
        message = null
        isOpen = false
        helpShown = false
        recompute()
    }

    /** Stores the clamped view, as the desktop does when it paints. */
    fun show(view: PlotViewport) {
        viewport = view
    }

    fun perform(shortcut: PlotShortcut) {
        val (action, shift, ctrl) = shortcut
        when (action) {
            PlotAction.HELP -> {
                helpShown = !helpShown
                return
            }
            PlotAction.CLOSE -> {
                close(overlaysOff = false)
                return
            }
            else -> {}
        }
        val current = graph?.takeIf { it.samples.isNotEmpty() } ?: return
        val length = current.samples.size
        val view = PlotMath.clamp(viewport, length, width)
        viewport = view
        val amount = if (ctrl) 5 else 1
        when (action) {
            PlotAction.ZOOM_IN, PlotAction.ZOOM_OUT -> {
                var factor = if (ctrl) ZOOM_STEP else ZOOM_STEP * 2
                if (action == PlotAction.ZOOM_OUT) factor = 1 / factor
                viewport = PlotMath.zoom(view, factor, if (shift) current.markerB else current.markerA)
            }
            PlotAction.MOVE_RIGHT ->
                viewport = PlotMath.move(view, PlotMath.step(current, view, width, shift, ctrl), length)
            PlotAction.MOVE_LEFT ->
                viewport = PlotMath.move(view, -PlotMath.step(current, view, width, shift, ctrl), length)
            PlotAction.HOME -> viewport = view.copy(start = 0)
            PlotAction.END -> viewport = view.copy(start = PlotMath.startMax(length, view.zoom, width))
            PlotAction.PAGE_UP ->
                viewport = view.copy(start = max(view.start - PlotMath.pageWidth(view.zoom, width), 0))
            PlotAction.PAGE_DOWN -> viewport = view.copy(
                start = min(view.start + PlotMath.pageWidth(view.zoom, width), PlotMath.startMax(length, view.zoom, width))
            )
            PlotAction.DEMOD_RIGHT -> submit(PlotEdit.DemodShift(1))
            PlotAction.DEMOD_LEFT -> submit(PlotEdit.DemodShift(-1))
            PlotAction.TOGGLE_GRID -> toggleGrid(current)
            PlotAction.TOGGLE_LOCK -> viewport = if (PlotMath.locked(current, view)) {
                view.copy(locked = false, unlockStart = view.start)
            } else {
                view.copy(locked = true, offsetShift = view.offsetShift + (view.start - view.unlockStart))
            }
            PlotAction.TRIM -> trim(current, view)
            PlotAction.OP_UP -> poke(current, true, amount)
            PlotAction.OP_DOWN -> poke(current, true, -amount)
            PlotAction.GRAPH_UP -> poke(current, false, amount)
            PlotAction.GRAPH_DOWN -> poke(current, false, -amount)
            PlotAction.A_LEFT -> nudge(current, view, 0, -amount)
            PlotAction.A_RIGHT -> nudge(current, view, 0, amount)
            PlotAction.B_LEFT -> nudge(current, view, 1, -amount)
            PlotAction.B_RIGHT -> nudge(current, view, 1, amount)
            PlotAction.HELP, PlotAction.CLOSE -> {}
        }
    }

    /** Places marker A (0) or B (1); C and D stay where the client put them. */
    fun setMarker(index: Int, sample: Int) {
        val current = graph ?: return
        val position = sample.coerceIn(0, current.samples.size)
        val a = if (index == 0) position else current.markerA
        val b = if (index == 1) position else current.markerB
        if (a == current.markerA && b == current.markerB) return
        submit(PlotEdit.Markers(a, b, current.markerC, current.markerD))
    }

    /** A click or tap at column [x] of the plot area. */
    fun placeMarker(index: Int, x: Float) {
        val current = graph?.takeIf { it.samples.isNotEmpty() } ?: return
        val view = PlotMath.clamp(viewport, current.samples.size, width)
        viewport = view
        setMarker(index, PlotMath.sampleAt(x, view, current.samples.size, width))
    }

    fun clearMarkers() {
        if (graph != null) submit(PlotEdit.Markers(0, 0, 0, 0))
    }

    fun scrollTo(start: Int) {
        val current = graph ?: return
        viewport = PlotMath.clamp(viewport.copy(start = max(start, 0)), current.samples.size, width)
    }

    /** Zoom buttons keep the middle of the window in place. */
    fun zoomStep(zoomIn: Boolean) {
        val current = graph ?: return
        val view = PlotMath.clamp(viewport, current.samples.size, width)
        val factor = ZOOM_STEP * ZOOM_STEP
        val middle = view.start + PlotMath.pageWidth(view.zoom, width) / 2
        viewport = PlotMath.zoom(view, if (zoomIn) factor else 1 / factor, middle)
    }

    /** Pinch and drag, which put sample [start] at the left edge. */
    fun gestureTo(start: Double, zoom: Double) {
        val current = graph ?: return
        val view = viewport.copy(
            start = max(start.roundToInt(), 0),
            zoom = zoom.coerceIn(MIN_ZOOM, ZOOM_LIMIT.toDouble())
        )
        viewport = PlotMath.clamp(view, current.samples.size, width)
    }

    /** The desktop's mouse wheel: a twentieth of a page, or zoom at the pointer with Shift or Ctrl. */
    fun wheel(notches: Float, x: Float, zoom: Boolean) {
        val current = graph?.takeIf { it.samples.isNotEmpty() } ?: return
        val view = PlotMath.clamp(viewport, current.samples.size, width)
        viewport = if (zoom) {
            val ref = max((x / view.zoom).toInt() + view.start, 0)
            PlotMath.zoom(view, if (notches < 0) ZOOM_STEP else 1 / ZOOM_STEP, ref)
        } else {
            var offset = (PlotMath.pageWidth(view.zoom, width) * 0.05f * notches).toInt()
            // at very high zoom a twentieth of a page is less than a sample
            if (offset == 0 && view.zoom >= 20) offset = sign(notches).toInt()
            PlotMath.move(view, offset, current.samples.size)
        }
    }

    fun autocorrelate(window: Int) {
        autocorrWindow = window.coerceIn(AUTOCORR_RANGE)
        signal(PlotEdit.AutoCorrelate(autocorrWindow))
    }

    fun askEdge(threshold: Int) {
        edgeThreshold = threshold.coerceIn(EDGE_RANGE)
        signal(PlotEdit.AskEdge(edgeThreshold))
    }

    fun directionalThreshold(up: Int, down: Int) {
        thresholdUp = up.coerceIn(UP_RANGE)
        thresholdDown = down.coerceIn(DOWN_RANGE)
        signal(PlotEdit.DirectionalThreshold(thresholdUp, thresholdDown))
    }

    fun applyOverlay() {
        if (graph != null) submit(PlotEdit.Apply)
    }

    fun overlayOff() {
        if (graph != null) submit(PlotEdit.OverlayOff)
    }

    /** Saves the client's graph buffer as [name].pm3. */
    fun save(name: String) {
        if (graph?.samples?.isNotEmpty() != true) {
            message = PlotMessage("There is nothing in the graph buffer.", true)
        } else if (queue.any { it is PlotEdit.Save }) {
            message = PlotMessage("A save is already waiting.", false)
        } else {
            val later = !client.demo && (client.busy || !idle)
            submit(PlotEdit.Save(name))
            if (later) message = PlotMessage("Will save when the running command has finished.", false)
        }
    }

    private fun signal(edit: PlotEdit.Signal) {
        if (graph?.samples?.isNotEmpty() == true) {
            submit(edit)
        } else {
            message = PlotMessage("There is nothing in the graph buffer.", true)
        }
    }

    private fun trim(current: Pm3Graph, view: PlotViewport) {
        val plan = PlotMath.planTrim(current, view, width)
        if (plan == null) {
            message = PlotMessage("Nothing to trim, markers A and B are on the same sample.", true)
            return
        }
        viewport = view.copy(start = 0, zoom = plan.zoom)
        val kept = operationValues.filterKeys { it >= plan.from && it < plan.to }.mapKeys { it.key - plan.from }
        operationValues.clear()
        operationValues.putAll(kept)
        submit(PlotEdit.Trim(plan.from, plan.to))
    }

    private fun poke(current: Pm3Graph, operationBuffer: Boolean, delta: Int) {
        val index = current.markerA
        if (index !in current.samples.indices) {
            message = PlotMessage(
                if (index < 0) "Marker A is before the first sample." else "Marker A is past the last sample.", true
            )
            return
        }
        // the operation buffer starts out equal to the graph
        val value = operationValues.getOrPut(index) { current.samples[index] }
        if (operationBuffer) operationValues[index] = value + delta
        submit(PlotEdit.Poke(operationBuffer, index, delta))
    }

    private fun nudge(current: Pm3Graph, view: PlotViewport, marker: Int, delta: Int) {
        val (position, next) = PlotMath.nudge(
            if (marker == 0) current.markerA else current.markerB,
            delta, marker == 0, view, current.samples.size, width
        )
        viewport = next
        setMarker(marker, position)
    }

    /** The G key: off, or back to the grid the client had. */
    private fun toggleGrid(current: Pm3Graph) {
        if (current.gridX != 0.0 || current.gridY != 0.0) {
            rememberedGrid = (current.defaultGridX.takeIf { it > 0 } ?: current.gridX) to
                (current.defaultGridY.takeIf { it > 0 } ?: current.gridY)
            submit(PlotEdit.Grid(0.0, 0.0))
        } else {
            val x = current.defaultGridX.takeIf { it > 0 } ?: rememberedGrid?.first?.takeIf { it > 0 } ?: 64.0
            val y = current.defaultGridY.takeIf { it > 0 } ?: rememberedGrid?.second ?: 0.0
            submit(PlotEdit.Grid(x, y))
        }
    }

    private fun submit(edit: PlotEdit) {
        if (client.demo) {
            when (edit) {
                is PlotEdit.Signal ->
                    message = PlotMessage("Signal processing runs in the client, which demo mode does not have.", true)
                is PlotEdit.Save ->
                    message = PlotMessage("Demo mode does not write files.", true)
                else -> {
                    base = base?.let(edit::preview)
                    recompute()
                }
            }
            return
        }
        val merged = queue.lastOrNull()?.merge(edit)
        if (merged == null) {
            queue.addLast(edit)
        } else {
            queue.removeLast()
            merged.forEach(queue::addLast)
        }
        recompute()
        if (worker?.isActive != true) worker = scope.launch { drain() }
    }

    // one command at a time, and only while the client is free
    private suspend fun drain() {
        while (queue.isNotEmpty()) {
            var waited = false
            while (client.busy && queue.isNotEmpty()) {
                waiting = true
                waited = true
                delay(pollMillis)
            }
            waiting = false
            // the command that was waited for may have put another capture in the graph
            if (waited && queue.any { it.actsOnSamples }) client.export()?.let(::accept)
            val edit = queue.removeFirstOrNull() ?: break
            sending = edit
            val started = clients
            if (edit == PlotEdit.Show) echoes++
            val result = try {
                client.execute(edit.command)
            } catch (e: IOException) {
                Pm3Result(-1, "", e.message)
            }
            // its event came before the command ended
            if (edit == PlotEdit.Show) echoes = 0
            if (started == clients) report(edit, result)
            // show publishes the plot itself, and nothing else changes it here. A
            // stopped client has nothing to read, its last export is stale
            var fresh: Pm3Graph? = null
            if (edit.changesData && started == clients && result.status != Pm3Client.EXITED) {
                fresh = client.export()
            }
            if (fresh != null && started == clients) accept(fresh, own = true)
            sending = null
            recompute()
        }
    }

    private fun report(edit: PlotEdit, result: Pm3Result) {
        val saved = edit is PlotEdit.Save
        val note = result.output.lineSequence()
            .map { ANSI.replace(it, "").trim() }
            .firstOrNull { it.startsWith("[!") || "Hint:" in it || saved && it.startsWith("[+]") }
            ?.replace(PREFIX, "")
        message = when {
            !result.ok -> PlotMessage(
                result.error ?: note ?: "The client rejected the change (status ${result.status}).", true
            )
            note != null -> PlotMessage(note, !saved)
            edit.changesData -> null
            else -> message
        }
    }

    /** [own] when [fresh] is what an edit of ours made, which is no new capture. */
    private fun accept(fresh: Pm3Graph, own: Boolean = false) {
        val before = base
        // edits by sample number were meant for the capture that was on screen
        if (!own && before != null && !fresh.samples.contentEquals(before.samples) && queue.removeAll { it.actsOnSamples }) {
            message = PlotMessage("The capture changed while a command ran, so the waiting edits were dropped.", true)
        }
        val previous = graph
        if (previous != null) {
            if (fresh.gridLocked != previous.gridLocked || fresh.gridOffset != previous.gridOffset ||
                fresh.gridX != previous.gridX
            ) {
                viewport = viewport.copy(locked = null, offsetShift = 0.0)
            }
            // new data replaced the graph, so the operation buffer is new too
            if (operationValues.isNotEmpty() && (fresh.samples.size != previous.samples.size ||
                    fresh.samples.indices.any { it !in operationValues && fresh.samples[it] != previous.samples[it] })
            ) {
                operationValues.clear()
            }
        }
        base = fresh
        recompute()
    }

    private fun recompute() {
        // an edit being sent may be in the client's plot already
        val inFlight = sending?.takeIf { it.repeatable }
        graph = base?.let { start -> (listOfNotNull(inFlight) + queue).fold(start) { g, edit -> edit.preview(g) } }
        pending = queue.count { it.changesData } + if (sending?.changesData == true) 1 else 0
    }

    companion object {
        // the ranges of the desktop's slider window (proxguiqt.cpp)
        val AUTOCORR_RANGE = 10..10000
        val EDGE_RANGE = 5..80
        val UP_RANGE = -40..128
        val DOWN_RANGE = -128..0

        private val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]|\r")
        private val PREFIX = Regex("^\\[[^\\]]*]\\s*")
    }
}
