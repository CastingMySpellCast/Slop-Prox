package dev.proxmark.pocket

import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.tools.ToolCategory
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Android kills the app in the background and brings it back with only the saved state. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProcessDeathTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createEmptyComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var rig: ProcessDeathRig
    private val model get() = rig.model

    @Before fun start() {
        context.getSharedPreferences("pocket", Context.MODE_PRIVATE).edit().clear().commit()
        rig = ProcessDeathRig(ui)
    }

    private fun list() = ui.onNode(hasTestTag("tools_lazy_list"))
    private fun scrollTo(text: String) { list().performScrollToNode(hasText(text)) }
    /** Lets background work deliver its answer to the main thread. */
    private fun until(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            ui.waitForIdle()
            if (condition()) return
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Not reached. busy=${model.busy} page=${model.page}")
            }
            Thread.sleep(10)
        }
    }
    private fun waitFor(text: String) = until { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    private fun gone(text: String) = ui.onAllNodesWithText(text).assertCountEquals(0)

    @Test fun everyPageComesBack() {
        for (page in Page.available) {
            ui.runOnIdle {
                model.navigate(Page.start)
                model.navigate(page)
            }
            rig.killAndRestore()
            ui.runOnIdle { assertEquals(page, model.page) }
        }
    }

    @Test fun aClearConfirmationOverDemoReportsDoesNotComeBackOverTheRealOnes() {
        History(context.getSharedPreferences("pocket", Context.MODE_PRIVATE))
            .save(listOf(Report(TestKind.LINK, "Reader", "1 ms average", emptyList(), emptyList(), timestamp = 1)))
        rig.killAndRestore()
        ui.runOnIdle { model.startDemo() }
        until { model.demo && !model.busy }
        ui.runOnIdle { model.select(TestKind.LINK); model.runCheck() }
        until { !model.busy && model.visibleHistory.isNotEmpty() }
        ui.runOnIdle { model.navigate(Page.start); model.navigate(Page.CARDS); model.navigate(Page.HISTORY) }
        ui.onNodeWithContentDescription("Clear history").performClick()
        ui.onNodeWithText("Clear history?").assertExists()
        rig.killAndRestore()
        gone("Clear history?")
    }

    @Test fun aScriptDeletedWhileTheAppWasAwayIsNotOfferedToRun() {
        val script = File(Pm3Resources.pm3Dir(context), "luascripts/mine.lua")
        script.parentFile!!.mkdirs()
        script.writeText("print('hi')")
        openScripts()
        until { runCatching { scrollTo("mine.lua") }.isSuccess }
        ui.onNodeWithText("mine.lua").performClick()
        ui.onNodeWithText("View Source").assertExists()
        script.delete()
        rig.killAndRestore()
        gone("View Source")
        gone("Run")
    }

    @Test fun anOutputFileDeletedWhileTheAppWasAwayIsNotOfferedToShare() {
        val file = File(Pm3Resources.pm3Dir(context).apply { mkdirs() }, "report.csv")
        file.writeText("a,b")
        openScripts()
        until {
            runCatching { scrollTo("report.csv") }.isSuccess
        }
        ui.onNodeWithText("report.csv").performClick()
        ui.onNodeWithText("Share").assertExists()
        file.delete()
        rig.killAndRestore()
        gone("Share")
    }

    @Test fun aDictionaryDeletedWhileTheAppWasAwayIsNotShownAsAnEmptyOne() {
        ui.runOnIdle { model.navigate(Page.CARDS); model.navigate(Page.VAULT) }
        ui.onNodeWithText("Dictionaries", substring = true).performClick()
        scrollTo("New .dic")
        ui.onNodeWithText("New .dic").performClick()
        ui.onNodeWithText("Create").performScrollTo().performClick()
        waitFor("Autopwn card")
        File(Pm3Resources.pm3Dir(context), "dictionaries/custom_keys.dic").delete()
        rig.killAndRestore()
        gone("Autopwn card")
    }

    private fun openScripts() = ui.runOnIdle {
        model.refreshResourcesState(force = true)
        model.navigate(Page.TOOLS)
        model.openCatalog(ToolCategory.SCRIPTS)
    }
}
