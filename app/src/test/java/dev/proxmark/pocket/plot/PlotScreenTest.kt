package dev.proxmark.pocket.plot

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.ComposeHost
import dev.proxmark.pocket.WaveformPlotCard
import dev.proxmark.pocket.nativebridge.Pm3Graph
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.ui.PocketTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class PlotScreenTest {
    @get:Rule(order = 0) val host = ComposeHost()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    private val commands = mutableListOf<String>()
    private lateinit var plot: PlotSession

    private fun show(graph: Pm3Graph? = graph(samples = ramp(2000), markerA = 100, markerB = 400),
                     run: (String) -> Unit = {}) {
        ui.setContent {
            val scope = rememberCoroutineScope()
            plot = androidx.compose.runtime.remember {
                PlotSession(scope, object : PlotClient {
                    override val demo = false
                    override val busy = false
                    override suspend fun execute(command: String): Pm3Result {
                        commands.add(command)
                        return Pm3Result(0, "")
                    }
                    override suspend fun export() = graph
                }).also { session -> graph?.let(session::onGraph) }
            }
            PocketTheme(false) { PlotScreen(plot, run) }
        }
    }

    /** What the client was told about the markers: its export here never changes. */
    private fun markerCommands() = commands.filter { it.startsWith("data gui markers") }

    @Test
    fun holdingAndThenDraggingDoesNotPlaceMarkerB() {
        show()
        ui.onNodeWithTag("plot-canvas").performTouchInput {
            down(Offset(centerX, centerY))
            advanceEventTime(1_000)
            moveBy(Offset(-300f, 0f))
            up()
        }
        ui.runOnIdle { assertEquals(emptyList<String>(), markerCommands()) }
    }

    @Test
    fun aLongPressStillPlacesMarkerB() {
        show()
        ui.onNodeWithTag("plot-canvas").performTouchInput {
            down(Offset(centerX, centerY))
            advanceEventTime(1_000)
            up()
        }
        ui.waitForIdle()
        // marker A stays at 100, B goes to the finger
        assertTrue(commands.toString(), markerCommands().single().matches(Regex("data gui markers 100 (?!400 ).*")))
    }

    @Test
    fun theFingerLeftAfterAPinchMovesNoMarker() {
        show()
        ui.onNodeWithText("Markers").performClick()
        ui.onNodeWithText("Marker A").performClick()
        ui.onNodeWithTag("plot-canvas").performTouchInput {
            down(0, Offset(centerX - 100, centerY))
            down(1, Offset(centerX + 100, centerY))
            moveTo(0, Offset(centerX - 200, centerY))
            moveTo(1, Offset(centerX + 200, centerY))
            up(1)
            moveBy(0, Offset(50f, 0f))
            moveBy(0, Offset(50f, 0f))
            up(0)
        }
        ui.runOnIdle { assertEquals(emptyList<String>(), markerCommands()) }
    }

    @Test
    fun picturesOfAnEarlierRunAreRemoved() {
        val app = org.robolectric.RuntimeEnvironment.getApplication() as dev.proxmark.pocket.PocketApplication
        val left = listOf("pm3-gui/face.jpg", "shared-pictures/signature.png").map {
            java.io.File(app.cacheDir, it).apply { parentFile!!.mkdirs(); writeText("x") }
        }
        app.onCreate()
        assertTrue(left.none { it.exists() })
    }

    @Test
    fun trimAsksFirst() {
        show()
        ui.onNodeWithText("Edit").performClick()
        ui.onNodeWithText("Trim (T)").performClick()
        ui.onNodeWithText("1700", substring = true).assertExists()
        ui.runOnIdle { assertEquals(emptyList<String>(), commands) }
        ui.onNodeWithText("Trim").performClick()
        ui.waitForIdle()
        assertEquals(listOf("data gui trim 100 400"), commands)
    }

    @Test
    fun anEmptyPlotOffersToReadASignal() {
        val run = mutableListOf<String>()
        show(graph = null) { run.add(it) }
        ui.onNodeWithText("Read a 125 kHz tag").performClick()
        assertEquals(listOf("lf read"), run)
    }

    @Test
    fun thePageScrollsWithAFingerOnTheWaveform() {
        var scroll: androidx.compose.foundation.ScrollState? = null
        ui.setContent {
            val state = rememberScrollState().also { scroll = it }
            PocketTheme(false) {
                Column(Modifier.verticalScroll(state)) {
                    Spacer(Modifier.height(200.dp))
                    WaveformPlotCard(ramp(2000), onRefresh = {}, onDismiss = {}, modifier = Modifier.testTag("card"))
                    Spacer(Modifier.height(1500.dp))
                }
            }
        }
        ui.onNodeWithTag("waveform").performTouchInput { swipeUp() }
        ui.runOnIdle { assertTrue(scroll!!.value > 0) }
    }
}
