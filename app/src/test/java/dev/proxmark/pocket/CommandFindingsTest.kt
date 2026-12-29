package dev.proxmark.pocket

import android.os.Looper
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.commands.CommandCatalog
import dev.proxmark.pocket.commands.CommandRisk
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CommandFindingsTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    private fun browse(path: String = "", selected: String? = null) {
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle {
            val root = generateSequence(File("").absoluteFile) { it.parentFile }
                .first { File(it, "third_party/proxmark3/doc/commands.json").isFile }
            model.commandBrowser.catalog =
                CommandCatalog.parse(File(root, "third_party/proxmark3/doc/commands.json").readText())
            model.commandBrowser.path = path
            model.commandBrowser.selected = selected
            model.showCommandBrowser = true
        }
    }

    @Test fun cuttingTheRadioLinkAndRewritingASupercardAreConfirmed() {
        assertTrue(CommandRisk.needsConfirmation("pm5 bwm ble off"))
        assertTrue(CommandRisk.needsConfirmation("pm5 bwm wifi off"))
        assertTrue(CommandRisk.needsConfirmation("hf mf supercard", "hf mf supercard -r"))
        assertTrue(CommandRisk.needsConfirmation("hf mf supercard", "hf mf supercard -u 11223344"))
        assertFalse(CommandRisk.needsConfirmation("hf mf supercard", "hf mf supercard"))
    }

    @Test fun aMacroThatWritesAsksFirst() {
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle {
            model.startDemo()
            model.addTerminalMacro("Blank it", "hf mf cwipe")
            model.navigate(Page.COMMANDS)
        }
        ui.onNodeWithText("Blank it").performClick()
        ui.onNodeWithText("Confirm Blank it?").assertIsDisplayed()
        ui.runOnIdle { assertFalse(model.busy) }
    }

    @Test fun demoModeSaysNothingReachesAReader() {
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle { model.startDemo(); model.navigate(Page.COMMANDS) }
        ui.onNode(hasText("Demo mode", substring = true)).assertIsDisplayed()
    }

    @Test fun aWriteExampleIsNotPutInTheTerminalUnasked() {
        browse(selected = "hf mf csetuid")
        ui.onNodeWithTag("command_form").performScrollToNode(hasText("hf mf csetuid -u 01020304", substring = true))
        ui.onAllNodes(hasText("hf mf csetuid -u 01020304", substring = true)).onFirst().performClick()
        ui.onNodeWithText("This example writes").assertExists()
        ui.runOnIdle { assertEquals("", model.terminalInput) }
    }

    @Test fun backFromACommandKeepsTheListWhereItWas() {
        browse(path = "hf mf")
        ui.onNodeWithTag("command_list").performScrollToNode(hasText("wrbl"))
        ui.onNodeWithText("wrbl").performClick()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("wrbl").assertIsDisplayed()
    }

    // The open picker never reports idle under Robolectric, so the clock and the frames are stepped by hand
    private fun stepPicker() = repeat(5) {
        ui.mainClock.advanceTimeBy(100)
        Thread.sleep(100)
        shadowOf(Looper.getMainLooper()).idle()
        ui.runOnUiThread {
            ShadowDialog.getShownDialogs().filter { it.isShowing }.forEach { dialog ->
                generateSequence(listOf(dialog.window!!.decorView)) { level ->
                    level.filterIsInstance<ViewGroup>().flatMap { group -> List(group.childCount, group::getChildAt) }
                        .ifEmpty { null }
                }.flatten().filterIsInstance<ViewRootForTest>().forEach { it.measureAndLayoutForTest() }
            }
        }
    }

    @Test fun theFilePickerSurvivesTurningThePhone() {
        browse(selected = "hf mf restore")
        ui.onNodeWithTag("command_form").performScrollToNode(hasTestTag("option:-f"))
        ui.mainClock.autoAdvance = false
        ui.onAllNodesWithContentDescription("Choose a file").onFirst().performClick()
        stepPicker()
        ui.activityRule.scenario.recreate()
        stepPicker()
        ui.mainClock.autoAdvance = true
        ui.onNodeWithText("Import…").assertExists()
    }
}
