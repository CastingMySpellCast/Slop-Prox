package dev.proxmark.pocket

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.tools.HostToolCatalog
import dev.proxmark.pocket.tools.ToolCategory
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HostToolsFindingsTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    private fun scripts(vararg tools: String) {
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle {
            model.refreshResourcesState(force = true)
            model.navigate(Page.TOOLS)
            model.openCatalog(ToolCategory.SCRIPTS)
        }
        ui.waitForIdle()
        ui.waitUntil(10_000) { model.resourcesReady && model.resourcesRefreshJob?.isActive != true }
        ui.runOnIdle { model.hostToolNames = tools.toList() }
    }

    private fun open(row: String) {
        ui.onNode(hasTestTag("tools_lazy_list")).performScrollToNode(hasText(row))
        ui.onNodeWithText(row).performClick()
    }

    @Test fun hexTypedInGroupsIsReadWhole() {
        val tool = HostToolCatalog.forBinary("mfkey32")
        val args = tool.buildArgs(tool.params.associate { it.id to "DE AD BE EF" })
        assertEquals(List(6) { "DEADBEEF" }, args)
    }

    @Test fun buildingTheHitagTableAsksFirst() {
        scripts("ht2crack2buildtable")
        open("ht2crack2buildtable")
        ui.onNodeWithText("Run").performScrollTo().performClick()
        ui.onNodeWithText("Run ht2crack2buildtable?").assertIsDisplayed()
    }

    @Test fun aShellIsNotStartedWithNothingToDo() {
        scripts("bash")
        open("bash")
        ui.onNodeWithText("Run").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("MIFARE Ultralight / DESFire brute-force").assertDoesNotExist()
    }

    @Test fun reopeningARunningToolShowsItsOutputAndStop() {
        scripts("mfkey64")
        ui.runOnIdle {
            model.lastHostRun = "mfkey64" to model.outputTotalChars
            model.controller.activeCommandLabel = "mfkey64"
            model.controller.appendOutput("Found Key: [ A0A1A2A3A4A5 ]\n")
        }
        open("mfkey64")
        ui.onNodeWithText("Stop").assertExists()
        ui.onNode(hasText("A0A1A2A3A4A5", substring = true)).assertExists()
    }

    @Test fun aScriptSaysWhatItDoes() {
        val dir = File(Pm3Resources.pm3Dir(RuntimeEnvironment.getApplication()), "luascripts")
        dir.mkdirs()
        File(dir, "greet.lua").writeText("desc = [[\nSays hello to the card\n]]\n")
        scripts()
        ui.waitUntil(10_000) { "greet.lua" in model.luaScripts }
        open("greet.lua")
        ui.onAllNodes(hasText("Says hello to the card")).assertCountAtLeast()
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteractionCollection.assertCountAtLeast() {
        check(fetchSemanticsNodes().isNotEmpty()) { "Not shown" }
    }
}
