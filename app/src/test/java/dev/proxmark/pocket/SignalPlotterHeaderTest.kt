package dev.proxmark.pocket

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SignalPlotterHeaderTest {
    @get:Rule(order = 0) val host = ComposeHost()
    @get:Rule(order = 1) val ui = createComposeRule()

    @Test fun theButtonsDoNotSqueezeTheTitleOnASmallPhone() {
        ui.setContent {
            MaterialTheme {
                WaveformPlotCard(
                    samples = IntArray(100) { it % 7 }, onRefresh = {}, onSaveWave = {},
                    onDismiss = {}, onOpenPlot = {}
                )
            }
        }
        val title = ui.onNodeWithText("Captured signal").getUnclippedBoundsInRoot()
        assertTrue("the title wraps: $title", title.bottom - title.top < 30.dp)
    }
}
