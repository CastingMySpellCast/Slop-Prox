package dev.proxmark.pocket

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h900dp")
class RecoveryHelpTest {
    private val ui = createAndroidComposeRule<MainActivity>()

    @get:Rule val rules: RuleChain = RuleChain.outerRule(FreshViewModels()).around(ui)

    @Test fun connectionProblemsSayHowToRecoverAnInterruptedUpdate() {
        ui.runOnIdle {
            androidx.lifecycle.ViewModelProvider(ui.activity)[PocketModel::class.java].navigate(Page.HELP_CONNECTION)
        }
        ui.onNodeWithText("hold its button while you plug it in", substring = true).assertExists()
        ui.onNodeWithText("Tools → Firmware", substring = true).assertExists()
    }
}
