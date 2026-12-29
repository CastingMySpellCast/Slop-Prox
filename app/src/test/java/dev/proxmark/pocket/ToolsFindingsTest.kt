package dev.proxmark.pocket

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.tools.ParamFileKind
import dev.proxmark.pocket.tools.ToolCatalog
import dev.proxmark.pocket.tools.ToolCategory
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class ToolsFindingsTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    private fun openCatalog(category: ToolCategory) {
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle {
            model.refreshResourcesState(force = true)
            model.navigate(Page.TOOLS)
            model.openCatalog(category)
        }
    }

    private fun scrollTo(text: String) =
        ui.onNode(hasTestTag("tools_lazy_list")).performScrollToNode(hasText(text))

    @Test fun aScriptDoesNotRunWithoutAYes() {
        val script = File(Pm3Resources.pm3Dir(RuntimeEnvironment.getApplication()), "luascripts/wipe_all.lua")
        script.parentFile!!.mkdirs()
        script.writeText("print('gone')")
        openCatalog(ToolCategory.SCRIPTS)
        ui.waitUntil(10_000) { runCatching { scrollTo("wipe_all.lua") }.isSuccess }
        ui.onNodeWithText("wipe_all.lua").performClick()
        ui.onNodeWithText("Run").performScrollTo().performClick()
        ui.onNodeWithText("Confirm wipe_all.lua?").assertIsDisplayed()
        ui.runOnIdle { assertFalse(model.busy); assertEquals("", model.plainOutputText().trim()) }
        ui.onNodeWithText("Cancel").performClick()
        // the sheet is still there to change the arguments or read the source
        ui.onNodeWithText("View Source").assertExists()
    }

    @Test fun cancellingAWriteKeepsWhatWasTyped() {
        val tool = ToolCategory.entries.flatMap { ToolCatalog.byCategory(it) }
            .first { it.destructive && it.params.any { p -> !p.isFlagOnly && p.choices.isEmpty() && p.fileKind == ParamFileKind.NONE } }
        openCatalog(tool.category)
        scrollTo(tool.title)
        ui.onNodeWithText(tool.title).performClick()
        val fields = tool.params.filter { !it.isFlagOnly && it.choices.isEmpty() }
        fields.forEachIndexed { index, param ->
            val label = if (param.required) "${param.label} *" else param.label
            val value = if (index == 0) "1234" else param.defaultValue.ifBlank { "1234" }
            ui.onNode(hasSetTextAction() and hasText(label)).performScrollTo().performTextReplacement(value)
        }
        ui.onNodeWithText("Run").performScrollTo().performClick()
        ui.onNodeWithText("Confirm ${tool.title}?").assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()
        ui.onAllNodes(hasSetTextAction() and hasText("1234", substring = true)).onFirst().assertExists()
    }
}
