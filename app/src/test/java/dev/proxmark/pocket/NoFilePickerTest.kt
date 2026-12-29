package dev.proxmark.pocket

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A phone without a file picker (the Files app turned off): Import says so instead of ending the app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class NoFilePickerTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun importWithoutAFilePickerSaysWhy() {
        // startActivity now throws for an intent nothing answers, as a phone does
        shadowOf(RuntimeEnvironment.getApplication()).checkActivities(true)

        ui.onNode(hasText("Cards") and hasClickAction()).performClick()
        ui.onNodeWithText("Dumps and keys").performScrollTo().performClick()
        ui.onNodeWithText("Import").performScrollTo().performClick()

        ui.onNodeWithText(NO_FILE_PICKER, substring = true).assertExists()
    }
}
