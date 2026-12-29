package dev.proxmark.pocket

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasText
import androidx.activity.compose.setContent
import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.proxmark.pocket.firmware.FirmwarePlatform
import dev.proxmark.pocket.firmware.FlashParts
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BoardChoiceTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun content(body: @androidx.compose.runtime.Composable () -> Unit) {
        ui.runOnUiThread { ui.activity.setContent { Surface { body() } } }
        ui.waitForIdle()
    }

    private val platforms = listOf("rdv4", "rdv4-bt", "generic", "generic-256", "easy", "ultimate", "pm5", "pm5-bwm")
        .map { FirmwarePlatform(id = it, name = "Board $it") }

    private fun there(text: String) = ui.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()

    private var picked: String? = null

    private fun show(selected: String? = null, connected: Boolean = false) = content {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            PlatformChoices(platforms, selected, selected, connected, "Matches") { picked = it }
        }
    }

    @Test fun theCommonBoardsComeFirstAndTheRestOnRequest() {
        show()
        ui.onNodeWithText("If it will not connect, choose it here.", substring = true).assertExists()
        ui.onNodeWithText("sold as Proxmark3 Easy", substring = true).assertExists()
        assertEquals(false, there("Board ultimate"))
        ui.onNodeWithText("Other boards").performScrollTo().performClick()
        ui.onNodeWithText("Board ultimate").performScrollTo().performClick()
        assertEquals("ultimate", picked)
    }

    @Test fun anUncommonBoardInUseIsNotHidden() {
        show(selected = "generic-256", connected = true)
        ui.onNodeWithText("Board generic-256").assertExists()
        assertEquals(false, there("Connect your reader"))
    }

    @Test fun whatToWriteIsSaidInPlainWords() {
        var chosen: FlashParts? = null
        content { Column { FlashPartChoices(FlashParts.FULLIMAGE) { chosen = it } } }
        ui.onNodeWithText("Start-up code and normal update").performClick()
        assertEquals(FlashParts.ALL, chosen)
        ui.onNodeWithText("pm3-flash-fullimage", substring = true).assertExists()
    }
}
