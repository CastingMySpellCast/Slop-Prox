package dev.proxmark.pocket.plot

import dev.proxmark.pocket.nativebridge.Pm3Graph

/** A client graph with everything off unless given. */
internal fun graph(
    samples: IntArray = IntArray(0),
    overlay: IntArray = IntArray(0),
    demod: ByteArray = ByteArray(0),
    demodStart: Int = 0,
    gridX: Double = 0.0,
    gridY: Double = 0.0,
    defaultGridX: Double = gridX,
    defaultGridY: Double = gridY,
    gridLocked: Boolean = false,
    gridOffset: Double = 0.0,
    cursorScale: Double = 1.0,
    cursorUnit: String = "",
    markerA: Int = 0,
    markerB: Int = 0,
    markerC: Int = 0,
    markerD: Int = 0,
    tempMarkers: List<Pair<Int, String>> = emptyList(),
    sequence: Long = 1
) = Pm3Graph(
    sequence, overlay.isNotEmpty(), gridLocked, samples, overlay, demod, demodStart, 0, gridX, gridY,
    defaultGridX, defaultGridY, gridOffset, cursorScale, cursorUnit, markerA, markerB, markerC, markerD, tempMarkers
)

/** A sawtooth with values the tests can read back by index. */
internal fun ramp(length: Int) = IntArray(length) { it % 100 - 50 }
