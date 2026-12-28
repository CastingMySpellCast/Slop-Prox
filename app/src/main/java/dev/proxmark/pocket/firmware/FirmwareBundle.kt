package dev.proxmark.pocket.firmware

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.tukaani.xz.XZInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

data class StandaloneMode(val name: String, val description: String)

data class FirmwarePlatform(
    val id: String,
    val name: String,
    val standalone: List<StandaloneMode> = emptyList()
)

data class FirmwareManifest(val version: String, val platforms: List<FirmwarePlatform>) {
    fun platform(id: String?): FirmwarePlatform? = platforms.firstOrNull { it.id == id }

    companion object {
        // ids and mode names become path segments
        private val SEGMENT = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

        /** Reads the manifest native/build.py writes, ignoring anything it does not know. */
        @Throws(IOException::class)
        fun parse(text: String): FirmwareManifest {
            val json = try {
                JSONObject(text)
            } catch (e: JSONException) {
                throw IOException("The firmware manifest is damaged.", e)
            }
            val platforms = json.optJSONArray("platforms").objects().mapNotNull { entry ->
                val id = entry.string("id").takeIf(SEGMENT::matches) ?: return@mapNotNull null
                val modes = entry.optJSONArray("standalone").values().mapNotNull { mode ->
                    val name = (mode as? JSONObject)?.string("mode") ?: mode as? String ?: return@mapNotNull null
                    if (!SEGMENT.matches(name)) return@mapNotNull null
                    StandaloneMode(name, (mode as? JSONObject)?.string("description").orEmpty())
                }
                FirmwarePlatform(id, entry.string("name").ifBlank { id }, modes.distinctBy { it.name })
            }
            return FirmwareManifest(json.string("version"), platforms.distinctBy { it.id })
        }

        private fun JSONArray?.values(): List<Any> =
            if (this == null) emptyList() else (0 until length()).mapNotNull { opt(it) }

        private fun JSONArray?.objects(): List<JSONObject> = values().filterIsInstance<JSONObject>()

        private fun JSONObject.string(key: String): String = if (isNull(key)) "" else optString(key)
    }
}

/** The files of one platform, as `--flash --image` takes them. */
enum class FirmwareImage(val file: String) {
    BOOTROM("bootrom.elf"),
    FULLIMAGE("fullimage.elf")
}

/**
 * The firmware native/build.py puts into the APK below assets/pm3/firmware.
 * [open] reads a file there and throws [IOException] when it is missing.
 */
class FirmwareBundle(
    val manifest: FirmwareManifest,
    private val open: (String) -> InputStream
) {
    fun has(platform: String, image: FirmwareImage): Boolean = try {
        open("$platform/${image.file}").close()
        true
    } catch (_: IOException) {
        false
    }

    /** Copies an image into [directory], where the flasher can read it. */
    @Throws(IOException::class)
    fun extract(platform: String, image: FirmwareImage, directory: File): File {
        val target = target(directory, "$platform-${image.file}")
        try {
            open("$platform/${image.file}").use { input -> target.outputStream().use { input.copyTo(it) } }
        } catch (e: FileNotFoundException) {
            throw IOException("This build has no ${image.file} for $platform.", e)
        }
        return target
    }

    /** Unpacks the full image with the standalone [mode] from the platform's standalone.tar.xz. */
    @Throws(IOException::class)
    fun extractStandalone(platform: String, mode: String, directory: File): File {
        val target = target(directory, "$platform-$mode.elf")
        try {
            XZInputStream(open("$platform/standalone.tar.xz").buffered()).use { tar ->
                if (!TarReader.extract(tar, "$mode.elf", target, MAX_IMAGE_BYTES)) {
                    throw IOException("This build has no $mode image for $platform.")
                }
            }
        } catch (e: FileNotFoundException) {
            throw IOException("This build has no standalone images for $platform.", e)
        } catch (e: OutOfMemoryError) {
            // the archive is compressed with a 64 MiB dictionary
            throw IOException("Not enough memory to unpack the standalone images.", e)
        }
        return target
    }

    private fun target(directory: File, name: String): File {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create ${directory.name}.")
        return File(directory, name)
    }

    companion object {
        private const val ASSETS = "pm3/firmware"
        private const val MAX_IMAGE_BYTES = 8L * 1024 * 1024

        /** Null when this build carries no firmware. */
        fun load(context: Context): FirmwareBundle? {
            val open: (String) -> InputStream = { context.assets.open("$ASSETS/$it") }
            return try {
                val text = open("manifest.json").bufferedReader().use { it.readText() }
                FirmwareBundle(FirmwareManifest.parse(text), open)
            } catch (_: IOException) {
                null
            }
        }

        /** Where bundled images are unpacked before flashing. */
        fun unpackDirectory(context: Context): File = File(context.cacheDir, "pm3-firmware")
    }
}
