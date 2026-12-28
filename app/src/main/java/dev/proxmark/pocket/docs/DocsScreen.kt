package dev.proxmark.pocket.docs

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.R
import dev.proxmark.pocket.Symbol
import dev.proxmark.pocket.nativebridge.Pm3Runtime
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val REPOSITORY = "https://github.com/RfidResearchGroup/proxmark3/blob/master/"

/** Unpacks the client's bundle if needed; the documentation is part of it. */
private fun bundledDocs(context: Context): DocLibrary {
    val runtime = Pm3Runtime(context)
    runtime.prepare()
    return DocLibrary(runtime.shareDir)
}

/** An opened document and where it was last scrolled to. */
private data class Visit(val path: String, val block: Int, val offset: Int)

private val VisitSaver = listSaver<List<Visit>, Any>(
    save = { visits -> visits.flatMap { listOf(it.path, it.block, it.offset) } },
    restore = { values -> values.chunked(3).map { Visit(it[0] as String, it[1] as Int, it[2] as Int) } }
)

/** The documentation of the bundled client, offline: index, search and reader. */
@Composable
fun DocsScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    var failure by remember { mutableStateOf<String?>(null) }
    val library by produceState<DocLibrary?>(null) {
        value = withContext(Dispatchers.IO) {
            runCatching { bundledDocs(context).also { it.entries } }
                .onFailure { failure = it.message ?: "The documentation could not be unpacked." }
                .getOrNull()
        }
    }
    val loaded = library
    if (loaded == null) {
        Page("Documentation", onClose) {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val problem = failure
                if (problem != null) Text(problem) else {
                    CircularProgressIndicator()
                    Text("Unpacking…", Modifier.padding(top = 12.dp))
                }
            }
        }
        BackHandler { onClose() }
    } else {
        DocsBrowser(loaded, onClose)
    }
}

@Composable
internal fun DocsBrowser(library: DocLibrary, onClose: () -> Unit) {
    var visits by rememberSaveable(stateSaver = VisitSaver) { mutableStateOf(emptyList()) }
    var query by rememberSaveable { mutableStateOf("") }
    var missing by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val index = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }

    fun browse(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    val current = visits.lastOrNull()
    val back = { if (visits.isEmpty()) onClose() else visits = visits.dropLast(1) }
    BackHandler { back() }

    if (current == null) {
        Page("Documentation", back) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).testTag("docs_search"),
                singleLine = true,
                shape = RoundedCornerShape(20.dp),
                placeholder = { Text("Search all documents…") },
                trailingIcon = {
                    if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Symbol(R.drawable.ic_close, "Clear search") }
                }
            )
            val hits by produceState<List<DocHit>?>(null, query, library) {
                value = null
                value = withContext(Dispatchers.Default) { library.search(query) }
            }
            LazyColumn(Modifier.fillMaxSize().testTag("docs_index"), index, PaddingValues(16.dp, 4.dp, 16.dp, 24.dp)) {
                if (query.isBlank()) {
                    for ((section, entries) in library.sections) {
                        item(key = "section $section") { SectionLabel(section) }
                        items(entries, key = { it.path }) { entry ->
                            DocRow(entry.title, entry.path) { visits = listOf(Visit(entry.path, 0, 0)) }
                        }
                    }
                } else {
                    val found = hits
                    if (found != null && found.isEmpty()) {
                        item { Text("Nothing found.", Modifier.padding(8.dp), color = colorScheme.onSurfaceVariant) }
                    }
                    items(found.orEmpty()) { hit ->
                        DocRow(hit.entry.title, hit.snippet) { visits = listOf(Visit(hit.entry.path, hit.block, 0)) }
                    }
                }
            }
        }
    } else {
        val document = remember(current.path, library) { library.document(current.path) }
        val title = remember(current.path) { library.entries.firstOrNull { it.path == current.path }?.title ?: current.path.substringAfterLast('/') }
        key(visits.size, current.path) {
            val state = remember { LazyListState(current.block, current.offset) }
            var jump by remember { mutableStateOf<Int?>(null) }
            LaunchedEffect(jump) {
                jump?.let {
                    state.scrollToItem(it)
                    jump = null
                }
            }
            val open: (String) -> Unit = { link ->
                when (val target = library.resolve(current.path, link)) {
                    is DocTarget.Web -> browse(target.url)
                    is DocTarget.Upstream -> missing = target.path
                    DocTarget.Nothing -> {}
                    is DocTarget.Document -> {
                        val found = library.block(target)
                        if (found == null) Toast.makeText(context, sectionMissing(target), Toast.LENGTH_SHORT).show()
                        val there = found ?: 0
                        if (target.path == current.path && found == null) {
                            // stays where the reader is
                        } else if (target.path == current.path) {
                            jump = there
                        } else {
                            val here = Visit(current.path, state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset)
                            visits = visits.dropLast(1) + here + Visit(target.path, there, 0)
                        }
                    }
                }
            }
            Page(title, back, onIndex = { visits = emptyList() }) {
                SelectionContainer {
                    LazyColumn(
                        Modifier.fillMaxSize().testTag("docs_page"), state,
                        PaddingValues(16.dp, 4.dp, 16.dp, 32.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        itemsIndexed(document?.blocks.orEmpty()) { _, block ->
                            Block(block, library, current.path, open)
                        }
                    }
                }
            }
        }
    }

    missing?.let { path ->
        AlertDialog(
            onDismissRequest = { missing = null },
            title = { Text("Not in the app") },
            text = { Text("$path is part of the Proxmark3 repository but not bundled. Open it on GitHub?") },
            dismissButton = { TextButton(onClick = { missing = null }) { Text("Close") } },
            confirmButton = {
                TextButton(onClick = {
                    missing = null
                    browse(REPOSITORY + Uri.encode(path, "/"))
                }) { Text("Open GitHub") }
            }
        )
    }
}

@Composable
private fun Page(title: String, back: () -> Unit, onIndex: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxSize(), color = colorScheme.background) {
        Column(Modifier.statusBarsPadding().navigationBarsPadding().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = back) { Symbol(R.drawable.ic_arrow_back, "Back") }
                    Text(
                        title, Modifier.weight(1f), fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                    if (onIndex != null) TextButton(onClick = onIndex) { Text("Index") }
                }
                content()
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, Modifier.padding(start = 4.dp, top = 14.dp, bottom = 6.dp), style = typography.titleSmall, color = colorScheme.primary)
}

@Composable
private fun DocRow(title: String, detail: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
        shape = RoundedCornerShape(14.dp),
        color = colorScheme.surfaceContainerLowest
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text(title, style = typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(detail, style = typography.bodySmall, color = colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun annotated(text: String, open: (String) -> Unit): AnnotatedString {
    val link = colorScheme.primary
    val codeFill = colorScheme.surfaceContainerHigh
    return remember(text, link, codeFill, open) {
        buildAnnotatedString {
            for (span in parseInline(text)) {
                val style = SpanStyle(
                    fontWeight = if (span.bold) FontWeight.Bold else null,
                    fontStyle = if (span.italic) FontStyle.Italic else null,
                    fontFamily = if (span.code) FontFamily.Monospace else null,
                    background = if (span.code) codeFill else androidx.compose.ui.graphics.Color.Unspecified,
                    textDecoration = if (span.strike) TextDecoration.LineThrough else null
                )
                val target = span.link
                if (target == null) withStyle(style) { append(span.text) } else {
                    val styles = TextLinkStyles(style.copy(color = link, textDecoration = TextDecoration.Underline))
                    withLink(LinkAnnotation.Clickable(target, styles) { open(target) }) { append(span.text) }
                }
            }
        }
    }
}

@Composable
private fun Block(block: MdBlock, library: DocLibrary, path: String, open: (String) -> Unit) {
    when (block) {
        is MdBlock.Heading -> Text(
            annotated(block.text, open),
            Modifier.padding(top = if (block.level <= 2) 12.dp else 6.dp),
            style = when (block.level) {
                1 -> typography.headlineSmall
                2 -> typography.titleLarge
                3 -> typography.titleMedium
                else -> typography.titleSmall
            }
        )
        is MdBlock.Paragraph -> Text(annotated(block.text, open), style = typography.bodyMedium)
        is MdBlock.Item -> Row(Modifier.padding(start = (block.depth * 16).dp)) {
            Text(block.marker, Modifier.widthIn(min = 20.dp).padding(end = 6.dp), style = typography.bodyMedium, color = colorScheme.primary)
            Text(annotated(block.text, open), style = typography.bodyMedium)
        }
        is MdBlock.Code -> Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colorScheme.surfaceContainerHigh)
                .horizontalScroll(rememberScrollState()).padding(12.dp)
        ) {
            Text(block.text, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp, softWrap = false)
        }
        is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(colorScheme.primary.copy(alpha = 0.5f)))
            // tables and pictures cannot be measured intrinsically, quotes show them as text
            Column(Modifier.padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (inner in block.blocks) {
                    when (inner) {
                        is MdBlock.Table -> Text(annotated(inner.asText, open), style = typography.bodyMedium)
                        is MdBlock.Image -> Text(annotated(inner.asText, open), style = typography.bodyMedium)
                        is MdBlock.Code -> Text(inner.text, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        else -> Block(inner, library, path, open)
                    }
                }
            }
        }
        is MdBlock.Table -> MarkdownTable(block, open)
        is MdBlock.Image -> Picture(block, library, path, open)
        MdBlock.Rule -> HorizontalDivider(Modifier.padding(vertical = 6.dp))
    }
}

@Composable
private fun MarkdownTable(table: MdBlock.Table, open: (String) -> Unit) {
    // column widths follow the longest cell, within limits, and the table scrolls sideways
    val widths = remember(table) {
        table.header.indices.map { column ->
            val longest = (listOf(table.header) + table.rows).maxOf { plainInline(it[column]).length }
            (longest * 7 + 20).coerceIn(56, 260).dp
        }
    }
    val line = colorScheme.outlineVariant
    Column(Modifier.horizontalScroll(rememberScrollState())) {
        (listOf(table.header) + table.rows).forEachIndexed { row, cells ->
            Row(Modifier.height(IntrinsicSize.Min)) {
                cells.forEachIndexed { column, cell ->
                    Text(
                        annotated(cell, open),
                        Modifier.width(widths[column]).fillMaxHeight()
                            .background(if (row == 0) colorScheme.surfaceContainerHigh else colorScheme.surfaceContainerLowest)
                            .border(0.5.dp, line).padding(horizontal = 8.dp, vertical = 5.dp),
                        style = typography.bodySmall,
                        fontWeight = if (row == 0) FontWeight.SemiBold else FontWeight.Normal
                    )
                }
            }
        }
    }
}

private fun decode(file: File): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    var sample = 1
    while (bounds.outWidth / sample > 1600) sample *= 2
    return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
}

@Composable
private fun Picture(image: MdBlock.Image, library: DocLibrary, path: String, open: (String) -> Unit) {
    val file = remember(image.source, path) {
        (library.resolve(path, image.source) as? DocTarget.Document)?.let { library.file(it.path) }
    }
    val bitmap by produceState<Bitmap?>(null, file) {
        value = withContext(Dispatchers.IO) { file?.let { decode(it) } }
    }
    val shown = bitmap
    if (shown != null) {
        Image(
            shown.asImageBitmap(), image.alt.ifEmpty { "Picture" },
            Modifier.fillMaxWidth().aspectRatio(shown.width.toFloat() / shown.height)
                .then(image.link?.let { link -> Modifier.clickable { open(link) } } ?: Modifier),
            contentScale = ContentScale.Fit
        )
    } else if (file == null) {
        // badges and other pictures on the web are not fetched
        Text(
            annotated(image.asText, open),
            style = typography.bodySmall
        )
    }
}
