package dev.proxmark.pocket.plot

import dev.proxmark.pocket.nativebridge.Pm3Graph

/**
 * A change the desktop window makes to the client's graph, sent as a command
 * (mostly `data gui`, see native/patches) so later commands work on it.
 */
sealed interface PlotEdit {
    val command: String

    /** False for what only opens, closes or saves the window. */
    val changesData: Boolean get() = true

    /** True when it names samples, or writes them out: it is only right for the capture it was asked for. */
    val actsOnSamples: Boolean get() = false

    /** True when running it twice gives the same plot. */
    val repeatable: Boolean get() = false

    /** The plot after the client has run [command], as far as the app can tell. */
    fun preview(graph: Pm3Graph): Pm3Graph = graph

    /** What replaces this queued edit and a following [next] one, null to keep both. */
    fun merge(next: PlotEdit): List<PlotEdit>? = null

    /** An overlay computed by the client: the app cannot preview it. */
    sealed interface Signal : PlotEdit

    data class Markers(val a: Int, val b: Int, val c: Int, val d: Int) : PlotEdit {
        override val command get() = "data gui markers $a $b $c $d"
        override val repeatable get() = true
        override fun preview(graph: Pm3Graph) = graph.copy(markerA = a, markerB = b, markerC = c, markerD = d)
        override fun merge(next: PlotEdit) = if (next is Markers) listOf(next) else null
    }

    data class Poke(val operationBuffer: Boolean, val index: Int, val delta: Int) : PlotEdit {
        override val command get() = "data gui poke ${if (operationBuffer) "op" else "graph"} $index $delta"
        override val actsOnSamples get() = true

        override fun preview(graph: Pm3Graph): Pm3Graph {
            if (operationBuffer || index !in graph.samples.indices) return graph
            return graph.copy(samples = graph.samples.copyOf().also { it[index] += delta })
        }

        override fun merge(next: PlotEdit): List<PlotEdit>? {
            if (next !is Poke || next.operationBuffer != operationBuffer || next.index != index) return null
            return if (delta + next.delta == 0) emptyList() else listOf(copy(delta = delta + next.delta))
        }
    }

    data class Trim(val from: Int, val to: Int) : PlotEdit {
        override val command get() = "data gui trim $from $to"
        override val actsOnSamples get() = true

        override fun preview(graph: Pm3Graph): Pm3Graph {
            if (from < 0 || to <= from || to > graph.samples.size) return graph
            return graph.copy(
                samples = graph.samples.copyOfRange(from, to),
                overlay = IntArray(0),
                overlaysOn = false,
                markerA = maxOf(graph.markerA - from, 0),
                markerB = maxOf(graph.markerB - from, 0),
                demodStart = graph.demodStart - from
            )
        }
    }

    data class DemodShift(val delta: Int) : PlotEdit {
        override val command get() = "data gui demodshift $delta"
        override fun preview(graph: Pm3Graph) = graph.copy(demodStart = graph.demodStart + delta)

        override fun merge(next: PlotEdit): List<PlotEdit>? {
            if (next !is DemodShift) return null
            return if (delta + next.delta == 0) emptyList() else listOf(DemodShift(delta + next.delta))
        }
    }

    data class AutoCorrelate(val window: Int) : Signal {
        override val command get() = "data gui autocorr $window"
        override fun merge(next: PlotEdit) = if (next is AutoCorrelate) listOf(next) else null
    }

    data class AskEdge(val threshold: Int) : Signal {
        override val command get() = "data gui askedge $threshold"
        override fun merge(next: PlotEdit) = if (next is AskEdge) listOf(next) else null
    }

    data class DirectionalThreshold(val up: Int, val down: Int) : Signal {
        override val command get() = "data gui dirthr $up $down"
        override fun merge(next: PlotEdit) = if (next is DirectionalThreshold) listOf(next) else null
    }

    /** The slider window's Apply: the overlay becomes the graph. */
    data object Apply : PlotEdit {
        override val command = "data gui apply"
        override val repeatable = true
        override fun preview(graph: Pm3Graph) =
            if (graph.overlaysOn && graph.overlay.size == graph.samples.size) {
                graph.copy(samples = graph.overlay.copyOf())
            } else {
                graph
            }
    }

    data object OverlayOff : PlotEdit {
        override val command = "data gui overlayoff"
        override val repeatable = true
        override fun merge(next: PlotEdit) = if (next == OverlayOff) listOf(next) else null
        override fun preview(graph: Pm3Graph) = graph.copy(overlaysOn = false, overlay = IntArray(0))
    }

    /** `data grid` sets both the grid and the one the G key restores. */
    data class Grid(val x: Double, val y: Double) : PlotEdit {
        override val command get() = if (x == 0.0 && y == 0.0) "data grid" else "data grid -x ${number(x)} -y ${number(y)}"
        override val repeatable get() = true
        override fun preview(graph: Pm3Graph) = graph.copy(gridX = x, gridY = y, defaultGridX = x, defaultGridY = y)
        override fun merge(next: PlotEdit) = if (next is Grid) listOf(next) else null

        private fun number(value: Double) =
            if (value == value.toLong().toDouble()) value.toLong().toString() else value.toString()
    }

    data object Show : PlotEdit {
        override val command = "data gui show"
        override val changesData = false
        override fun merge(next: PlotEdit) = if (next == Hide || next == Show) listOf(next) else null
    }

    data object Hide : PlotEdit {
        override val command = "data gui hide"
        override val changesData = false
        override fun merge(next: PlotEdit) = if (next == Hide || next == Show) listOf(next) else null
    }

    /** `data save`, the client's full graph buffer to a .pm3 file in the workspace. */
    data class Save(val name: String) : PlotEdit {
        override val command get() = "data save -f ${fileName(name)}"
        override val changesData get() = false
        override val actsOnSamples get() = true

        companion object {
            /** One word of one command: the client splits lines at ';' and words at spaces, and takes paths. */
            fun fileName(name: String): String =
                name.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('.', '-', '_').take(64).ifEmpty { "plot" }
        }
    }
}
