package dev.proxmark.pocket

import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h900dp")
class ViewerRetryTest {
    private val ui = createAndroidComposeRule<MainActivity>()

    @get:Rule val rules: RuleChain = RuleChain.outerRule(FreshViewModels()).around(ui)

    private fun webView(view: View = ui.activity.window.decorView): WebView? = view as? WebView
        ?: (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { webView(group.getChildAt(it)) } }

    /** Android can end the page's process to free memory: that says nothing about WebView's age. */
    @Test fun theViewerCanBeOpenedAgainAfterItsRendererIsKilled() {
        ui.runOnIdle {
            androidx.lifecycle.ViewModelProvider(ui.activity)[PocketModel::class.java].navigate(Page.VIEWER)
        }
        val first = ui.runOnIdle { webView()!! }
        ui.runOnIdle {
            first.webViewClient.onRenderProcessGone(first, object : RenderProcessGoneDetail() {
                override fun didCrash() = false
                override fun rendererPriorityAtExit() = 0
            })
        }
        ui.onNodeWithText("Try again").performClick()
        ui.runOnIdle {
            val again = webView()
            assertNotNull(again)
            assertNotSame(first, again)
        }
    }
}
