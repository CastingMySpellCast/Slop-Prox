package dev.proxmark.pocket

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.plot.LoadedPicture
import dev.proxmark.pocket.plot.decodePicture
import dev.proxmark.pocket.tools.SampleTrace
import dev.proxmark.pocket.tools.SampleTraceKind
import dev.proxmark.pocket.tools.SampleTraceLibrary
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** How [ProducedFileViewerSheet] renders a file, chosen from its extension alone — the same
 *  signal `script`/tool output file names already carry (e.g. `data_mf_bin2html.lua`'s `.html`,
 *  the battery-test graph script's `.svg`/`.png` fallback, a `.csv`/`.json` analysis export). */
internal enum class ViewerKind { TEXT, JSON, CSV, HTML, SVG, IMAGE, BINARY }

internal object FileViewerKind {
    private val textExtensions = setOf("txt", "log", "md", "lua", "cmd", "py", "nfc", "rfid", "mct", "eml", "dic")
    private val imageExtensions = setOf("png", "jpg", "jpeg", "webp", "bmp", "gif")

    fun detect(file: File): ViewerKind = when (file.extension.lowercase()) {
        "json" -> ViewerKind.JSON
        "csv", "tsv" -> ViewerKind.CSV
        "html", "htm" -> ViewerKind.HTML
        "svg" -> ViewerKind.SVG
        in imageExtensions -> ViewerKind.IMAGE
        in textExtensions -> ViewerKind.TEXT
        else -> ViewerKind.BINARY
    }

    /**
     * One MIME-type mapping for every "Open With…"/Share action in the app, built from the same
     * extension sets [detect] uses so the two classifications can never drift apart the way two
     * independently hand-written `when` blocks (this file's old `openWith` and MainActivity's
     * `shareWorkspaceFile`) silently had.
     */
    fun mimeType(file: File): String = when (val ext = file.extension.lowercase()) {
        "json" -> "application/json"
        "html", "htm" -> "text/html"
        "svg" -> "image/svg+xml"
        "csv" -> "text/csv"
        "tsv" -> "text/tab-separated-values"
        "jpg" -> "image/jpeg"
        in imageExtensions -> "image/$ext" // png, jpeg, webp, bmp, gif
        in textExtensions -> "text/plain"
        else -> "application/octet-stream"
    }

    /** Re-indents JSON for readability; returns the original text unchanged if it does not parse. */
    fun prettyJson(text: String): String = runCatching {
        val trimmed = text.trim()
        // the indented form of deeply nested JSON grows with the square of the depth
        if (nesting(trimmed) > MAX_NESTING) return text
        when {
            trimmed.startsWith("[") -> JSONArray(trimmed).toString(2)
            trimmed.startsWith("{") -> JSONObject(trimmed).toString(2)
            else -> text
        }
    }.getOrDefault(text)

    private const val MAX_NESTING = 64

    /** The most brackets open at once, counting those inside strings too. */
    private fun nesting(text: String): Int {
        var open = 0
        var most = 0
        for (c in text) {
            if (c == '{' || c == '[') most = maxOf(most, ++open)
            else if (c == '}' || c == ']') open--
        }
        return most
    }
}

/**
 * Format-aware viewer for a file a command or script produced: plain text, pretty-printed JSON
 * and CSV as monospace text, HTML/SVG rendered in a WebView, PNG/JPEG decoded as an image, and
 * anything else via [Pm3Resources.formatPreview]'s existing hex dump. Shares via the app's
 * existing FileProvider-backed [shareFile], and opens with another app the same way.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProducedFileViewerSheet(
    file: File,
    shareFile: (File) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val kind = remember(file) { FileViewerKind.detect(file) }
    // Off the main thread: formatPreview reads the file (and, for a tool-produced dictionary or
    // report, can be large) and prettyJson re-parses it, same as listProducedFiles's own IO below.
    val textContent by produceState<String?>(initialValue = null, file, kind) {
        value = if (kind == ViewerKind.HTML || kind == ViewerKind.SVG || kind == ViewerKind.IMAGE) {
            null
        } else {
            withContext(Dispatchers.IO) {
                val raw = Pm3Resources.formatPreview(file, 65536)
                if (kind == ViewerKind.JSON) FileViewerKind.prettyJson(raw) else raw
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text(file.name, fontFamily = FontFamily.Monospace, style = typography.titleLarge)
            Text(
                formatBytes(file.length()),
                Modifier.padding(top = 2.dp, bottom = 10.dp),
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
            when (kind) {
                ViewerKind.HTML, ViewerKind.SVG -> HtmlFileView(file)
                ViewerKind.IMAGE -> ImageFileView(file)
                ViewerKind.JSON, ViewerKind.CSV, ViewerKind.TEXT, ViewerKind.BINARY ->
                    MonospaceTextView(textContent ?: "Loading…")
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { openWith(context, file) }, modifier = Modifier.weight(1f)) {
                    Text("Open With…")
                }
                Button(onClick = { shareFile(file) }, modifier = Modifier.weight(1f)) {
                    Symbol(R.drawable.ic_share, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Share")
                }
            }
        }
    }
}

@Composable
private fun MonospaceTextView(text: String) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Color(0xFF1A1614),
        modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)
    ) {
        Text(
            text.ifBlank { "(empty file)" },
            Modifier.padding(10.dp).verticalScroll(rememberScrollState()),
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = Color(0xFFBFBFBF)
        )
    }
}

/**
 * Shows an HTML or SVG file. The workspace also holds imported files, so the page may not run
 * scripts, load anything from the network or go anywhere else.
 */
internal fun WebView.showWorkspaceFile(file: File, onRendererGone: () -> Unit = {}) {
    val page = Uri.fromFile(file).toString()
    settings.apply {
        allowFileAccess = true
        allowContentAccess = false
        blockNetworkLoads = true
        javaScriptEnabled = false
    }
    webViewClient = object : WebViewClient() {
        // only jumps within the page: a link or redirect would leave the app for a browser
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
            request.url.toString().substringBefore('#') != page

        // a file too big for the renderer must not end the app, and the reader session with it
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            onRendererGone()
            return true
        }
    }
    val report = clientReport(file)
    if (report == null) {
        loadUrl(page)
    } else {
        // The client's dump report builds itself with its own script. It runs with no file or network
        // access, from an origin of its own, and under a policy that lets it fetch nothing.
        settings.allowFileAccess = false
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = false
        settings.javaScriptEnabled = true
        loadDataWithBaseURL(null, report, "text/html", "utf-8", null)
    }
}

private const val REPORT_POLICY = "<meta http-equiv=\"Content-Security-Policy\" " +
    "content=\"default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'\">"

/** The page to show when [file] is a `data mf_bin2html` / `mf_eml2html` report, or null. */
private fun clientReport(file: File): String? {
    if (!file.extension.startsWith("htm", ignoreCase = true) || !file.isFile || file.length() > 2_000_000) return null
    val text = runCatching { file.readText() }.getOrNull() ?: return null
    if ("var x = { data :" !in text || "handle(x);" !in text) return null
    // ahead of everything else, so that the policy covers it all
    return REPORT_POLICY + text
}

@Composable
private fun HtmlFileView(file: File) {
    var unavailable by remember(file) { mutableStateOf(false) }
    Surface(shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().height(420.dp)) {
        if (unavailable) {
            Box(contentAlignment = Alignment.Center) {
                Text("This page can't be shown here. Try Open With.", color = colorScheme.onSurfaceVariant)
            }
        } else {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    // WebView() throws while Android System WebView is disabled or being updated
                    try {
                        WebView(ctx).apply {
                            // the sheet scrolls too: a drag over a page that can scroll is the page's
                            @SuppressLint("ClickableViewAccessibility")
                            val keep = View.OnTouchListener { view, _ ->
                                if (view.canScrollVertically(1) || view.canScrollVertically(-1)) {
                                    view.parent?.requestDisallowInterceptTouchEvent(true)
                                }
                                false
                            }
                            setOnTouchListener(keep)
                        }
                    } catch (_: RuntimeException) {
                        unavailable = true
                        View(ctx)
                    }
                },
                update = { view -> (view as? WebView)?.showWorkspaceFile(file) { unavailable = true } },
                onRelease = { (it as? WebView)?.destroy() }
            )
        }
    }
}

@Composable
private fun ImageFileView(file: File) {
    var decoding by remember(file) { mutableStateOf(true) }
    val picture by produceState<LoadedPicture?>(initialValue = null, file) {
        // scaled down if it is very large, which would otherwise end the app
        value = withContext(Dispatchers.IO) { runCatching { decodePicture(file) }.getOrNull() }
        decoding = false
    }
    val bitmap = picture?.bitmap
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colorScheme.surfaceContainerLowest,
        modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)
    ) {
        if (bitmap == null) {
            Box(Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) {
                Text(
                    if (decoding) "Loading…" else "Couldn't decode this image.",
                    color = colorScheme.onSurfaceVariant
                )
            }
        } else {
            Image(
                bitmap.asImageBitmap(),
                contentDescription = file.name,
                modifier = Modifier.fillMaxWidth().padding(8.dp)
            )
        }
    }
}

private fun openWith(context: android.content.Context, file: File) {
    val opened = runCatching {
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val mime = FileViewerKind.mimeType(file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startChooser(intent, "Open ${file.name} with")
    }
    if (opened.isFailure) {
        android.widget.Toast.makeText(context, "Couldn’t open ${file.name}.", android.widget.Toast.LENGTH_LONG).show()
    }
}

/**
 * Lists the read-only sample captures bundled under the share directory's `traces/` folder.
 * Tapping one loads it with the client command upstream's own traces/README.md documents for
 * its kind: `trace load` for a protocol capture, `data load` for a raw analog signal file.
 */
internal fun LazyListScope.sampleTraceItems(
    samples: List<SampleTrace>,
    onSelect: (SampleTrace) -> Unit
) {
    if (samples.isEmpty()) return
    itemsIndexed(
        items = samples,
        key = { _, s -> "sample_trace_${s.relativePath}" },
        contentType = { _, _ -> "sample_trace_row" }
    ) { idx, sample ->
        Surface(
            onClick = { onSelect(sample) },
            shape = groupShape(idx, samples.size),
            color = colorScheme.surfaceContainerLowest,
            modifier = Modifier.fillMaxWidth().padding(bottom = 3.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Symbol(R.drawable.ic_folder, tint = colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        sample.relativePath,
                        fontFamily = FontFamily.Monospace,
                        style = typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        when {
                            sample.kind == SampleTraceKind.ANALOG -> "Loads the signal for the plot"
                            else -> SampleTraceLibrary.protocol(sample)
                                ?.let { "Loads and decodes it as $it" } ?: "Loads it. Then try trace list -t 14a"
                        },
                        style = typography.labelSmall,
                        color = colorScheme.onSurfaceVariant
                    )
                }
                Symbol(R.drawable.ic_play_arrow, tint = colorScheme.primary)
            }
        }
    }
}

/** A lightweight, non-recursive scan of the workspace root for the extensions
 *  [ProducedFileViewerSheet] renders specially — the files a script or tool is most likely to
 *  have just written (e.g. `data_mf_bin2html.lua`'s `.html`, the battery-test graph's `.svg`). */
private fun listProducedFiles(context: android.content.Context): List<File> {
    val base = Pm3Resources.pm3Dir(context)
    if (!base.isDirectory) return emptyList()
    val extensions = setOf("html", "htm", "svg", "png", "jpg", "jpeg", "csv")
    return base.listFiles().orEmpty()
        .filter { it.isFile && it.extension.lowercase() in extensions }
        .sortedByDescending { it.lastModified() }
        .take(20)
}

/**
 * "Output Files" row: the viewable files above, re-scanned whenever the resource snapshot
 * changes (any command finishing refreshes it, same as dumps/traces/scripts).
 */
internal fun LazyListScope.producedFileItems(model: PocketModel, onOpen: (File) -> Unit) {
    item(key = "produced_files", contentType = "produced_files") {
        val context = LocalContext.current
        var files by remember { mutableStateOf<List<File>>(emptyList()) }
        LaunchedEffect(model.savedDumps, model.savedTraces, model.toolCategory) {
            files = withContext(Dispatchers.IO) { listProducedFiles(context) }
        }
        if (files.isNotEmpty()) {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    "Output Files",
                    Modifier.padding(start = 4.dp, top = 14.dp, bottom = 6.dp),
                    style = typography.titleMedium,
                    fontWeight = FontWeight.Medium
                )
                files.forEachIndexed { idx, file ->
                    Surface(
                        onClick = { onOpen(file) },
                        shape = groupShape(idx, files.size),
                        color = colorScheme.surfaceContainerLowest,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 3.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                file.name,
                                Modifier.weight(1f),
                                fontFamily = FontFamily.Monospace,
                                style = typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(formatBytes(file.length()), style = typography.labelSmall, color = colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}
