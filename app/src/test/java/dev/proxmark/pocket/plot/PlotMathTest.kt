package dev.proxmark.pocket.plot

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The arithmetic of Plot::paintEvent and keyPressEvent in client/src/proxguiqt.cpp. */
class PlotMathTest {
    private fun ranges(segments: List<DemodSegment>) = segments.map { Triple(it.bit, it.from, it.to) }

    @Test
    fun demodBitsSitOneGridCellApartFromTheDemodStart() {
        assertEquals(
            listOf(Triple(0, 10, 14), Triple(1, 14, 18), Triple(2, 18, 22), Triple(3, 22, 26)),
            ranges(PlotMath.demodSegments(4, 10, 4.0, 0, 100))
        )
        // labelled at the middle of the cell, in front of the sample the desktop draws it at
        assertEquals(listOf(12, 16, 20, 24), PlotMath.demodSegments(4, 10, 4.0, 0, 100).map { it.label })
    }

    @Test
    fun demodCellsAreCutAtTheWindowEdges() {
        // the window starts inside bit 1: it is shortened, the label moves to what is left of it
        val cut = PlotMath.demodSegments(4, 10, 4.0, 15, 21)
        assertEquals(listOf(Triple(1, 15, 18), Triple(2, 18, 21)), ranges(cut))
        assertEquals(16, cut[0].label)
        // the label of the last one is past the right edge, so it is not drawn
        assertTrue(cut[1].label >= cut[1].to - 1)

        // exactly on a cell boundary no empty cell is drawn
        assertEquals(1, PlotMath.demodSegments(4, 10, 4.0, 14, 100).first().bit)
        assertEquals(2, PlotMath.demodSegments(4, 10, 4.0, 18, 100).first().bit)
        // no bits left
        assertEquals(emptyList<DemodSegment>(), PlotMath.demodSegments(4, 10, 4.0, 26, 100))
    }

    @Test
    fun demodCellsAreWholeSamplesOfAFractionalGrid() {
        // the desktop truncates the grid to 4 for the cells but finds the first one with 4.5
        assertEquals(
            listOf(Triple(2, 10, 13), Triple(3, 13, 17)),
            ranges(PlotMath.demodSegments(4, 0, 4.5, 10, 100))
        )
        assertEquals(emptyList<DemodSegment>(), PlotMath.demodSegments(4, 0, 0.5, 0, 100))
    }

    @Test
    fun aTrimmedDemodStartLeftOfTheDataKeepsTheBitsInPlace() {
        assertEquals(
            listOf(Triple(2, 0, 2), Triple(3, 2, 6)),
            ranges(PlotMath.demodSegments(4, -10, 4.0, 0, 100))
        )
        assertEquals(listOf(Triple(3, 4, 6)), ranges(PlotMath.demodSegments(4, -10, 4.0, 4, 100)))
    }

    @Test
    fun demodNeedsAGridAndMoreThanEightBits() {
        val bits = ByteArray(9)
        assertTrue(PlotMath.demodVisible(graph(demod = bits, gridX = 64.0)))
        assertFalse(PlotMath.demodVisible(graph(demod = ByteArray(8), gridX = 64.0)))
        assertFalse(PlotMath.demodVisible(graph(demod = bits)))
        assertEquals(-100, PlotMath.demodValue(0))
        assertEquals(100, PlotMath.demodValue(1))
        assertEquals(1300, PlotMath.demodValue(7))
    }

    @Test
    fun gridLinesReachTheLastColumn() {
        val view = PlotViewport()
        assertEquals(listOf(0, 10, 20, 30), PlotMath.gridColumns(graph(gridX = 10.0), view, 31))
        assertEquals(listOf(0, 10, 20), PlotMath.gridColumns(graph(gridX = 10.0), view, 30))
        // a grid narrower than a column is not drawn
        assertEquals(emptyList<Int>(), PlotMath.gridColumns(graph(gridX = 10.0), PlotViewport(zoom = 1.0 / 16), 30))
        // a locked grid stays on its samples while scrolling, an unlocked one stays on the screen
        val locked = graph(gridX = 10.0, gridLocked = true)
        val unlocked = graph(gridX = 10.0)
        assertEquals(listOf(3, 13, 23), PlotMath.gridColumns(locked, PlotViewport(start = 7), 30))
        assertEquals(listOf(8, 18, 28), PlotMath.gridColumns(locked, PlotViewport(start = 12), 30))
        assertEquals(listOf(3, 13, 23), PlotMath.gridColumns(unlocked, PlotViewport(start = 7, unlockStart = 7), 30))
        assertEquals(listOf(3, 13, 23), PlotMath.gridColumns(unlocked, PlotViewport(start = 12, unlockStart = 7), 30))
    }

    @Test
    fun markersOutsideTheWindowAreNotDrawn() {
        val view = PlotViewport(start = 10, zoom = 2.0)
        assertEquals(20, PlotMath.markerColumn(20, 100, view, 200))
        assertNull(PlotMath.markerColumn(10, 100, view, 200))
        assertNull(PlotMath.markerColumn(101, 100, view, 200))
        assertNull(PlotMath.markerColumn(-1, 100, view, 200))
        // the last column is left free, as on the desktop
        assertNull(PlotMath.markerColumn(20, 100, view, 21))
        assertEquals(20, PlotMath.markerColumn(20, 100, view, 22))
    }

    @Test
    fun textUnderThePlotIsTheDesktops() {
        val samples = ramp(200)
        val overlay = IntArray(200) { 1 }
        val view = PlotViewport(start = 0, zoom = 2.0)
        val data = graph(
            samples = samples, overlay = overlay, gridX = 64.0, gridY = 0.0, defaultGridX = 64.0,
            defaultGridY = 64.0, gridLocked = true, gridOffset = 3.0, markerA = 10, markerB = 42,
            markerC = 500, cursorScale = 2.0, cursorUnit = "ms"
        )
        val lines = PlotMath.infoLines(data, view, 100, operation = -35)
        assertEquals(
            listOf(
                "max=-1  min=-50  mean=-25  n=50/200" to InfoRole.GRAPH,
                "max=1  min=1  mean=1  n=50/200" to InfoRole.OVERLAY,
                "@0..50  dt=32 [16.00 ms]  zoom=2.000" to InfoRole.GRAPH,
                "GridX=64.000000  GridY=64.000000 (Locked) GridXoffset=3.000000" to InfoRole.TEXT,
                "MarkerA={Pos=10 Val=-40} (+5)" to InfoRole.TEXT,
                "MarkerB={Pos=42 Val=-8}" to InfoRole.TEXT,
                "MarkerC={Pos=500}" to InfoRole.TEXT
            ),
            lines.map { it.text to it.role }
        )
        // no grid, no overlay: fewer lines, and a time scale of one is left out
        val plain = PlotMath.infoLines(graph(samples = samples), view, 100)
        assertEquals(listOf(InfoRole.GRAPH, InfoRole.GRAPH), plain.map { it.role })
        assertEquals("@0..50  dt=0  zoom=2.000", plain.last().text)
    }

    @Test
    fun zoomingKeepsTheMarkerInPlaceWithinTheLimits() {
        val view = PlotViewport(start = 100, zoom = 1.0)
        val close = PlotMath.zoom(view, 2.0, 300)
        assertEquals(200, close.start)
        assertEquals(100, (300 - close.start) * 1)
        assertEquals(view, PlotMath.zoom(view.copy(zoom = 32.0), 1.19, 0).copy(zoom = 1.0))
        assertEquals(32.0, PlotMath.zoom(view.copy(zoom = 32.0), 1.19, 0).zoom, 0.0)
        assertEquals(1.0 / 32, PlotMath.zoom(view.copy(zoom = 1.0 / 32), 1 / 1.19, 0).zoom, 0.0)
        // a reference left of the window leaves the start alone
        assertEquals(100, PlotMath.zoom(view, 2.0, 0).start)
    }

    @Test
    fun movingAndScrollingStopAtTheEnds() {
        assertEquals(0, PlotMath.move(PlotViewport(start = 5), -32, 100).start)
        assertEquals(37, PlotMath.move(PlotViewport(start = 5), 32, 100).start)
        // at very high zoom the keys step one sample
        assertEquals(6, PlotMath.move(PlotViewport(start = 5, zoom = 25.0), 32, 100).start)
        assertEquals(1000 - (100 - 41), PlotMath.startMax(1000, 1.0, 100))
        assertEquals(0, PlotMath.startMax(30, 1.0, 100))
        assertEquals(0, PlotMath.startMax(1000, 1.0, 40))
        assertEquals(PlotViewport(start = 941), PlotMath.clamp(PlotViewport(start = 2000), 1000, 100))
    }

    @Test
    fun keyStepsFollowTheDesktop() {
        val grid = graph(gridX = 64.0)
        val view = PlotViewport(zoom = 1.0)
        assertEquals(32, PlotMath.step(grid, view, 300, shift = false, ctrl = false))
        assertEquals(1, PlotMath.step(grid, view, 300, shift = false, ctrl = true))
        // Shift moves a page of whole grid cells
        assertEquals(256, PlotMath.step(grid, view, 300, shift = true, ctrl = false))
        assertEquals(300, PlotMath.step(graph(), view, 300, shift = true, ctrl = false))
    }

    @Test
    fun clicksAndTapsFindASampleOnTheScreen() {
        val view = PlotViewport(start = 50, zoom = 2.0)
        assertEquals(60, PlotMath.sampleAt(20f, view, 1000, 100))
        assertEquals(50, PlotMath.sampleAt(-20f, view, 1000, 100))
        assertEquals(100, PlotMath.sampleAt(400f, view, 1000, 100))
        assertEquals(0, PlotMath.sampleAt(2000f, view, 120, 100))
    }

    @Test
    fun trimCutsToTheMarkersOrTheWindow() {
        val samples = ramp(1000)
        val view = PlotViewport(start = 100, zoom = 1.0)
        assertEquals(TrimPlan(100, 199, 1.0), PlotMath.planTrim(graph(samples = samples), view, 100))
        val marked = PlotMath.planTrim(graph(samples = samples, markerA = 300, markerB = 200), view, 401)!!
        assertEquals(200 to 300, marked.from to marked.to)
        // the selection fills the window, one zoom step short of overflowing it
        assertTrue(marked.zoom <= 4.0 && marked.zoom * ZOOM_STEP > 4.0)
        assertNull(PlotMath.planTrim(graph(samples = samples, markerA = 200, markerB = 200), view, 100))
    }

    @Test
    fun yellowMarkerTakesTheWindowAlong() {
        val view = PlotViewport(start = 100, zoom = 1.0)
        assertEquals(151 to view, PlotMath.nudge(150, 1, true, view, 1000, 101))
        // past the right edge the window centres on it
        val (position, moved) = PlotMath.nudge(199, 5, true, view, 1000, 101)
        assertEquals(204, position)
        assertEquals(154, moved.start)
        // the purple one stays at the edge of the window
        assertEquals(100 to view, PlotMath.nudge(101, -5, false, view, 1000, 101))
    }

    @Test
    fun keysMatchPlotKeyPressEvent() {
        fun key(code: Int, char: Char = 0.toChar(), shift: Boolean = false, ctrl: Boolean = false) =
            plotShortcut(code, char.code, shift, ctrl)

        assertEquals(PlotShortcut(PlotAction.ZOOM_IN), key(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(PlotShortcut(PlotAction.ZOOM_OUT, shift = true), key(KeyEvent.KEYCODE_DPAD_UP, shift = true))
        assertEquals(PlotShortcut(PlotAction.MOVE_LEFT, ctrl = true), key(KeyEvent.KEYCODE_DPAD_LEFT, ctrl = true))
        val letters = mapOf(
            KeyEvent.KEYCODE_G to PlotAction.TOGGLE_GRID, KeyEvent.KEYCODE_H to PlotAction.HELP,
            KeyEvent.KEYCODE_L to PlotAction.TOGGLE_LOCK, KeyEvent.KEYCODE_Q to PlotAction.CLOSE,
            KeyEvent.KEYCODE_T to PlotAction.TRIM, KeyEvent.KEYCODE_MOVE_HOME to PlotAction.HOME,
            KeyEvent.KEYCODE_MOVE_END to PlotAction.END, KeyEvent.KEYCODE_PAGE_UP to PlotAction.PAGE_UP,
            KeyEvent.KEYCODE_PAGE_DOWN to PlotAction.PAGE_DOWN
        )
        letters.forEach { (code, action) -> assertEquals(action, key(code)!!.action) }
        val symbols = mapOf(
            '>' to PlotAction.DEMOD_RIGHT, '<' to PlotAction.DEMOD_LEFT, '=' to PlotAction.OP_UP,
            '-' to PlotAction.OP_DOWN, '+' to PlotAction.GRAPH_UP, '_' to PlotAction.GRAPH_DOWN,
            '[' to PlotAction.A_LEFT, ']' to PlotAction.A_RIGHT, '{' to PlotAction.B_LEFT, '}' to PlotAction.B_RIGHT
        )
        // symbols go by the character, their keys differ between layouts
        symbols.forEach { (char, action) ->
            assertEquals(action, key(KeyEvent.KEYCODE_UNKNOWN, char)!!.action)
        }
        assertNull(key(KeyEvent.KEYCODE_A, 'a'))
    }
}
