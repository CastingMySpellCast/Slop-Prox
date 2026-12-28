package dev.proxmark.pocket.nativebridge

import java.io.ByteArrayOutputStream
import java.security.SecureRandom

/** Something the client tells the app besides terminal text, see native/patches. */
sealed interface Pm3Event {
    /** The client is waiting for a command. The prompt text follows in the output. */
    data object Prompt : Pm3Event

    /** Exit status of the command that just finished. */
    data class Status(val code: Int) : Pm3Event

    /** Sent after connecting, with what the reader's firmware and hardware offer. */
    data class Device(val capabilities: Pm3Capabilities) : Pm3Event

    /** show, update, export or hide of the plot window. Data is in the GUI directory's graph.bin. */
    data class Plot(val action: String, val sequence: Long) : Pm3Event

    /** Percentage of the firmware segment being written. */
    data class Flash(val percent: Int) : Pm3Event

    /** add, clear or hide of the picture window (e-document photos and the like). */
    data class Picture(val action: String, val file: String = "", val title: String = "") : Pm3Event
}

data class Pm3Capabilities(
    val isPm5: Boolean = false,
    val isRdv4: Boolean = false,
    val hasFlash: Boolean = false,
    val hasSmartcard: Boolean = false,
    val viaFpc: Boolean = false,
    val hasBwm: Boolean = false,
    val emulatorBytes: Int = 0
)

internal fun parsePm3Event(text: String): Pm3Event? {
    val parts = text.split(';')
    return when (parts[0]) {
        "prompt" -> Pm3Event.Prompt
        "status" -> parts.getOrNull(1)?.toIntOrNull()?.let { Pm3Event.Status(it) }
        "device" -> {
            val values = parts.getOrNull(1).orEmpty().split(',').mapNotNull { entry ->
                val key = entry.substringBefore('=')
                entry.substringAfter('=', "").toIntOrNull()?.let { key to it }
            }.toMap()
            fun on(key: String) = values[key] == 1
            Pm3Event.Device(
                Pm3Capabilities(
                    isPm5 = on("pm5"), isRdv4 = on("rdv4"), hasFlash = on("flash"),
                    hasSmartcard = on("smartcard"), viaFpc = on("fpc"), hasBwm = on("bwm"),
                    emulatorBytes = values["em"] ?: 0
                )
            )
        }
        "flash" -> parts.getOrNull(1)?.toIntOrNull()?.let { Pm3Event.Flash(it.coerceIn(0, 100)) }
        "plot" -> Pm3Event.Plot(parts.getOrElse(1) { "" }, parts.getOrNull(2)?.toLongOrNull() ?: 0L)
        "picture" -> Pm3Event.Picture(parts.getOrElse(1) { "" }, parts.getOrElse(2) { "" }, parts.getOrElse(3) { "" })
        else -> null
    }
}

/** Environment variable with the secret that the app events of one process carry. */
internal const val PM3_APP_SECRET = "PM3_APP_SECRET"

private val random = SecureRandom()

internal fun newMarkerSecret(): String =
    ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }

/**
 * Splits the client's output into terminal bytes and app events, which arrive as
 * `ESC ] 5113 ; secret ; event BEL`. Sequences may be cut anywhere between reads.
 * One without the launch's [secret] is ordinary output: tags and files hold what
 * they like, and the client prints it.
 */
internal class Pm3OutputParser(
    private val secret: String,
    private val onBytes: (ByteArray, Int, Int) -> Unit,
    private val onEvent: (Pm3Event) -> Unit
) {
    private var matched = 0
    private var inEvent = false
    private val event = ByteArrayOutputStream()

    fun feed(data: ByteArray, length: Int) {
        var textStart = 0
        var i = 0
        while (i < length) {
            val b = data[i]
            if (inEvent) {
                when {
                    b == BEL -> {
                        inEvent = false
                        val text = event.toString("UTF-8")
                        if (text.startsWith("$secret;")) {
                            parsePm3Event(text.substring(secret.length + 1))?.let(onEvent)
                        } else {
                            val held = PREFIX + event.toByteArray() + BEL
                            onBytes(held, 0, held.size)
                        }
                        textStart = i + 1
                    }
                    // events hold no ESC: the earlier start was not one of ours
                    b == ESC || event.size() >= MAX_EVENT -> {
                        // not one of ours after all, let it through
                        inEvent = false
                        val held = PREFIX + event.toByteArray()
                        onBytes(held, 0, held.size)
                        textStart = i
                        continue
                    }
                    else -> event.write(b.toInt())
                }
                i++
                continue
            }
            if (b == PREFIX[matched]) {
                if (matched == 0 && i > textStart) onBytes(data, textStart, i - textStart)
                matched++
                i++
                textStart = i
                if (matched == PREFIX.size) {
                    matched = 0
                    inEvent = true
                    event.reset()
                }
                continue
            }
            if (matched > 0) {
                // a false start: the held bytes were ordinary output
                onBytes(PREFIX, 0, matched)
                matched = 0
                textStart = i
                continue
            }
            i++
        }
        if (!inEvent && matched == 0 && length > textStart) {
            onBytes(data, textStart, length - textStart)
        }
    }

    private companion object {
        val PREFIX = byteArrayOf(0x1b) + "]5113;".toByteArray(Charsets.US_ASCII)
        const val BEL: Byte = 0x07
        const val ESC: Byte = 0x1b
        const val MAX_EVENT = 1024
    }
}
