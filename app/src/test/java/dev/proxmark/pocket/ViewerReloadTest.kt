package dev.proxmark.pocket

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import dev.proxmark.pocket.screens.ViewerAssets
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ViewerReloadTest {
    private fun request(url: String) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = true
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
    }

    /** The page reloads itself after a lost graphics context; nothing else may navigate. */
    @Test
    fun onlyTheViewersOwnReloadIsLetThrough() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val client = ViewerAssets(app.assets, rememberCamera = {}, onFailure = {})
        val view = WebView(app)
        val page = "https://appassets.androidplatform.net/viewer/index.html?theme=dark"
        view.loadUrl("$page#a")
        assertFalse(client.shouldOverrideUrlLoading(view, request("$page#b")))
        assertTrue(client.shouldOverrideUrlLoading(view, request(page.replace("dark", "light"))))
        assertTrue(client.shouldOverrideUrlLoading(view, request("https://example.com/")))
    }
}
