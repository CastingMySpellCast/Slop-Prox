package dev.proxmark.pocket

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The History page with stored reports: clearing (audit F04) and empty charts (F06). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HistoryScreenTest {
    private val ui = createAndroidComposeRule<MainActivity>()

    private fun link(n: Int, samples: List<Int>) =
        Report(TestKind.LINK, "Reader", "$n ms average", listOf("Replies" to "$n of $n"), samples, timestamp = n.toLong())

    // stored before the activity starts, as an earlier run of the app would have left them
    private val seed = object : ExternalResource() {
        override fun before() {
            // AndroidX keeps one factory per JVM, bound to the first test's Application: drop it, or
            // the model reads that test's preferences instead of the ones stored here
            ViewModelProvider.AndroidViewModelFactory::class.java.getDeclaredField("_instance")
                .apply { isAccessible = true }.set(null, null)
            val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("pocket", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            History(prefs).save(listOf(link(3, listOf(3, 4, 5)), link(2, listOf(7)), link(1, emptyList())))
        }
    }

    @get:Rule val rules: RuleChain = RuleChain.outerRule(seed).around(ui)

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]
    private fun tap(label: String) { ui.onNodeWithText(label).performClick() }
    private fun trash() = ui.onNodeWithContentDescription("Clear history")
    private fun open(summary: String) { tap("History"); tap(summary) }
    private fun back() { ui.onNodeWithContentDescription("Back").performClick() }
    private val prompt = "This permanently removes 3 diagnostic reports."

    @Test fun onlyTheDiagnosticsTabOffersToClear() {
        tap("History")
        trash().assertIsDisplayed()
        tap("Saved Wallet (0)")
        trash().assertDoesNotExist()
        tap("Diagnostics (3)")
        trash().assertIsDisplayed()
        tap("3 ms average")
        trash().assertDoesNotExist()
    }

    @Test fun thePromptNamesTheCountAndCancelKeepsEverything() {
        tap("History")
        trash().performClick()
        ui.onNodeWithText(prompt).assertIsDisplayed()
        tap("Cancel")
        assertEquals(3, model.reports.size)
        trash().performClick()
        tap("Clear")
        assertEquals(0, model.reports.size)
        ui.onNodeWithText("No reports yet").assertIsDisplayed()
        trash().assertDoesNotExist()
        tap("Saved Wallet (0)")
        trash().assertDoesNotExist()
    }

    @Test fun thePromptAndTheTabSurviveRotation() {
        tap("History")
        trash().performClick()
        ui.activityRule.scenario.recreate()
        ui.onNodeWithText(prompt).assertIsDisplayed()
        tap("Cancel")
        assertEquals(3, model.reports.size)
        tap("Saved Wallet (0)")
        ui.activityRule.scenario.recreate()
        ui.onNodeWithText("No saved cards yet").assertIsDisplayed()
        trash().assertDoesNotExist()
    }

    @Test fun aConnectionReportWithNoSamplesStillOpens() {
        open("1 ms average")
        ui.onNodeWithText("No samples").assertIsDisplayed()
        ui.onNodeWithText("1 of 1").performScrollTo().assertIsDisplayed()
    }

    @Test fun oneAndSeveralSamplesAreCharted() {
        open("2 ms average")
        ui.onNodeWithText("#1").assertIsDisplayed()
        ui.onNode(hasText("No samples")).assertDoesNotExist()
        back()
        tap("3 ms average")
        ui.onNodeWithText("#3").assertIsDisplayed()
    }
}
