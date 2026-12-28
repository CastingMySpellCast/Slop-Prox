package dev.proxmark.pocket.plot

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import androidx.core.content.FileProvider
import dev.proxmark.pocket.Pm3Picture
import dev.proxmark.pocket.R
import dev.proxmark.pocket.SessionController
import dev.proxmark.pocket.Symbol
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.Pm3Runtime
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A decoded picture and the size of the image in its file. */
internal class LoadedPicture(val bitmap: Bitmap, val width: Int, val height: Int)

internal fun pictureTitle(title: String, index: Int): String = title.trim().ifEmpty { "Image ${index + 1}" }

internal fun pictureMimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "gif" -> "image/gif"
    "bmp" -> "image/bmp"
    "webp" -> "image/webp"
    else -> "application/octet-stream"
}

/** The name of a saved or shared copy: the title and time, with the picture's extension. */
internal fun pictureCopyName(title: String, source: String, time: Date = Date()): String {
    val safe = title.replace(Regex("[^A-Za-z0-9-]+"), "_").trim('_').take(40).ifEmpty { "picture" }
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(time)
    return "${safe}_$stamp.${source.substringAfterLast('.', "bin")}"
}

/** Null when Android cannot read the file, such as an image type it does not know. */
internal fun decodePicture(file: File, maxSide: Int = 4096): LoadedPicture? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    val width = bounds.outWidth
    val height = bounds.outHeight
    if (width <= 0 || height <= 0) return null
    var sample = 1
    while (max(width, height) / sample > maxSide) sample *= 2
    val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    return bitmap?.let { LoadedPicture(it, width, height) }
}

/** Copies [source] into [directory] under a name that is not taken. */
internal fun copyPicture(source: File, directory: File, name: String): File {
    directory.mkdirs()
    var target = File(directory, name)
    var n = 2
    while (target.exists()) {
        target = File(directory, name.substringBeforeLast('.') + "_$n." + name.substringAfterLast('.'))
        n++
    }
    return source.copyTo(target)
}

/** A send intent for a copy of the picture: the client reuses its file names. */
internal fun sharePictureIntent(context: Context, source: File, title: String): Intent {
    val directory = File(context.cacheDir, "shared-pictures")
    val copy = copyPicture(source, directory, pictureCopyName(title, source.name))
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", copy)
    return Intent(Intent.ACTION_SEND).apply {
        type = pictureMimeType(copy.name)
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(copy.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

/** The desktop picture window: one tab per picture the client showed. */
@Composable
internal fun PictureScreen(controller: SessionController) {
    val pictures = controller.pictures
    if (pictures.isEmpty()) return
    val selected = controller.selectedPicture.coerceIn(0, pictures.lastIndex)
    Surface(Modifier.fillMaxSize().testTag("picture-window"), color = colorScheme.surface) {
        Column(Modifier.safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { controller.showPictures = false }) { Symbol(R.drawable.ic_close, "Close pictures") }
                Text("Picture Viewer (${pictures.size})", style = typography.titleMedium)
            }
            ScrollableTabRow(selectedTabIndex = selected, edgePadding = 8.dp) {
                pictures.forEachIndexed { index, picture ->
                    Tab(
                        selected = index == selected,
                        onClick = { controller.selectedPicture = index },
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
    val file = remember(picture) { File(Pm3Runtime(context.applicationContext).guiDir, picture.file) }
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
                        val saved = withContext(Dispatchers.IO) {
                            copyPicture(file, Pm3Resources.pm3Dir(context), pictureCopyName(title, file.name))
                        }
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
