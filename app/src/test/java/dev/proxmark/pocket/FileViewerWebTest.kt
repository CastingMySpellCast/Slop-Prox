package dev.proxmark.pocket

import android.app.Application
import android.net.Uri
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FileViewerWebTest {
    @Test fun aPageFromTheWorkspaceStaysOnThePhone() {
        val web = WebView(RuntimeEnvironment.getApplication())
        web.showWorkspaceFile(File("/data/card #1.html"))

        val page = "file:///data/card%20%231.html"
        assertEquals(page, shadowOf(web).lastLoadedUrl)
        assertTrue(web.settings.blockNetworkLoads)
        assertFalse(web.settings.javaScriptEnabled)
        assertFalse(web.settings.allowContentAccess)

        fun follows(url: String) = !web.webViewClient.shouldOverrideUrlLoading(web, object : WebResourceRequest {
            override fun getUrl() = Uri.parse(url)
            override fun getMethod() = "GET"
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getRequestHeaders() = emptyMap<String, String>()
        })
        assertTrue(follows("$page#sector-3"))
        assertFalse(follows("https://example.com/track"))
        assertFalse(follows("file:///data/other.html"))
    }

    @Test fun aPageThatEndsTheRendererDoesNotEndTheApp() {
        val web = WebView(RuntimeEnvironment.getApplication())
        var gone = false
        web.showWorkspaceFile(File("/data/huge.svg")) { gone = true }

        val handled = web.webViewClient.onRenderProcessGone(web, object : RenderProcessGoneDetail() {
            override fun didCrash() = false
            override fun rendererPriorityAtExit() = 0
        })

        assertTrue(handled)
        assertTrue(gone)
    }
}
