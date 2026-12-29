package dev.proxmark.pocket

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A short window stands in for a small phone with its keyboard up. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h480dp-xhdpi")
class TerminalInputStaysInViewTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    @Test
    fun suggestionsThatAppearDoNotPushTheFocusedFieldOutOfView() {
        ui.runOnIdle { model.runTerminalCommand("hw version") }
        ui.waitUntil(20_000) { !model.busy }
        ui.runOnIdle { model.navigate(Page.COMMANDS) }
        val field = ui.onNode(hasSetTextAction() and hasText("Type any pm3 command", substring = true))
        field.performScrollTo().performClick()
        ui.waitForIdle()

        // the earlier command is now offered above the field
        ui.runOnIdle { model.terminalInput = "hw" }
        ui.waitForIdle()

        val typed = ui.onNode(hasSetTextAction() and hasText("hw")).fetchSemanticsNode()
        // all of it, not a sliver at the edge: bounds are clipped to what shows
        assertEquals(typed.size.height.toFloat(), typed.boundsInRoot.height, 1f)
    }
}
