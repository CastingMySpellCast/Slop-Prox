package dev.proxmark.pocket.nativebridge

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The client's plot state, as written to graph.bin by native/patches/0004
 * (guiexport.c): the graph and overlay samples, demodulated bits, grid and
 * cursor settings, and the four markers.
 */
data class Pm3Graph(
    val sequence: Long,
    val overlaysOn: Boolean,
    val gridLocked: Boolean,
    val samples: IntArray,
    /** Empty unless an overlay (autocorrelate, threshold…) is active. */
    val overlay: IntArray,
    val demod: ByteArray,
    val demodStart: Int,
    val demodClock: Int,
    val gridX: Double,
    val gridY: Double,
    val defaultGridX: Double,
    val defaultGridY: Double,
    val gridOffset: Double,
    val cursorScale: Double,
    val cursorUnit: String,
    val markerA: Int,
    val markerB: Int,
    val markerC: Int,
    val markerD: Int,
    val tempMarkers: List<Pair<Int, String>>
) {
    companion object {
        private const val MAGIC = 0x47334D50 // "PM3G"
        private const val VERSION = 1
        private const val MAX_SAMPLES = 8 * 1024 * 1024

        /** Null when the file is missing or not a complete export. */
        fun read(file: File): Pm3Graph? = try {
            if (file.isFile) parse(ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)) else null
        } catch (_: IOException) {
            null
        } catch (_: java.nio.BufferUnderflowException) {
            null
        }

        private fun parse(data: ByteBuffer): Pm3Graph? {
            if (data.int != MAGIC || data.int != VERSION) return null
            val sequence = data.int.toLong() and 0xffffffffL
            val flags = data.int
            val graphLength = data.int
            val demodLength = data.int
            if (graphLength !in 0..MAX_SAMPLES || demodLength !in 0..MAX_SAMPLES) return null
            val demodStart = data.int
            val demodClock = data.int
            val gridX = data.double
            val gridY = data.double
            val defaultGridX = data.double
            val defaultGridY = data.double
            val gridOffset = data.double
            val cursorScale = data.double
            val unit = ByteArray(12).also { data.get(it) }
            val markers = IntArray(4) { data.int }
            val tempCount = data.int
            if (tempCount !in 0..4096) return null
            val temps = List(tempCount) {
                val position = data.int
                val label = ByteArray(32).also { data.get(it) }
                position to cString(label)
            }
            val samples = IntArray(graphLength) { data.int }
            val overlaysOn = flags and 1 != 0
            val overlay = if (overlaysOn) IntArray(graphLength) { data.int } else IntArray(0)
            val demod = ByteArray(demodLength).also { data.get(it) }
            return Pm3Graph(
                sequence, overlaysOn, flags and 2 != 0, samples, overlay, demod, demodStart, demodClock,
                gridX, gridY, defaultGridX, defaultGridY, gridOffset, cursorScale, cString(unit),
                markers[0], markers[1], markers[2], markers[3], temps
            )
        }

        private fun cString(bytes: ByteArray): String {
            val end = bytes.indexOf(0).let { if (it < 0) bytes.size else it }
            return String(bytes, 0, end, Charsets.UTF_8)
        }
    }
}
