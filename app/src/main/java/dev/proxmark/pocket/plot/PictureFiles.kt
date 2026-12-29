package dev.proxmark.pocket.plot

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.content.FileProvider
import dev.proxmark.pocket.nativebridge.Pm3Resources
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

/**
 * What a picture file holds, told from its content: the client names what it
 * does not recognise `.bin`, such as a TIFF or SVG from an NDEF record.
 */
enum class PictureFormat(val extension: String, val mimeType: String) {
    JPEG("jpg", "image/jpeg"),
    PNG("png", "image/png"),
    GIF("gif", "image/gif"),
    BMP("bmp", "image/bmp"),
    WEBP("webp", "image/webp"),
    HEIF("heic", "image/heif"),
    ICO("ico", "image/x-icon"),
    TIFF("tif", "image/tiff"),
    SVG("svg", "image/svg+xml"),
    UNKNOWN("bin", "application/octet-stream");

    companion object {
        private const val HEAD = 4096
        private val HEIF_BRANDS = setOf("heic", "heix", "hevc", "mif1", "msf1", "avif")

        fun of(file: File): PictureFormat = try {
            file.inputStream().use { input ->
                val head = ByteArray(HEAD)
                var length = 0
                while (length < HEAD) {
                    val n = input.read(head, length, HEAD - length)
                    if (n < 0) break
                    length += n
                }
                of(head.copyOf(length))
            }
        } catch (_: IOException) {
            UNKNOWN
        }

        fun of(head: ByteArray): PictureFormat {
            fun at(offset: Int, vararg bytes: Int) =
                head.size >= offset + bytes.size && bytes.indices.all { head[offset + it] == bytes[it].toByte() }
            fun text(offset: Int, length: Int) =
                if (head.size >= offset + length) String(head, offset, length, Charsets.ISO_8859_1) else ""
            return when {
                at(0, 0xff, 0xd8, 0xff) -> JPEG
                at(0, 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a) -> PNG
                text(0, 4) == "GIF8" -> GIF
                text(0, 2) == "BM" -> BMP
                text(0, 4) == "RIFF" && text(8, 4) == "WEBP" -> WEBP
                text(4, 4) == "ftyp" && text(8, 4) in HEIF_BRANDS -> HEIF
                at(0, 0, 0, 1, 0) -> ICO
                at(0, 0x49, 0x49, 0x2a, 0) || at(0, 0x4d, 0x4d, 0, 0x2a) -> TIFF
                isSvg(String(head, Charsets.UTF_8)) -> SVG
                else -> UNKNOWN
            }
        }

        private fun isSvg(start: String): Boolean {
            val text = start.removePrefix("\uFEFF").trimStart()
            return text.startsWith("<svg") ||
                (text.startsWith("<?xml") || text.startsWith("<!DOCTYPE svg") || text.startsWith("<!--")) &&
                "<svg" in text
        }
    }
}

/** A decoded picture and the size of the image in its file. */
class LoadedPicture(val bitmap: Bitmap, val width: Int, val height: Int)

/** The tab's name, numbered from one like the desktop's when the client gave none. */
fun pictureTitle(title: String, index: Int): String = title.trim().ifEmpty { "Image ${index + 1}" }

/** The name of a saved or shared copy: the title and time, with the extension of its content. */
fun pictureCopyName(title: String, format: PictureFormat, time: Date = Date()): String {
    val safe = title.replace(Regex("[^A-Za-z0-9-]+"), "_").trim('_', '-').take(40).ifEmpty { "picture" }
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(time)
    return "${safe}_$stamp.${format.extension}"
}

/**
 * Decodes off the main thread, scaled down past [maxSide]. Null when Android
 * cannot read the file, such as SVG and TIFF, which can still be saved or shared.
 */
fun decodePicture(file: File, maxSide: Int = 4096): LoadedPicture? {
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

/**
 * Removes the pictures of an earlier run: the client's own, which can be a passport's face
 * and signature, and the copies made to share. A saved copy is in the workspace.
 */
fun clearPictureCaches(context: Context) {
    for (name in listOf("pm3-gui", "shared-pictures")) File(context.cacheDir, name).deleteRecursively()
}

/** Copies [source] into [directory] under a name that is not taken. */
@Throws(IOException::class)
fun copyPicture(source: File, directory: File, name: String): File {
    directory.mkdirs()
    var target = File(directory, name)
    var n = 2
    while (target.exists()) {
        target = File(directory, name.substringBeforeLast('.') + "_$n." + name.substringAfterLast('.'))
        n++
    }
    return source.copyTo(target)
}

/** Keeps a copy in the workspace, where the file list finds it. */
@Throws(IOException::class)
fun savePicture(context: Context, source: File, title: String): File =
    copyPicture(source, Pm3Resources.pm3Dir(context), pictureCopyName(title, PictureFormat.of(source)))

/** A send intent for a copy of the picture: the client reuses its file names. */
@Throws(IOException::class)
fun sharePictureIntent(context: Context, source: File, title: String): Intent {
    val format = PictureFormat.of(source)
    val copy = copyPicture(source, File(context.cacheDir, "shared-pictures"), pictureCopyName(title, format))
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", copy)
    return Intent(Intent.ACTION_SEND).apply {
        type = format.mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(copy.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
