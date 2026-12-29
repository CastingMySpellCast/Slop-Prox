package dev.proxmark.pocket

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A novice who has no reader yet, or has just connected, is told what to do next. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h900dp")
class NoviceNextStepTest {
    private val ui = createAndroidComposeRule<MainActivity>()

    @get:Rule val rules: RuleChain = RuleChain.outerRule(FreshViewModels()).around(ui)

    private val model by lazy { androidx.lifecycle.ViewModelProvider(ui.activity)[PocketModel::class.java] }

    @Test fun thePassportPageSaysAtTheTopThatItNeedsAProxmark() {
        ui.runOnIdle { model.navigate(Page.PASSPORT) }
        ui.onNodeWithText("needs a Proxmark3", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Connect device").performClick()
        ui.onNodeWithText("Connect Proxmark").assertExists()
    }

    @Test fun theGuideCoversEveryWayToConnectAndWhatComesAfter() {
        ui.runOnIdle { model.navigate(Page.GUIDE) }
        for (title in listOf("USB cable", "Bluetooth LE (Proxmark5)", "Wi-Fi", "After connecting")) {
            ui.onNodeWithText(title).performScrollTo().assertIsDisplayed()
        }
        ui.onNodeWithText("use a blank of the right kind", substring = true).assertExists()
    }

    @Test fun theEmptyWalletOffersToConnectInsteadOfADeadScanButton() {
        ui.runOnIdle { model.navigate(Page.CARDS) }
        ui.onNodeWithText("Scan a tag").assertDoesNotExist()
        ui.onNodeWithText("Connect device").performScrollTo().performClick()
        ui.onNodeWithText("Connect Proxmark").assertExists()
    }

    @Test fun firmwareInfoLeadsToTheFirmwarePage() {
        ui.runOnIdle { model.startDemo() }
        awaitOnMain("the demo reader", 20_000) { model.connected && !model.busy }
        ui.runOnIdle {
            model.select(TestKind.FIRMWARE)
            model.runCheck()
        }
        awaitOnMain("the report", 20_000) { model.result != null && !model.busy }
        ui.onNodeWithText("Open Firmware page").performScrollTo().performClick()
        ui.waitForIdle()
        ui.runOnIdle { org.junit.Assert.assertEquals(Page.FIRMWARE, model.page) }
    }
}
