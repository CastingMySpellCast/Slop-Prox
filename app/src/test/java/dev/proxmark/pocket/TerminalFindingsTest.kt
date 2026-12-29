package dev.proxmark.pocket

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalFindingsTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    private fun open() {
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle { model.navigate(Page.COMMANDS) }
    }

    private fun print(lines: List<String>) =
        ui.runOnIdle { model.controller.appendOutput(lines.joinToString("") { "$it\n" }) }

    private fun scrollUp() = ui.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown() }

    private val input get() = ui.onNode(hasSetTextAction() and !hasText("Find in terminal", substring = true))

    @Test fun typingAfterAReplacedLineGoesToItsEnd() {
        open()
        input.performTextInput("hf ")
        ui.runOnIdle { model.terminalInput = "hf mf info " }
        input.performTextInput("-v")
        ui.runOnIdle { assertEquals("hf mf info -v", model.terminalInput) }
    }

    @Test fun theCommonCommandsAreAmongTheFirstSuggestions() {
        val words = listOf("14b", "14c", "15", "aaa", "bbb", "ccc", "ddd", "eee", "fff", "ggg", "hhh", "iii", "mf", "mfu", "search")
        assertEquals(listOf("search", "mf", "mfu", "15"), commonFirst(words) { it }.take(4))
        assertEquals(words.size, commonFirst(words) { it }.size)
    }

    @Test fun aReaderCommandChipWithoutAReaderLeadsToConnecting() {
        open()
        ui.onNodeWithText("lf search").performScrollTo().performClick()
        ui.onNodeWithText("Connect Proxmark").assertExists()
        ui.runOnIdle { assertFalse(model.busy); assertEquals("", model.plainOutputText().trim()) }
    }

    @Test fun clearingShowsNewOutputAgainAfterScrollingUp() {
        open()
        print((1..200).map { "line $it" })
        scrollUp()
        ui.onNodeWithText("↓ Follow").assertIsDisplayed()
        ui.onNodeWithText("Clear").performClick()
        print((1..200).map { "new $it" })
        ui.onNodeWithText("new 200").assertIsDisplayed()
    }

    @Test fun aNewMatchDoesNotMoveTheViewAndClosingFindReturnsToTheEnd() {
        open()
        print(listOf("needle first") + (1..200).map { "line $it" })
        ui.onNodeWithText("Find").performClick()
        ui.onNode(hasSetTextAction() and hasText("Find in terminal", substring = true)).performTextInput("needle")
        ui.onNodeWithText("needle first").assertIsDisplayed()
        ui.onNodeWithContentDescription("Next match").performClick()
        print((1..100).map { "more $it" } + "needle last")
        ui.onNodeWithText("needle first").assertIsDisplayed()
        ui.onNodeWithText("Close Find").performClick()
        ui.onNodeWithText("needle last").assertIsDisplayed()
    }

    @Test fun largerTextKeepsTheNewestLineInView() {
        open()
        print((1..200).map { "line $it" })
        repeat(4) { ui.onNodeWithContentDescription("Larger text").performScrollTo().performClick() }
        ui.onNodeWithText("line 200").assertIsDisplayed()
    }

    @Test fun wrappingIsRemembered() {
        open()
        ui.onNodeWithText("Wrap ✓").performClick()
        ui.onNodeWithText("Wrap").assertExists()
        ui.runOnIdle {
            assertFalse(ui.activity.getSharedPreferences("pocket", 0).getBoolean("term_wrap", true))
        }
    }

    @Test fun savingTheLogSaysWhere() {
        open()
        print(listOf("something"))
        ui.onNodeWithText("Save log").performScrollTo().performClick()
        ui.runOnIdle { assert(model.notice!!.text.contains("logs/session_")) { model.notice!!.text } }
    }

    @Test fun aMacroIsNotDeletedWithoutAYesAndNoneIsDroppedAtTheLimit() {
        open()
        val before = model.terminalMacros.size
        ui.onNodeWithText("Macros").performScrollTo().performClick()
        ui.onAllNodesWithContentDescription("Delete macro")[0].performScrollTo().performClick()
        ui.onNodeWithText("Delete macro?").assertIsDisplayed()
        ui.runOnIdle { assertEquals(before, model.terminalMacros.size) }
        ui.onNodeWithText("Delete").performClick()
        ui.runOnIdle {
            assertEquals(before - 1, model.terminalMacros.size)
            var number = 0
            while (model.terminalMacros.size < 40) model.addTerminalMacro("m${number++}", "help")
            val oldest = model.terminalMacros.last()
            model.addTerminalMacro("one too many", "help")
            assertEquals(oldest, model.terminalMacros.last())
        }
        ui.onNodeWithText("Save Macro").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("40 macros is the most", substring = true).assertExists()
    }
}
