package dev.proxmark.pocket

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.WorkflowContext
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CommandsReviewTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    private fun idle() = ui.waitUntil(10_000) { !model.busy }

    private fun steps() = ui.runOnIdle { model.workflow.nextSteps(model.connected) }

    @Test fun aWritingStepOnTheCommandsPageShowsTheFullWarning() {
        idle()
        ui.runOnIdle { model.startDemo(); model.runTerminalCommand("auto") }
        idle()
        ui.runOnIdle { model.executeGuidedStep(model.workflow.nextSteps(true).first()) }
        idle()
        ui.runOnIdle { model.navigate(Page.COMMANDS) }
        val write = steps().first { it.isDestructive && it.phoneNfcKind == null }
        ui.onNodeWithText(write.title).performScrollTo().performClick()
        ui.onNodeWithText("Card & Antenna Placement").assertExists()
    }

    @Test fun aReaderStepChipWithoutAReaderLeadsToConnecting() {
        idle()
        ui.runOnIdle {
            model.disconnect()
            model.controller.workflow = TagWorkflowEngine.ingest(
                WorkflowContext(), "lf em 410x reader", "[+] EM 410x ID 0F0368568B"
            )
            model.navigate(Page.COMMANDS)
        }
        idle()
        val step = steps().first { it.needsReader && it.phoneNfcKind == null }
        val closed = ui.runOnIdle { model.picker }
        ui.onNodeWithText(step.title).performScrollTo().performClick()
        ui.waitForIdle()
        // The chip leads to connecting a reader, like the command chips above it.
        ui.runOnIdle { org.junit.Assert.assertNotEquals(closed, model.picker) }
    }

    @Test fun forceResetOfAHardwareCheckWaitsForTheStopToHaveHadItsChance() {
        idle()
        ui.runOnIdle { model.startDemo(); model.navigate(Page.COMMANDS) }
        ui.onNodeWithText("Show").performScrollTo().performClick()
        ui.runOnIdle { model.controller.progress = "Running hw ping…" }
        ui.mainClock.autoAdvance = false
        ui.runOnIdle { model.controller.cancelRequested = true }
        ui.mainClock.advanceTimeByFrame()
        ui.mainClock.advanceTimeByFrame()
        ui.onNodeWithText("Force Reset").assertDoesNotExist()
        ui.mainClock.advanceTimeBy(2500)
        ui.onAllNodesWithText("Force Reset").assertCountEquals(2)
        ui.mainClock.autoAdvance = true
        ui.runOnIdle { model.controller.cancelRequested = false; model.controller.progress = null }
    }
}
