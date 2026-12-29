package dev.proxmark.pocket.plot

import dev.proxmark.pocket.nativebridge.Pm3Graph
import dev.proxmark.pocket.nativebridge.Pm3Result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private class Client(var current: Pm3Graph?) : PlotClient {
    override var demo = false
    var during: (String) -> Unit = {}
    override var busy = false
    val commands = mutableListOf<String>()

    override suspend fun execute(command: String): Pm3Result {
        commands.add(command)
        during(command)
        return Pm3Result(0, "")
    }

    override suspend fun export() = current
}

class PlotSessionSafetyTest {
    private fun session(client: Client, block: suspend CoroutineScope.(PlotSession) -> Unit) = runBlocking {
        val session = PlotSession(this, client, pollMillis = 1)
        session.width = 301
        client.current?.let(session::onGraph)
        block(session)
    }

    private suspend fun settle(check: () -> Boolean) = withTimeout(5_000) { while (!check()) delay(1) }

    @Test
    fun editsQueuedBehindACommandThatReplacedTheCaptureAreDropped() {
        val client = Client(graph(samples = ramp(1000), markerA = 100, markerB = 400))
        session(client) { plot ->
            client.busy = true
            plot.perform(PlotShortcut(PlotAction.TRIM))
            plot.perform(PlotShortcut(PlotAction.GRAPH_UP))
            plot.save("x")
            settle { plot.waiting }
            // the running command was another read
            client.current = graph(samples = IntArray(500) { 7 }, sequence = 2)
            client.busy = false
            settle { plot.pending == 0 && !plot.waiting && plot.idle }
            assertEquals(emptyList<String>(), client.commands)
            assertEquals(500, plot.graph!!.samples.size)
            assertTrue(plot.message!!.text, "changed" in plot.message!!.text)
        }
    }

    @Test
    fun editsStillGoOutWhenTheCommandLeftTheCaptureAlone() {
        val client = Client(graph(samples = ramp(1000), markerA = 100, markerB = 400))
        session(client) { plot ->
            client.busy = true
            plot.perform(PlotShortcut(PlotAction.TRIM))
            settle { plot.waiting }
            client.busy = false
            settle { plot.idle }
            assertEquals(listOf("data gui trim 100 400"), client.commands)
        }
    }

    @Test
    fun theClientsNewsAboutOurOwnEditKeepsTheWaitingOnes() {
        val client = Client(graph(samples = ramp(1000), markerA = 100, markerB = 400))
        session(client) { plot ->
            // the client rounds the poked value off, and says so before the command has ended
            val clamped = ramp(1000).also { it[100] = 127 }
            client.during = { command ->
                if (command.startsWith("data gui poke")) {
                    client.current = graph(samples = clamped, markerA = 100, markerB = 400, sequence = 2)
                    plot.onGraph(client.current!!)
                }
            }
            plot.perform(PlotShortcut(PlotAction.GRAPH_UP))
            plot.save("after")
            settle { plot.idle }
            assertEquals(listOf("data gui poke graph 100 1", "data save -f after"), client.commands)
        }
    }

    @Test
    fun aNegativeMarkerDoesNotCrash() {
        val client = Client(graph(samples = ramp(100), markerA = -5))
        session(client) { plot ->
            plot.perform(PlotShortcut(PlotAction.GRAPH_UP))
            delay(20)
            assertEquals(emptyList<String>(), client.commands)
            assertTrue(plot.message!!.error)
        }
    }

    @Test
    fun savingSaysWhatHappensAndSavesOnce() {
        val client = Client(null)
        session(client) { plot ->
            plot.save("a")
            assertEquals("There is nothing in the graph buffer.", plot.message!!.text)
            client.current = graph(samples = ramp(100))
            plot.onGraph(client.current!!)
            client.busy = true
            plot.save("b")
            assertTrue(plot.message!!.text, "when the running command" in plot.message!!.text)
            plot.save("c")
            client.busy = false
            settle { plot.idle }
            assertEquals(listOf("data save -f b"), client.commands)
        }
    }
}
