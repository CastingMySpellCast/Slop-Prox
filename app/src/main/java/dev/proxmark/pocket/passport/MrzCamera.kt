package dev.proxmark.pocket.passport

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import dev.proxmark.pocket.nativebridge.Pm3Launcher
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/*
 * On-device OCR of a photo of the data page with the bundled Tesseract. The
 * photo and everything made from it are deleted as soon as they have been read.
 */

private const val WHITELIST = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ<"

/** Where in the photo the MRZ may be, as fractions of its height, likeliest first. */
private val BANDS = listOf(0.55f to 1f, 0.3f to 0.75f, 0f to 1f, 0.7f to 1f)

internal fun loadPhoto(file: File): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    // Stretched to the width the recognition wants, a sliver would not fit in memory.
    if (bounds.outWidth > 0 && maxOf(bounds.outWidth, bounds.outHeight) > 20L * minOf(bounds.outWidth, bounds.outHeight)) {
        throw IOException("The picture is too narrow to be a data page.")
    }
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2600) sample *= 2
    val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
        ?: throw IOException("The photo could not be decoded.")
    val degrees = runCatching {
        when (ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
    }.getOrDefault(0f)
    if (degrees == 0f) return bitmap
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees) }, true)
}

private fun gray(bitmap: Bitmap, from: Float, to: Float): Triple<ByteArray, Int, Int> {
    val top = (bitmap.height * from).toInt()
    val height = maxOf(1, (bitmap.height * to).toInt() - top)
    val crop = Bitmap.createBitmap(bitmap, 0, top, bitmap.width, height)
    val width = minOf(1800, maxOf(1200, crop.width))
    val scaled = Bitmap.createScaledBitmap(crop, width, maxOf(1, height * width / crop.width), true)
    val pixels = IntArray(scaled.width * scaled.height)
    scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
    val out = ByteArray(pixels.size) { i ->
        val p = pixels[i]
        (((p shr 16 and 0xFF) * 77 + (p shr 8 and 0xFF) * 150 + (p and 0xFF) * 29) shr 8).toByte()
    }
    return Triple(out, scaled.width, scaled.height)
}

/** Black and white at Otsu's threshold, for dim photos. */
internal fun binarize(pixels: ByteArray): ByteArray {
    val histogram = IntArray(256)
    for (p in pixels) histogram[p.toInt() and 0xFF]++
    val total = pixels.size.toDouble()
    val sum = histogram.indices.sumOf { it.toDouble() * histogram[it] }
    var below = 0.0
    var belowSum = 0.0
    var best = 0.0
    var threshold = 127
    for (level in 0..255) {
        below += histogram[level]
        belowSum += level.toDouble() * histogram[level]
        if (below == 0.0 || below == total) continue
        val difference = belowSum / below - (sum - belowSum) / (total - below)
        val between = below * (total - below) * difference * difference
        if (between > best) {
            best = between
            threshold = level
        }
    }
    return ByteArray(pixels.size) { if ((pixels[it].toInt() and 0xFF) > threshold) 255.toByte() else 0 }
}

/** Runs tesseract on one image and returns its text. */
internal fun tesseract(launcher: Pm3Launcher, image: File): String {
    val base = File(image.parentFile, image.nameWithoutExtension)
    val process = launcher.startTool(
        "tesseract",
        listOf(image.absolutePath, base.absolutePath, "--psm", "6", "-c", "tessedit_char_whitelist=$WHITELIST"),
        100, mapOf("TESSDATA_PREFIX" to File(launcher.shareDir, "tessdata").absolutePath)
    )
    thread(isDaemon = true) { runCatching { process.inputStream.use { it.readBytes() } } }
    // a cancel interrupts the wait, and the tool must not run on
    try {
        if (!process.waitFor(30, TimeUnit.SECONDS)) throw IOException("The text recognition took too long.")
    } finally {
        process.destroy()
    }
    val output = File(base.path + ".txt")
    if (!output.isFile) throw IOException("The text recognition failed.")
    return output.readText().also { output.delete() }
}

/** Finds a valid MRZ in [photo], then deletes the photo. */
internal fun recognisePhoto(photo: File, scratch: File, ocr: (File) -> String): MrzText.Result {
    // a folder of its own: a cancelled recognition may still be running
    val dir = File(scratch, "mrz-ocr/${UUID.randomUUID()}")
    try {
        dir.mkdirs()
        val bitmap = loadPhoto(photo)
        var best = MrzText.Result(null, false, "No MRZ found in the photo.")
        for ((from, to) in BANDS) {
            val (pixels, width, height) = gray(bitmap, from, to)
            for (variant in listOf<(ByteArray) -> ByteArray>({ it }, ::binarize)) {
                val image = File(dir, "strip.pgm")
                image.outputStream().use {
                    it.write("P5\n$width $height\n255\n".toByteArray())
                    it.write(variant(pixels))
                }
                val result = MrzText.read(ocr(image))
                if (result.mrz != null) return result
                if (result.reason.startsWith("Check digits")) best = result
            }
        }
        return best
    } finally {
        dir.deleteRecursively()
        photo.delete()
    }
}
