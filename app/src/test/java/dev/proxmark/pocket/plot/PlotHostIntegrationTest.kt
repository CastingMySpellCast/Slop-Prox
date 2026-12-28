package dev.proxmark.pocket.plot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.proxmark.pocket.FakeReader
import dev.proxmark.pocket.HostPm3Launcher
import dev.proxmark.pocket.SessionController
import dev.proxmark.pocket.nativebridge.Pm3Graph
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The plot and picture windows of a whole session over the real Iceman client:
 * edits go out as "data gui" verbs and the client's graph is read back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlotHostIntegrationTest {
    private lateinit var root: File
    private lateinit var launcher: HostPm3Launcher
    private lateinit var controller: SessionController
    private val plot get() = controller.plot

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        root = Files.createTempDirectory("pm3-plot-test-").toFile()
        launcher = HostPm3Launcher(root)
        val session = Pm3SessionManager(
            context, nativeEngine = ProcessPm3Engine(launcher), resourceExtractor = { launcher.homeDir }
        )
        controller = SessionController(context, session, launcher.guiDir)
        await("the client to start") { controller.resourcesReady }
    }

    @After
    fun tearDown() {
        controller.session.killClient()
        shadowOf(Looper.getMainLooper()).idle()
        controller.scope.cancel()
        root.deleteRecursively()
    }

    private fun await(what: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            main.idleFor(Duration.ofMillis(20))
            if (condition()) return
            if (System.nanoTime() > deadline) fail("Timed out waiting for $what:\n" + controller.output.takeLast(3000))
            Thread.sleep(5)
        }
    }

    private fun settle(what: String) = await(what) {
        controller.progress == null && plot.idle && !controller.session.isBusy
    }

    private fun run(command: String) {
        controller.executeCommand(command)
        settle("`$command`")
    }

    /** What the client holds, without the app's previews. */
    private fun clientGraph(): Pm3Graph = runBlocking {
        controller.session.execute("data gui export") {}
        assertNotNull("no export", Pm3Graph.read(File(launcher.guiDir, "graph.bin")))
        Pm3Graph.read(File(launcher.guiDir, "graph.bin"))!!
    }

    private val trace get() = File(launcher.shareDir, "traces/lf_EM4102-clamshell.pm3").absolutePath

    private fun loadTraceAndOpen() {
        run("data load -f $trace")
        controller.executeCommand("data plot")
        await("the plot to open") { plot.isOpen }
        settle("data plot")
        plot.width = 400
        await("the trace") { (plot.graph?.samples?.size ?: 0) > 1000 }
    }

    @Test
    fun editsGoThroughDataGuiAndComeBack() {
        loadTraceAndOpen()
        val original = clientGraph()

        plot.setMarker(0, 100)
        plot.setMarker(1, 420)
        plot.perform(PlotShortcut(PlotAction.GRAPH_UP, ctrl = true))
        plot.perform(PlotShortcut(PlotAction.OP_UP))
        settle("markers and pokes")
        var client = clientGraph()
        assertEquals(100 to 420, client.markerA to client.markerB)
        assertEquals(original.samples[100] + 5, client.samples[100])
        // the operation buffer is not exported, the app remembers its own edits
        assertEquals(original.samples[100] + 1, plot.operationValue(100))
        assertEquals(100 to 420, plot.graph!!.markerA to plot.graph!!.markerB)

        run("lf em 410x demod")
        val demod = clientGraph()
        assertTrue("no demod: ${demod.demod.size}", PlotMath.demodVisible(demod))
        plot.perform(PlotShortcut(PlotAction.DEMOD_RIGHT))
        plot.perform(PlotShortcut(PlotAction.DEMOD_RIGHT))
        settle("demod shift")
        assertEquals(demod.demodStart + 2, clientGraph().demodStart)

        plot.perform(PlotShortcut(PlotAction.TOGGLE_GRID))
        settle("grid off")
        assertEquals(0.0, clientGraph().gridX, 0.0)
        plot.perform(PlotShortcut(PlotAction.TOGGLE_GRID))
        settle("grid on")
        assertEquals(demod.gridX, clientGraph().gridX, 0.0)

        plot.autocorrelate(4000)
        settle("autocorrelation")
        assertTrue(clientGraph().overlaysOn)
        plot.askEdge(25)
        settle("edge detection")
        assertTrue(plot.graph!!.overlaysOn)
        plot.directionalThreshold(20, -20)
        settle("threshold")
        client = clientGraph()
        assertTrue(client.overlaysOn)
        assertTrue(client.overlay.all { it in -1..1 })
        plot.applyOverlay()
        settle("apply")
        assertArrayEquals(client.overlay, clientGraph().samples)
        plot.overlayOff()
        settle("overlay off")
        assertFalse(clientGraph().overlaysOn)

        run("data load -f $trace")
        plot.setMarker(0, 1000)
        plot.setMarker(1, 3000)
        settle("trim markers")
        val before = clientGraph().samples
        plot.perform(PlotShortcut(PlotAction.TRIM))
        settle("trim")
        client = clientGraph()
        assertArrayEquals(before.copyOfRange(1000, 3000), client.samples)
        assertEquals(0 to 2000, client.markerA to client.markerB)
        assertArrayEquals(client.samples, plot.graph!!.samples)

        plot.save("trimmed;hw version")
        await("the save") { plot.message?.text?.contains("Saved") == true }
        settle("save")
        val saved = File(Regex("`(.+)`").find(plot.message!!.text)!!.groupValues[1])
        assertTrue(saved.path, saved.isFile && saved.name.startsWith("trimmed_hw_version"))
        assertArrayEquals(client.samples, saved.readText().trim().lines().map { it.toInt() }.toIntArray())
        // -n: loading removes the DC offset otherwise
        run("data load -n -f ${saved.absolutePath}")
        assertArrayEquals(client.samples, clientGraph().samples)

        // closing tells the client, which then stops publishing the plot
        plot.close()
        settle("close")
        val sequence = clientGraph().sequence
        runBlocking { controller.session.execute("data gui markers 1 2 0 0") {} }
        assertEquals(sequence, Pm3Graph.read(File(launcher.guiDir, "graph.bin"))!!.sequence)
    }

    @Test
    fun theClientOpensAndHidesThePlot() {
        loadTraceAndOpen()
        run("data hide")
        await("the plot to close") { !plot.isOpen }
        plot.open()
        settle("reopening")
        assertTrue(plot.isOpen)
        assertTrue(controller.showWaveformPlot)

        controller.session.killClient()
        await("the plot to go with the client") { !plot.isOpen && plot.graph == null }
    }

    @Test
    fun hwTuneShowsItsSweepWithItsMarkers() {
        FakeReader().use { reader ->
            run("hw connect -p tcp:127.0.0.1:${reader.port}")
            await("the connection") { controller.hardwareConnected }
            run("hw tune")
            await("the sweep") { plot.isOpen && plot.graph?.samples?.size == 256 }
            // the orange and blue lines its output names, at 125 and 134 kHz
            assertEquals(95 to 88, plot.graph!!.markerC to plot.graph!!.markerD)
            // the simulator peaks at 66 (33.8 V) next to divisor 95; the client centres the sweep on 128
            assertEquals(66 - 128, plot.graph!!.samples[94])
        }
    }

    @Test
    fun editsWaitForARunningCommandWithoutAbortingIt() {
        run("data load -f $trace")
        File(launcher.userDir, "luascripts").mkdirs()
        File(launcher.userDir, "luascripts/spin.lua").writeText(
            "print('spinning')\nwhile not core.kbd_enter_pressed() do end\nprint('stopped')\n"
        )
        controller.executeCommand("script run spin")
        await("the script") { "spinning" in controller.output }

        plot.setMarker(0, 123)
        plot.perform(PlotShortcut(PlotAction.GRAPH_UP))
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            Thread.sleep(20)
        }
        // nothing was written to the client, so the script still runs
        assertTrue(controller.progress != null && plot.waiting)
        assertEquals(2, plot.pending)
        assertFalse(controller.output.contains("stopped"))

        controller.cancel()
        settle("the queued edits")
        assertTrue(controller.output.contains("stopped"))
        val client = clientGraph()
        assertEquals(123, client.markerA)
    }

    /** A 16x12 lossless JPEG 2000 image, pixel (x, y) = (16x, 20y, 128), like an e-passport face. */
    private val face = Base64.getDecoder().decode(
        "AAAADGpQICANCocKAAAAFGZ0eXBqcDIgAAAAAGpwMiAAAAAtanAyaAAAABZpaGRyAAAADAAAABAAAwcHAAAAAAAPY29scgEAAAAA" +
            "ABAAAADSanAyY/9P/1EALwAAAAAAEAAAAAwAAAAAAAAAAAAAABAAAAAMAAAAAAAAAAAAAwcBAQcBAQcBAf9SAAwAAAABAAMEBAAB" +
            "/1wADUBASEhQSEhQSEhQ/2QAJQABQ3JlYXRlZCBieSBPcGVuSlBFRyB2ZXJzaW9uIDIuNS40/5AACgAAAAAAUQAB/5PfgCAJVu+7" +
            "34AoBpFbOY+Ax9oGAA0CBaA+EMAI/3+Aw+oEABv0pQuh9QIADL8wS4DB84QANp0on6D5wwBAjgC/kHeA/9k="
    )

    @Test
    fun picturesFromCardsAreShown() {
        val png = ByteArrayOutputStream().also {
            Bitmap.createBitmap(6, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(200, 40, 10)) }
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        val type = "image/png".toByteArray()
        val record = byteArrayOf(0xD2.toByte(), type.size.toByte(), png.size.toByte()) + type + png
        run("nfc decode -d ${record.joinToString("") { "%02x".format(it) }}")
        val gallery = controller.gallery
        await("the NDEF image") { gallery.shown && gallery.pictures.size == 1 }
        assertEquals("NDEF image", gallery.pictures[0].title)
        val shown = decodePicture(gallery.file(gallery.pictures[0]))!!
        assertEquals(6 to 4, shown.width to shown.height)

        // an e-passport dump read back offline: a JPEG 2000 face, converted by the client
        val dump = File(root, "passport").apply { mkdirs() }
        fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        File(dump, "EF_COM.BIN").writeBytes(hex("60035C0175"))
        File(dump, "EF_SOD.BIN").writeBytes(hex("77023000"))
        File(dump, "EF_DG2.BIN").writeBytes(hex("7500AABBCC") + face)
        run("hf emrtd info --dir ${dump.absolutePath} -i")
        // the dump starts with an empty viewer, the NDEF image is gone
        await("the face") { gallery.pictures.size == 1 && gallery.pictures[0].title.startsWith("DG2") }
        val picture = gallery.file(gallery.pictures[0])
        assertEquals(PictureFormat.BMP, PictureFormat.of(picture))
        val decoded = decodePicture(picture)!!
        assertEquals(16 to 12, decoded.width to decoded.height)
        assertEquals(Color.rgb(240, 220, 128), decoded.bitmap.getPixel(15, 11))

        controller.session.killClient()
        await("the pictures to go with the client") { gallery.pictures.isEmpty() && !gallery.shown }
    }
}
