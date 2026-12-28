package dev.proxmark.pocket.plot

import dev.proxmark.pocket.nativebridge.Pm3Client
import dev.proxmark.pocket.nativebridge.Pm3Graph
import dev.proxmark.pocket.nativebridge.Pm3Result
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A client that records the commands the window sends and exports what the test gives it. */
private class FakeClient(var current: Pm3Graph? = null) : PlotClient {
    override var demo = false
    override var busy = false
    val commands = mutableListOf<String>()
    var exports = 0
    var reply: (String) -> Pm3Result = { Pm3Result(0, "") }
    /** Holds the command being executed until completed. */
    var gate: CompletableDeferred<Unit>? = null

    override suspend fun execute(command: String): Pm3Result {
        commands.add(command)
        gate?.await()
        return reply(command)
    }

    override suspend fun export(): Pm3Graph? {
        exports++
        return current
    }
}

class PlotSessionTest {
    private fun session(client: FakeClient, block: suspend CoroutineScope.(PlotSession) -> Unit) = runBlocking {
        val session = PlotSession(this, client, pollMillis = 1)
        session.width = 301
        client.current?.let(session::onGraph)
        block(session)
    }

    private suspend fun settle(check: () -> Boolean) = withTimeout(5_000) {
        while (!check()) delay(1)
    }

    @Test
    fun editsWaitForTheRunningCommandAndArriveMerged() {
        val client = FakeClient(graph(samples = ramp(1000), markerA = 10))
        client.busy = true
        session(client) { plot ->
            plot.setMarker(0, 100)
            plot.setMarker(0, 101)
            plot.perform(PlotShortcut(PlotAction.DEMOD_RIGHT))
            plot.perform(PlotShortcut(PlotAction.DEMOD_RIGHT))
            plot.perform(PlotShortcut(PlotAction.GRAPH_UP))
            plot.perform(PlotShortcut(PlotAction.GRAPH_DOWN))
            settle { plot.waiting }
            delay(20)
            assertEquals(emptyList<String>(), client.commands)
            // shown before the client made them
            assertEquals(101, plot.graph!!.markerA)
            assertEquals(2, plot.graph!!.demodStart)
            assertEquals(2, plot.pending)

            client.busy = false
            client.current = graph(samples = ramp(1000), markerA = 101, demodStart = 2)
            settle { client.commands.size == 2 && plot.pending == 0 }
            // the pokes cancelled out
            assertEquals(listOf("data gui markers 101 0 0 0", "data gui demodshift 2"), client.commands)
            assertEquals(2, client.exports)
            assertFalse(plot.waiting)
        }
    }

    @Test
    fun openingAndClosingTellsTheClient() {
        val client = FakeClient(graph(samples = ramp(100)))
        session(client) { plot ->
            plot.open()
            assertTrue(plot.isOpen)
            settle { client.commands == listOf("data gui show") }
            client.commands.clear()
            plot.close()
            assertFalse(plot.isOpen)
            settle { client.commands.size == 2 }
            assertEquals(listOf("data gui overlayoff", "data gui hide"), client.commands)
            // the Q key hides without dropping overlays
            plot.open()
            settle { client.commands.size == 3 }
            client.commands.clear()
            plot.perform(PlotShortcut(PlotAction.CLOSE))
            settle { client.commands.size == 1 }
            assertEquals(listOf("data gui hide"), client.commands)
        }
    }

    @Test
    fun theEchoOfOurOwnShowDoesNotReopen() {
        val client = FakeClient(graph(samples = ramp(100)))
        client.gate = CompletableDeferred()
        session(client) { plot ->
            plot.open()
            settle { client.commands == listOf("data gui show") }
            plot.close()
            // our show's event arrives while it still runs
            plot.onClientShow()
            assertFalse(plot.isOpen)
            client.gate!!.complete(Unit)
            client.gate = null
            settle { client.commands.size == 3 }
            assertFalse(plot.isOpen)
        }
    }

    @Test
    fun theClientShowingItsPlotAgainKeepsItOpen() {
        val client = FakeClient(graph(samples = ramp(100)))
        session(client) { plot ->
            client.busy = true
            plot.onClientShow()
            assertTrue(plot.isOpen)
            plot.close()
            // hw tune shows its sweep while the hide is still queued
            plot.onClientShow()
            assertTrue(plot.isOpen)
            client.busy = false
            settle { client.commands.isNotEmpty() }
            delay(20)
            assertEquals(listOf("data gui overlayoff"), client.commands)

            plot.onClientHide()
            assertFalse(plot.isOpen)
        }
    }

    @Test
    fun aStoppedClientClosesTheWindowAndDropsItsData() {
        val client = FakeClient(graph(samples = ramp(100), markerA = 5))
        client.gate = CompletableDeferred()
        client.reply = { Pm3Result(Pm3Client.EXITED, "", "The client stopped. It restarts with the next command.") }
        session(client) { plot ->
            plot.open()
            settle { client.commands.isNotEmpty() }
            client.gate!!.complete(Unit)
            client.gate = CompletableDeferred()
            client.reply = { Pm3Result(Pm3Client.EXITED, "", "The client stopped.") }
            plot.setMarker(0, 20)
            settle { client.commands.size == 2 }
            plot.perform(PlotShortcut(PlotAction.DEMOD_RIGHT))

            assertTrue(plot.onClientExit())
            client.gate!!.complete(Unit)
            client.gate = null
            settle { plot.pending == 0 }
            delay(20)
            assertFalse(plot.isOpen)
            assertNull(plot.graph)
            assertNull(plot.message)
            // nothing of the stopped client is read back
            assertEquals(0, client.exports)
            assertEquals(2, client.commands.size)
            assertFalse(plot.onClientExit())
        }
    }

    @Test
    fun rejectedChangesSayWhy() {
        val client = FakeClient(graph(samples = ramp(100)))
        session(client) { plot ->
            client.reply = { Pm3Result(-2, "[!] \u001B[33mNo demod buffer\u001B[0m\n", null) }
            plot.askEdge(30)
            settle { plot.message != null }
            assertEquals(PlotMessage("No demod buffer", true), plot.message)
            client.reply = { Pm3Result(-10, "", null) }
            plot.autocorrelate(20_000)
            settle { client.commands.size == 2 && plot.pending == 0 }
            assertEquals("data gui autocorr 10000", client.commands.last())
            assertEquals(10_000, plot.autocorrWindow)
            assertEquals("The client rejected the change (status -10).", plot.message!!.text)
        }
    }

    @Test
    fun signalsNeedSamples() {
        val client = FakeClient()
        session(client) { plot ->
            plot.directionalThreshold(200, -300)
            plot.save("x")
            delay(20)
            assertEquals(emptyList<String>(), client.commands)
            assertEquals("There is nothing in the graph buffer.", plot.message!!.text)
            assertEquals(128 to -128, plot.thresholdUp to plot.thresholdDown)
        }
    }

    @Test
    fun savedNamesCannotSmuggleCommands() {
        val client = FakeClient(graph(samples = ramp(100)))
        client.reply = { Pm3Result(0, "[+] saved 100 bytes to PM3 text file `/w/plot.pm3`\n") }
        session(client) { plot ->
            plot.save("../a b;hf mf wipe\nx")
            settle { client.commands.size == 1 }
            assertEquals(listOf("data save -f a_b_hf_mf_wipe_x"), client.commands)
            settle { plot.message != null }
            assertEquals(PlotMessage("saved 100 bytes to PM3 text file `/w/plot.pm3`", false), plot.message)
        }
        assertEquals("plot", PlotEdit.Save.fileName(";;;"))
    }

    @Test
    fun keysMoveTheViewAndTheMarkers() {
        val client = FakeClient(graph(samples = ramp(1000), gridX = 64.0, gridY = 25.0, markerA = 50, markerB = 60))
        session(client) { plot ->
            plot.perform(PlotShortcut(PlotAction.MOVE_RIGHT))
            assertEquals(32, plot.viewport.start)
            plot.perform(PlotShortcut(PlotAction.END))
            assertEquals(PlotMath.startMax(1000, 1.0, 301), plot.viewport.start)
            plot.perform(PlotShortcut(PlotAction.HOME))
            plot.perform(PlotShortcut(PlotAction.PAGE_DOWN))
            assertEquals(301, plot.viewport.start)
            plot.perform(PlotShortcut(PlotAction.HOME))
            plot.perform(PlotShortcut(PlotAction.ZOOM_IN))
            assertEquals(ZOOM_STEP * 2, plot.viewport.zoom, 1e-9)

            plot.perform(PlotShortcut(PlotAction.A_RIGHT, ctrl = true))
            assertEquals(55, plot.graph!!.markerA)
            plot.perform(PlotShortcut(PlotAction.B_LEFT))
            assertEquals(59, plot.graph!!.markerB)
            plot.perform(PlotShortcut(PlotAction.TOGGLE_LOCK))
            assertTrue(PlotMath.locked(plot.graph!!, plot.viewport))
            plot.perform(PlotShortcut(PlotAction.HELP))
            assertTrue(plot.helpShown)

            plot.perform(PlotShortcut(PlotAction.TOGGLE_GRID))
            assertEquals(0.0, plot.graph!!.gridX, 0.0)
            plot.perform(PlotShortcut(PlotAction.TOGGLE_GRID))
            assertEquals(64.0, plot.graph!!.gridX, 0.0)
            assertEquals(25.0, plot.graph!!.gridY, 0.0)

            plot.clearMarkers()
            settle { client.commands.isNotEmpty() && plot.pending == 0 }
            assertEquals("data gui markers 0 0 0 0", client.commands.last())
        }
    }

    @Test
    fun theWheelStepsASampleAtHighZoom() {
        val client = FakeClient(graph(samples = ramp(1000)))
        session(client) { plot ->
            plot.gestureTo(100.0, 32.0)
            plot.wheel(1f, 0f, zoom = false)
            assertEquals(101, plot.viewport.start)
            plot.wheel(-1f, 0f, zoom = false)
            assertEquals(100, plot.viewport.start)
            plot.gestureTo(100.0, 1.0)
            plot.wheel(1f, 0f, zoom = false)
            assertEquals(115, plot.viewport.start)
            plot.wheel(-1f, 0f, zoom = true)
            assertEquals(ZOOM_STEP, plot.viewport.zoom, 1e-9)
        }
    }

    @Test
    fun trimShiftsOurOperationBufferEdits() {
        val client = FakeClient(graph(samples = ramp(1000), markerA = 100, markerB = 400))
        session(client) { plot ->
            plot.perform(PlotShortcut(PlotAction.OP_UP, ctrl = true))
            settle { client.commands.size == 1 }
            assertEquals("data gui poke op 100 5", client.commands[0])
            val original = ramp(1000)[100]
            assertEquals(original + 5, plot.operationValue(100))

            client.current = graph(samples = ramp(1000).copyOfRange(100, 400), markerB = 300)
            plot.perform(PlotShortcut(PlotAction.TRIM))
            settle { client.commands.size == 2 && plot.pending == 0 }
            assertEquals("data gui trim 100 400", client.commands[1])
            assertEquals(original + 5, plot.operationValue(0))
            assertNull(plot.operationValue(100))
            assertEquals(0, plot.viewport.start)
        }
    }

    @Test
    fun demoModeEditsItsOwnCopy() {
        val client = FakeClient(graph(samples = ramp(100), markerA = 3))
        client.demo = true
        session(client) { plot ->
            plot.open()
            settle { plot.graph != null }
            assertTrue(plot.isOpen)
            plot.perform(PlotShortcut(PlotAction.GRAPH_UP))
            assertEquals(ramp(100)[3] + 1, plot.graph!!.samples[3])
            plot.askEdge(25)
            assertNotNull(plot.message)
            plot.close()
            delay(20)
            assertEquals(emptyList<String>(), client.commands)
        }
    }

    @Test
    fun previewsMatchWhatDataGuiDoes() {
        val start = graph(
            samples = ramp(100), overlay = IntArray(100) { it }, demod = ByteArray(16), demodStart = 40,
            markerA = 10, markerB = 50, markerC = 70
        )
        val trimmed = PlotEdit.Trim(20, 80).preview(start)
        assertEquals(60, trimmed.samples.size)
        assertEquals(start.samples[20], trimmed.samples[0])
        assertEquals(listOf(0, 30, 70), listOf(trimmed.markerA, trimmed.markerB, trimmed.markerC))
        assertEquals(20, trimmed.demodStart)
        assertFalse(trimmed.overlaysOn)
        assertEquals(start, PlotEdit.Trim(90, 120).preview(start))

        assertEquals(start.overlay.toList(), PlotEdit.Apply.preview(start).samples.toList())
        assertFalse(PlotEdit.OverlayOff.preview(start).overlaysOn)
        assertEquals(start.samples[0] + 3, PlotEdit.Poke(false, 0, 3).preview(start).samples[0])
        assertEquals(start.samples[0], PlotEdit.Poke(true, 0, 3).preview(start).samples[0])
        assertEquals("data grid -x 64 -y 0.5", PlotEdit.Grid(64.0, 0.5).command)
        assertEquals("data grid", PlotEdit.Grid(0.0, 0.0).command)
    }
}
