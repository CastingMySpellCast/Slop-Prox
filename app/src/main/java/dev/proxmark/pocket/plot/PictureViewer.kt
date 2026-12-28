package dev.proxmark.pocket.plot

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.Pm3Picture
import dev.proxmark.pocket.R
import dev.proxmark.pocket.SessionController
import dev.proxmark.pocket.Symbol
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The desktop picture window: one tab per picture the client showed. */
@Composable
internal fun PictureScreen(controller: SessionController) {
    val gallery = controller.gallery
    val pictures = gallery.pictures
    if (pictures.isEmpty()) return
    val selected = gallery.selected.coerceIn(0, pictures.lastIndex)
    Surface(Modifier.fillMaxSize().testTag("picture-window"), color = colorScheme.surface) {
        Column(Modifier.safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { gallery.close() }) { Symbol(R.drawable.ic_close, "Close pictures") }
                Text("Picture Viewer (${pictures.size})", style = typography.titleMedium)
            }
            ScrollableTabRow(selectedTabIndex = selected, edgePadding = 8.dp) {
                pictures.forEachIndexed { index, picture ->
                    Tab(
                        selected = index == selected,
                        onClick = { gallery.select(index) },
                        text = { Text(pictureTitle(picture.title, index), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    )
                }
            }
            val picture = pictures[selected]
            PicturePage(controller, picture, pictureTitle(picture.title, selected), Modifier.weight(1f))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PicturePage(controller: SessionController, picture: Pm3Picture, title: String, modifier: Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val file = remember(picture) { controller.gallery.file(picture) }
    var loaded by remember(picture) { mutableStateOf<LoadedPicture?>(null) }
    var failed by remember(picture) { mutableStateOf(false) }
    var zoom by remember(picture) { mutableFloatStateOf(1f) }
    var offset by remember(picture) { mutableStateOf(Offset.Zero) }
    var note by remember(picture) { mutableStateOf<String?>(null) }
    LaunchedEffect(picture) {
        val result = withContext(Dispatchers.IO) { decodePicture(file) }
        loaded = result
        failed = result == null
    }

    fun zoomTo(value: Float) {
        zoom = value.coerceIn(1f, 8f)
        if (zoom == 1f) offset = Offset.Zero
    }

    fun run(action: suspend () -> String?) {
        scope.launch {
            note = try {
                action()
            } catch (e: IOException) {
                e.message ?: "The picture could not be copied."
            } catch (e: RuntimeException) {
                e.message ?: "The picture could not be shared."
            }
        }
    }

    Column(modifier) {
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds()
                .pointerInput(picture) {
                    detectTransformGestures { _, pan, gesture, _ ->
                        zoomTo(zoom * gesture)
                        if (zoom > 1f) offset += pan
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            val image = loaded
            when {
                image != null -> Image(
                    bitmap = remember(image) { image.bitmap.asImageBitmap() },
                    contentDescription = title,
                    modifier = Modifier.fillMaxSize().graphicsLayer {
                        scaleX = zoom
                        scaleY = zoom
                        translationX = offset.x
                        translationY = offset.y
                    },
                    contentScale = ContentScale.Fit,
                    filterQuality = FilterQuality.High
                )
                failed -> Text(
                    "Android cannot show this picture. Save or share it to open it elsewhere.",
                    Modifier.padding(24.dp),
                    textAlign = TextAlign.Center
                )
                else -> CircularProgressIndicator()
            }
        }
        loaded?.let {
            Text(
                "w: ${it.width}  h: ${it.height}",
                Modifier.fillMaxWidth().padding(4.dp),
                textAlign = TextAlign.Center,
                style = typography.bodyMedium
            )
        }
        note?.let {
            Text(
                it,
                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                textAlign = TextAlign.Center,
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )
        }
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
        ) {
            val padding = PaddingValues(horizontal = 12.dp)
            OutlinedButton(onClick = { zoomTo(zoom / 1.5f) }, contentPadding = padding) { Text("Zoom −") }
            OutlinedButton(onClick = { zoomTo(1f) }, contentPadding = padding) { Text("Fit") }
            OutlinedButton(onClick = { zoomTo(zoom * 1.5f) }, contentPadding = padding) { Text("Zoom +") }
            OutlinedButton(
                onClick = {
                    run {
                        val saved = withContext(Dispatchers.IO) { savePicture(context, file, title) }
                        controller.onResourcesChanged?.invoke()
                        "Saved ${saved.name} to the workspace."
                    }
                },
                contentPadding = padding
            ) { Text("Save") }
            OutlinedButton(
                onClick = {
                    run {
                        val send = withContext(Dispatchers.IO) { sharePictureIntent(context, file, title) }
                        context.startActivity(Intent.createChooser(send, "Share picture"))
                        null
                    }
                },
                contentPadding = padding
            ) { Text("Share") }
        }
    }
}
