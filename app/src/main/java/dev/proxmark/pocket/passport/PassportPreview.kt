package dev.proxmark.pocket.passport

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/*
 * What the passport screen shows of a dump's files. Reading and decoding happen
 * here, off the main thread, and take no more than the screen can show.
 */

internal const val HEX_PREVIEW_BYTES = 1024

/** A hex view of the first [HEX_PREVIEW_BYTES] of [input], a file of [size] bytes. */
internal fun hexPreview(input: InputStream, size: Long): String {
    val data = ByteArray(minOf(size, HEX_PREVIEW_BYTES.toLong()).toInt())
    var length = 0
    while (length < data.size) {
        val count = input.read(data, length, data.size - length)
        if (count < 0) break
        length += count
    }
    return buildString {
        for (start in 0 until length step 8) {
            append("%04X  ".format(start))
            val end = minOf(start + 8, length)
            for (i in start until start + 8) append(if (i < end) "%02X ".format(data[i].toInt() and 0xFF) else "   ")
            append(' ')
            for (i in start until end) append(if (data[i].toInt() in 32..126) data[i].toInt().toChar() else '.')
            append('\n')
        }
        if (size > length) append("… $size bytes in all")
    }.trimEnd()
}

/** The picture of [file], scaled down towards a [width] by [height] pixel box it is fitted into. */
internal fun sampledPicture(file: File, width: Int, height: Int): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    var sample = 1
    // fitted, one side fills the box: halve while that side still covers it
    while (bounds.outWidth / (sample * 2) >= width || bounds.outHeight / (sample * 2) >= height) sample *= 2
    BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
}.getOrNull()

/** A decoded picture, or a null [bitmap] where the file is none. */
internal class Picture(val bitmap: Bitmap?)

/** Null while loading. */
@Composable
internal fun rememberPicture(file: File?, width: Dp, height: Dp): Picture? {
    val (w, h) = with(LocalDensity.current) { width.roundToPx() to height.roundToPx() }
    val picture by produceState<Picture?>(null, file, w, h) {
        value = null
        value = withContext(Dispatchers.IO) { Picture(file?.let { sampledPicture(it, w, h) }) }
    }
    return picture
}

/** Empty while loading. */
@Composable
internal fun rememberHexPreview(file: File): String {
    val text by produceState("", file) {
        value = ""
        value = withContext(Dispatchers.IO) {
            runCatching { file.inputStream().use { hexPreview(it, file.length()) } }.getOrDefault("The file could not be read.")
        }
    }
    return text
}
