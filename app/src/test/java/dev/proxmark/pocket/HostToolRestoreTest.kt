package dev.proxmark.pocket

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.proxmark.pocket.tools.HostToolCatalog
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HostToolRestoreTest {
    private val ui = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(ComposeHost()).around(ui)

    @Test fun aRunThatDiedWithTheProcessIsNotShownAsRunning() {
        val app = RuntimeEnvironment.getApplication() as PocketApplication
        var model by mutableStateOf(PocketModel(app))
        val tool = HostToolCatalog.forBinary("some_tool")
        val restoring = StateRestorationTester(ui)
        restoring.setContent { HostToolRunSheet(model, tool) {} }
        ui.onNodeWithText("Run").performClick()
        ui.onNodeWithText("Close").assertExists()

        ui.runOnIdle {
            val field = PocketApplication::class.java.getDeclaredField("sessionController\$delegate")
            field.isAccessible = true
            field.set(app, lazy { SessionController(app.applicationContext) })
            model = PocketModel(app)
        }
        restoring.emulateSavedInstanceStateRestore()

        ui.onAllNodesWithText("Running some_tool…").assertCountEquals(0)
        ui.onNodeWithText("Run").assertExists()
    }
}
