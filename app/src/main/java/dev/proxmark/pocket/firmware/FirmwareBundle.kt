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

data class StandaloneMode(
    val name: String,
    val description: String,
    val file: String = "$name.elf",
    /** What the build says to check before using this mode, such as the antenna it needs. */
    val warning: String? = null
)

/** A standalone mode the build left out of a platform, and why. */
data class UnavailableMode(val name: String, val reason: String)

/**
 * One firmware build of native/build.py. The optional properties are what newer
 * manifests say about it; the computed ones also work for manifests without them.
 */
data class FirmwarePlatform(
    val id: String,
    val name: String,
    val standalone: List<StandaloneMode> = emptyList(),
    val unavailable: List<UnavailableMode> = emptyList(),
    val chip: ElfImage.Chip? = null,
    val minFlashKb: Int? = null,
    val rdv4: Boolean? = null,
    val spiFlash: Boolean? = null,
    val smartcard: Boolean? = null,
    val bluetooth: Boolean? = null,
    /** File names of the images, where they differ from the usual ones. */
    val files: Map<FirmwareImage, String> = emptyMap(),
    val standaloneArchive: String = "standalone.tar.xz",
    /** What the build says to check before flashing this platform, such as an untested port. */
    val warning: String? = null,
    /** The mode the regular full image has built in, or null for none. */
    val defaultStandalone: String? = null
) {
    val isPm5: Boolean get() = if (chip != null) chip == ElfImage.Chip.AT32 else id.startsWith("pm5")
    val isRdv4: Boolean get() = rdv4 ?: id.startsWith("rdv4")
    val hasSpiFlash: Boolean get() = spiFlash ?: (isRdv4 || isPm5 || id == "icopyx" || id == "ultimate" || "-flash" in id)
    val hasSmartcard: Boolean get() = smartcard ?: (isRdv4 || "smartcard" in id)

    /** Whether it talks to the Bluetooth add-on on the FPC connector. */
    val hasBtAddon: Boolean get() = bluetooth ?: (id == "rdv4-bt")

    /** The smallest microcontroller flash the images fit, in KiB. */
    val flashKb: Int get() = minFlashKb ?: if (id.endsWith("256")) 256 else if (isPm5) 1024 else 512
}

data class FirmwareManifest(val version: String, val platforms: List<FirmwarePlatform>) {
    fun platform(id: String?): FirmwarePlatform? = platforms.firstOrNull { it.id == id }

    companion object {
        // ids, mode and file names become path segments
        private val SEGMENT = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

        /** Reads the manifest native/build.py writes, ignoring anything it does not know. */
        @Throws(IOException::class)
        fun parse(text: String): FirmwareManifest {
            val json = try {
                JSONObject(text)
            } catch (e: JSONException) {
                throw IOException("The firmware manifest is damaged.", e)
            }
            val platforms = json.optJSONArray("platforms").objects().mapNotNull(::platform)
            return FirmwareManifest(json.string("version"), platforms.distinctBy { it.id })
        }

        private fun platform(entry: JSONObject): FirmwarePlatform? {
            val id = entry.string("id").takeIf(SEGMENT::matches) ?: return null
            val modes = entry.optJSONArray("standalone").values().mapNotNull { mode ->
                val details = mode as? JSONObject
                val name = details?.string("mode") ?: mode as? String ?: return@mapNotNull null
                if (!SEGMENT.matches(name)) return@mapNotNull null
                StandaloneMode(
                    name,
                    details?.string("description").orEmpty(),
                    details?.segment("file") ?: "$name.elf",
                    details?.string("warning")?.ifBlank { null }
                )
            }
            val unavailable = entry.optJSONArray("standalone_unavailable").objects().mapNotNull { mode ->
                val name = mode.string("mode").takeIf(SEGMENT::matches) ?: return@mapNotNull null
                UnavailableMode(name, mode.string("reason"))
            }
            val files = FirmwareImage.entries.mapNotNull { image ->
                entry.segment(image.key)?.let { image to it }
            }.toMap()
            return FirmwarePlatform(
                id = id,
                name = entry.string("name").ifBlank { id },
                standalone = modes.distinctBy { it.name },
                unavailable = unavailable.distinctBy { it.name },
                chip = ElfImage.Chip.entries.firstOrNull { it.name == entry.string("chip") },
                minFlashKb = entry.optInt("min_flash_kb").takeIf { it > 0 },
                rdv4 = entry.flag("rdv4"),
                spiFlash = entry.flag("spi_flash"),
                smartcard = entry.flag("smartcard"),
                bluetooth = entry.flag("bluetooth"),
                files = files,
                standaloneArchive = entry.segment("standalone_archive") ?: "standalone.tar.xz",
                warning = entry.string("warning").ifBlank { null },
                // older manifests say nothing: the 256K builds have no mode, the others this one
                defaultStandalone = if (entry.has("default_standalone")) {
                    entry.string("default_standalone").ifBlank { null }
                } else {
                    "LF_SAMYRUN".takeUnless { id.endsWith("256") }
                }
            )
        }

        private fun JSONArray?.values(): List<Any> =
            if (this == null) emptyList() else (0 until length()).mapNotNull { opt(it) }

        private fun JSONArray?.objects(): List<JSONObject> = values().filterIsInstance<JSONObject>()

        private fun JSONObject.string(key: String): String = if (isNull(key)) "" else optString(key)

        private fun JSONObject.segment(key: String): String? = string(key).takeIf(SEGMENT::matches)

        private fun JSONObject.flag(key: String): Boolean? = opt(key) as? Boolean
    }
}

/** The files of one platform, as `--flash --image` takes them. */
enum class FirmwareImage(val key: String, val file: String) {
    BOOTROM("bootrom", "bootrom.elf"),
    FULLIMAGE("fullimage", "fullimage.elf")
}

/**
 * The firmware native/build.py puts into the APK below assets/pm3/firmware.
 * [open] reads a file there and throws [IOException] when it is missing.
 */
class FirmwareBundle(
    val manifest: FirmwareManifest,
    private val open: (String) -> InputStream
) {
    // looked up once, when the bundle is loaded, so that planning does no I/O
    private val present: Set<Pair<String, FirmwareImage>> by lazy {
        manifest.platforms.flatMap { platform ->
            FirmwareImage.entries.filter { exists(platform.id, it) }.map { platform.id to it }
        }.toSet()
    }

    fun has(platform: String, image: FirmwareImage): Boolean = platform to image in present

    private fun exists(platform: String, image: FirmwareImage): Boolean = try {
        open("$platform/${fileName(platform, image)}").close()
        true
    } catch (_: IOException) {
        false
    }

    /** Copies an image into [directory], where the flasher can read it. */
    @Throws(IOException::class)
    fun extract(platform: String, image: FirmwareImage, directory: File): File {
        val file = fileName(platform, image)
        val target = target(directory, "$platform-$file")
        try {
            open("$platform/$file").use { input -> target.outputStream().use { input.copyTo(it) } }
        } catch (e: FileNotFoundException) {
            target.delete()
            throw IOException("This build has no $file for $platform.", e)
        } catch (e: IOException) {
            target.delete()
            throw e
        }
        return target
    }

    /** Unpacks the full image with the standalone [mode] from the platform's standalone.tar.xz. */
    @Throws(IOException::class)
    fun extractStandalone(platform: String, mode: String, directory: File): File {
        val entry = manifest.platform(platform)
        val file = entry?.standalone?.firstOrNull { it.name == mode }?.file ?: "$mode.elf"
        val archive = entry?.standaloneArchive ?: "standalone.tar.xz"
        val target = target(directory, "$platform-$mode.elf")
        try {
            XZInputStream(open("$platform/$archive").buffered()).use { tar ->
                if (!TarReader.extract(tar, file, target, MAX_IMAGE_BYTES)) {
                    throw IOException("This build has no $mode image for $platform.")
                }
            }
        } catch (e: FileNotFoundException) {
            throw IOException("This build has no standalone images for $platform.", e)
        } catch (e: IOException) {
            target.delete()
            throw e
        } catch (e: OutOfMemoryError) {
            target.delete()
            // the archive is compressed with a 64 MiB dictionary
            throw IOException("Not enough memory to unpack the standalone images.", e)
        }
        return target
    }

    private fun fileName(platform: String, image: FirmwareImage): String =
        manifest.platform(platform)?.files?.get(image) ?: image.file

    private fun target(directory: File, name: String): File {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create ${directory.name}.")
        return File(directory, name)
    }

    companion object {
        private const val ASSETS = "pm3/firmware"
        private const val MAX_IMAGE_BYTES = 8L * 1024 * 1024

        /** Null when this build carries no firmware. Reads assets, so not for the main thread. */
        fun load(context: Context): FirmwareBundle? {
            val open: (String) -> InputStream = { context.assets.open("$ASSETS/$it") }
            return try {
                val text = open("manifest.json").bufferedReader().use { it.readText() }
                FirmwareBundle(FirmwareManifest.parse(text), open).also { it.present }
            } catch (_: IOException) {
                null
            }
        }

        /** Where bundled images are unpacked before flashing. */
        fun unpackDirectory(context: Context): File = File(context.cacheDir, "pm3-firmware")
    }
}
