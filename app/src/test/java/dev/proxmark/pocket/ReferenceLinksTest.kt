package dev.proxmark.pocket

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class ReferenceLinksTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun theGuideLeadsToTheDocumentationAndThePassportViewer() {
        ui.runOnIdle {
            val model = ViewModelProvider(ui.activity)[PocketModel::class.java]
            model.setFieldMode(false)
            model.navigate(Page.GUIDE)
        }
        // this build has no native client: both screens open and say so instead of failing
        ui.onNodeWithText("Documentation").performScrollTo().performClick()
        ui.onNodeWithText("Documentation").assertExists()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("Passport viewer").performScrollTo().performClick()
        ui.onNodeWithTag("passport_entry").assertExists()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithText("Passport viewer").assertExists()
    }
}
