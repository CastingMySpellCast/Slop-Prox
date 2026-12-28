package dev.proxmark.pocket.docs

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import dev.proxmark.pocket.ComposeHost
import dev.proxmark.pocket.PocketTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DocsPositionTest {
    @get:Rule(order = 0) val host = ComposeHost()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    private fun paragraphs(range: IntRange) = range.joinToString("\n\n") { "Paragraph number $it" }

    private val library by lazy {
        fixture(
            "doc/guide.md" to "# Guide\n\n" + paragraphs(1..20) + "\n\nMarker here\n\n" + paragraphs(21..30) +
                "\n\n[Jump ahead](#caf%C3%A9)\n\n[Go nowhere](#no-such-section)\n\n" + paragraphs(31..60) +
                "\n\n## Café\n\n" + paragraphs(61..100)
        )
    }

    /** One lambda for both compositions, so that saved state finds its way back. */
    private val content: @Composable () -> Unit = { PocketTheme(false) { DocsBrowser(library) {} } }

    private fun top(text: String) = ui.onNodeWithText(text).fetchSemanticsNode().positionInRoot.y

    private fun recreate() {
        ui.activityRule.scenario.recreate()
        ui.activityRule.scenario.onActivity { it.setContent(content = content) }
        ui.waitForIdle()
    }

    private fun openSearchResult() {
        ui.setContent(content)
        ui.onNode(hasSetTextAction()).performTextInput("marker")
        ui.waitUntil(20_000) { ui.onAllNodes(hasText("Marker here")).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Marker here").performClick()
        ui.waitForIdle()
    }

    @Test fun thePlaceReadSurvivesRecreationJumpsAndBack() {
        openSearchResult()
        ui.onNodeWithTag("docs_page").performScrollToNode(hasText("Jump ahead"))
        ui.onNodeWithTag("docs_page").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 37f) }
        ui.waitForIdle()
        val read = top("Jump ahead")

        recreate()
        assertEquals("after recreation", read, top("Jump ahead"), 1f)

        ui.onNodeWithText("Jump ahead").performClick()
        ui.onNodeWithText("Café").assertIsDisplayed()
        ui.onNodeWithTag("docs_page").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 23f) }
        ui.waitForIdle()
        val heading = top("Café")

        recreate()
        assertEquals("after the jump", heading, top("Café"), 1f)

        ui.onNodeWithContentDescription("Back").performClick()
        assertEquals("back from the jump", read, top("Jump ahead"), 1f)
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithTag("docs_index").assertExists()
    }

    @Test fun anUnknownSectionIsSaid() {
        openSearchResult()
        ui.onNodeWithTag("docs_page").performScrollToNode(hasText("Go nowhere"))
        val read = top("Go nowhere")
        ui.onNodeWithText("Go nowhere").performClick()
        ui.waitForIdle()
        assertNotNull("nothing was said", ShadowToast.getTextOfLatestToast())
        assertEquals(read, top("Go nowhere"), 1f)
    }

    @Test fun documentHeadingsAreMarkedAsHeadings() {
        openSearchResult()
        for (title in listOf("Café")) {
            ui.onNodeWithTag("docs_page").performScrollToNode(hasText(title))
            ui.onNode(hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
        }
    }
}
