package dev.proxmark.pocket.screens

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.R
import dev.proxmark.pocket.docs.*
import dev.proxmark.pocket.ui.*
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

/**
 * The documentation of the bundled client, offline: index, search and reader. A page
 * body that scrolls itself; the shell supplies the title and the way out.
 */
@Composable
fun DocumentationPage() {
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
    val problem = failure
    when {
        loaded != null -> DocsBrowser(loaded)
        problem != null -> Body { Banner(problem) }
        else -> Body { Progress("Unpacking the documentation") }
    }
}

@Composable
internal fun DocsBrowser(library: DocLibrary) {
    val history = rememberSaveable(saver = DocsHistory.Saver) { DocsHistory() }
    var query by rememberSaveable { mutableStateOf("") }
    var missing by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val index = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }

    fun browse(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    // kept while a result is read, so that coming back finds the list as it was left
    val hits by produceState<List<DocHit>?>(null, query, library) {
        value = null
        value = library.find(query)
    }
    val pictures = remember { Pictures() }

    val current = history.current
    // on the index, Back belongs to the shell
    BackHandler(current != null) { history.back() }

    if (current == null) {
        Column(Modifier.fillMaxSize()) {
            Body { Field(query, "Search all documents", Modifier.testTag("docs_search"), R.drawable.ic_search) {
                query = it
                index.requestScrollToItem(0)
            } }
            LazyColumn(Modifier.fillMaxSize().testTag("docs_index"), index, PaddingValues(bottom = Space.section)) {
                if (query.isBlank()) {
                    for ((section, entries) in library.sections) {
                        item(key = "section $section") { SectionTitle(section, Modifier.padding(horizontal = Space.edge)) }
                        items(entries, key = { it.path }) { entry ->
                            ListRow(R.drawable.ic_description, entry.title, entry.path) { history.start(entry.path) }
                        }
                    }
                } else {
                    val found = hits
                    if (library.tooShort(query)) {
                        item { Body { Note("Type at least two letters.") } }
                    } else if (found != null && found.isEmpty()) {
                        item { Body { Note("Nothing found. Try fewer words.") } }
                    }
                    items(found.orEmpty()) { hit ->
                        ListRow(R.drawable.ic_description, hit.entry.title, hit.snippet) {
                            history.start(hit.entry.path, hit.block)
                        }
                    }
                }
            }
        }
    } else {
        val document = remember(current.path, library) { library.document(current.path) }
        key(history.depth, current.path) {
            val open: (String) -> Unit = { link ->
                when (val target = history.follow(library, link)) {
                    is DocTarget.Web -> browse(target.url)
                    is DocTarget.Upstream -> missing = target.path
                    DocTarget.Nothing -> {}
                    is DocTarget.Document ->
                        if (library.block(target) == null) Toast.makeText(context, sectionMissing(target), Toast.LENGTH_SHORT).show()
                }
            }
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = Space.gap), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { history.back() }) { Text("Back") }
                    TextButton(onClick = history::index) { Text("Index") }
                    Note(current.path.substringAfterLast('/'), Modifier.weight(1f).padding(start = Space.gap))
                }
                HorizontalDivider(color = colorScheme.outlineVariant)
                SelectionContainer {
                    LazyColumn(
                        Modifier.fillMaxSize().testTag("docs_page"), history.list,
                        PaddingValues(Space.edge, Space.gap, Space.edge, Space.section),
                        verticalArrangement = Arrangement.spacedBy(Space.gap)
                    ) {
                        itemsIndexed(document?.blocks.orEmpty()) { _, block ->
                            CompositionLocalProvider(LocalPictures provides pictures) {
                                Block(block, library, current.path, open)
                            }
                        }
                    }
                }
            }
        }
    }

    missing?.let { path ->
        Confirm(
            "Not in the app", "$path is part of the Proxmark3 repository but not bundled.",
            confirm = "Open GitHub", dismiss = "Close", onDismiss = { missing = null }
        ) {
            missing = null
            browse(REPOSITORY + Uri.encode(path, "/"))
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
            Modifier.padding(top = if (block.level <= 2) 12.dp else 6.dp).semantics { heading() },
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
        is MdBlock.Code -> Output(block.text)
        is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(colorScheme.primary.copy(alpha = 0.5f)))
            // tables and pictures cannot be measured intrinsically, quotes show them as text
            Column(Modifier.padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (inner in block.blocks) {
                    when (inner) {
                        is MdBlock.Table -> Text(annotated(inner.asText, open), style = typography.bodyMedium)
                        is MdBlock.Image -> Text(annotated(inner.asText, open), style = typography.bodyMedium)
                        is MdBlock.Code -> Text(inner.text, fontFamily = FontFamily.Monospace, style = typography.bodySmall)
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

/** Decoded pictures, so that one already shown is there at once on the way back. */
private class Pictures : LruCache<File, Bitmap>(24 * 1024 * 1024) {
    override fun sizeOf(key: File, value: Bitmap) = value.allocationByteCount
}

private val LocalPictures = staticCompositionLocalOf { Pictures() }

/** Width and height from the header alone; null when [file] is no picture Android reads. */
private fun pictureSize(file: File): Pair<Int, Int>? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    return (bounds.outWidth to bounds.outHeight).takeIf { bounds.outWidth > 0 && bounds.outHeight > 0 }
}

private fun decode(file: File, width: Int): Bitmap? {
    var sample = 1
    while (width / sample > 1600) sample *= 2
    return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
}

@Composable
private fun Picture(image: MdBlock.Image, library: DocLibrary, path: String, open: (String) -> Unit) {
    val file = remember(image.source, path) {
        (library.resolve(path, image.source) as? DocTarget.Document)?.let { library.file(it.path) }
    }
    // the header is read at once: the picture has its height before it is decoded, so the text below stays put
    val size = remember(file) { file?.let(::pictureSize) }
    if (file == null || size == null) {
        // badges and other pictures on the web are not fetched
        Text(annotated(image.asText, open), style = typography.bodySmall)
        return
    }
    val pictures = LocalPictures.current
    val bitmap by produceState(pictures.get(file), file) {
        if (value == null) value = withContext(Dispatchers.IO) { decode(file, size.first) }?.also { pictures.put(file, it) }
    }
    val box = Modifier.fillMaxWidth().aspectRatio(size.first.toFloat() / size.second)
        .then(image.link?.let { link -> Modifier.clickable { open(link) } } ?: Modifier)
    val shown = bitmap
    if (shown != null) {
        Image(shown.asImageBitmap(), image.alt.ifEmpty { "Picture" }, box, contentScale = ContentScale.Fit)
    } else {
        Box(box)
    }
}
