package dev.proxmark.pocket

import android.annotation.SuppressLint
import android.content.res.AssetManager
import android.net.Uri
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.IOException

@Composable
internal fun ViewerLauncher(explore: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(160.dp).clip(RoundedCornerShape(20.dp))
        .clickable(role = Role.Button, onClick = explore)
        .clearAndSetSemantics { contentDescription = "Explore in 3D" }) {
        ReaderArt(Modifier.fillMaxSize(), colorScheme.primary)
        Surface(Modifier.align(Alignment.BottomEnd).padding(bottom = 8.dp),
            shape = CircleShape, color = Color(0xFFAF3C12), contentColor = Color.White,
            shadowElevation = 2.dp) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Symbol(R.drawable.ic_view3d, modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(5.dp))
                Text("3D", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            }
        }
    }
}

private const val ORIGIN = "https://appassets.androidplatform.net"
private const val PAGE = "/viewer/index.html"
private val cameraState = Regex("[a-zA-Z0-9._,=+-]{0,128}")

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun ViewerScreen(back: () -> Unit) {
    BackHandler(onBack = back)
    val surfaceColor = colorScheme.surface
    val theme = if (surfaceColor.luminance() < .5f) "dark" else "light"
    var fragment by rememberSaveable { mutableStateOf("") }
    var unavailable by remember { mutableStateOf(false) }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 8.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = back) { Symbol(R.drawable.ic_arrow_back, "Back") }
                Text("Proxmark3 RDV4", fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-.65).sp)
            }
            if (unavailable) {
                Text("The 3D viewer is unavailable. Check that Android System WebView is enabled and up to date.",
                    Modifier.padding(24.dp), style = MaterialTheme.typography.bodyLarge)
            } else key(theme) {
                AndroidView(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    factory = { context ->
                        val browser = try {
                            WebView(context)
                        } catch (_: RuntimeException) {
                            // A disabled WebView provider must not close the Bluetooth session.
                            unavailable = true
                            null
                        }
                        browser?.apply {
                            setBackgroundColor(surfaceColor.toArgb())
                            settings.apply {
                                allowFileAccess = false
                                allowContentAccess = false
                                // HTTPS interception is still invoked with network loads blocked.
                                blockNetworkLoads = true
                                domStorageEnabled = false
                                javaScriptEnabled = true
                            }
                            webViewClient = ViewerAssets(context.assets,
                                rememberCamera = { fragment = it }, onFailure = { unavailable = true })
                            val saved = if (fragment.isEmpty()) "" else "#$fragment"
                            loadUrl("$ORIGIN$PAGE?theme=$theme$saved")
                        } ?: View(context)
                    },
                    onReset = null,
                    onRelease = { (it as? WebView)?.destroy() }
                )
            }
        }
    }
}

/** Only these four packaged resources are reachable. Never fall back to a network request. */
internal class ViewerAssets(
    private val assets: AssetManager,
    private val rememberCamera: (String) -> Unit,
    private val onFailure: () -> Unit
) : WebViewClient() {
    // The page reloads itself once a lost graphics context comes back, and that arrives here too.
    // Every other navigation stays blocked.
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
        request.url.toString().substringBefore('#') != view.url?.substringBefore('#')

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        onFailure() // Removes the dead WebView and releases it through AndroidView.onRelease.
        return true
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
        val state = Uri.parse(url).encodedFragment.orEmpty()
        if (cameraState.matches(state)) rememberCamera(state)
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
        val uri = request.url
        if (request.method != "GET" || uri.scheme != "https" ||
            uri.encodedAuthority != "appassets.androidplatform.net") return missing()
        val path = uri.encodedPath ?: return missing()
        if (request.isForMainFrame && path != PAGE) return missing()
        if (uri.encodedQuery != null && (path != PAGE ||
                uri.encodedQuery !in listOf("theme=dark", "theme=light"))) return missing()
        val type = when (path) {
            PAGE -> "text/html"
            "/viewer/viewer.css" -> "text/css"
            "/viewer/viewer.js" -> "text/javascript"
            "/viewer/reader.glb" -> "model/gltf-binary"
            else -> return missing()
        }
        return try {
            val encoding = if (type.startsWith("text/")) "UTF-8" else null
            WebResourceResponse(type, encoding, 200, "OK", mapOf("Cache-Control" to "no-store"),
                assets.open(path.removePrefix("/")))
        } catch (_: IOException) {
            missing()
        }
    }

    private fun missing() = WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
        emptyMap(), null)
}
