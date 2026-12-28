package dev.proxmark.pocket.firmware

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Takes one file out of a tar stream: the ustar, PAX and GNU forms that Python's
 * tarfile and the tar tools write.
 */
internal object TarReader {
    private const val BLOCK = 512
    private const val MAX_EXTENDED = 64 * 1024

    /** Writes the entry [wanted] to [target]. False when the archive has no such file. */
    fun extract(input: InputStream, wanted: String, target: File, maxBytes: Long): Boolean {
        val header = ByteArray(BLOCK)
        var longName: String? = null
        var longSize: Long? = null
        while (readHeader(input, header)) {
            if (header.all { it == ZERO }) return false
            verifyChecksum(header)
            val type = header[156].toInt().toChar()
            val extended = type == 'x' || type == 'g' || type == 'L' || type == 'K'
            val size = (if (extended) null else longSize) ?: number(header, 124, 12)
            if (size < 0) throw damaged()
            when (type) {
                'x' -> {
                    val records = paxRecords(data(input, size))
                    records["path"]?.let { longName = it }
                    records["size"]?.let { longSize = it.toLongOrNull() ?: throw damaged() }
                }
                'L' -> longName = data(input, size).toString(Charsets.UTF_8).trimEnd('\u0000')
                // global PAX headers and long link names do not change what is read
                'g', 'K' -> skip(input, padded(size))
                else -> {
                    val name = longName ?: entryName(header)
                    longName = null
                    longSize = null
                    if ((type == '0' || type == '\u0000') && name.removePrefix("./") == wanted) {
                        if (size > maxBytes) throw IOException("$wanted is too large ($size bytes).")
                        target.outputStream().use { copy(input, it, size) }
                        return true
                    }
                    skip(input, padded(size))
                }
            }
        }
        return false
    }

    private val ZERO = 0.toByte()

    private fun damaged() = IOException("The archive is damaged.")

    private fun padded(size: Long) = (size + BLOCK - 1) / BLOCK * BLOCK

    // false at a clean end of the stream
    private fun readHeader(input: InputStream, header: ByteArray): Boolean {
        var filled = 0
        while (filled < BLOCK) {
            val n = input.read(header, filled, BLOCK - filled)
            if (n < 0) {
                if (filled == 0) return false
                throw damaged()
            }
            filled += n
        }
        return true
    }

    private fun verifyChecksum(header: ByteArray) {
        val expected = number(header, 148, 8)
        var sum = 0L
        for (index in header.indices) {
            sum += if (index in 148 until 156) ' '.code else header[index].toInt() and 0xFF
        }
        if (sum != expected) throw damaged()
    }

    // octal text, or big-endian binary when the first byte has its top bit set (GNU)
    private fun number(header: ByteArray, offset: Int, length: Int): Long {
        if (header[offset].toInt() and 0x80 != 0) {
            var value = (header[offset].toInt() and 0x7F).toLong()
            for (index in offset + 1 until offset + length) {
                value = (value shl 8) or (header[index].toInt() and 0xFF).toLong()
            }
            return value
        }
        val text = text(header, offset, length).trim()
        return if (text.isEmpty()) 0 else text.toLongOrNull(8) ?: throw damaged()
    }

    private fun text(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && header[end] != ZERO) end++
        return String(header, offset, end - offset, Charsets.UTF_8)
    }

    private fun entryName(header: ByteArray): String {
        val name = text(header, 0, 100)
        val prefix = if (text(header, 257, 6).startsWith("ustar")) text(header, 345, 155) else ""
        return if (prefix.isEmpty()) name else "$prefix/$name"
    }

    private fun data(input: InputStream, size: Long): ByteArray {
        if (size > MAX_EXTENDED) throw damaged()
        val out = ByteArrayOutputStream()
        copy(input, out, size)
        skip(input, padded(size) - size)
        return out.toByteArray()
    }

    // PAX records are "<length> <key>=<value>\n", the length counting the whole record
    private fun paxRecords(data: ByteArray): Map<String, String> {
        val records = HashMap<String, String>()
        var start = 0
        while (start < data.size) {
            var space = start
            while (space < data.size && data[space] != ' '.code.toByte()) space++
            val length = String(data, start, space - start, Charsets.US_ASCII).toIntOrNull() ?: break
            if (length <= space - start + 1 || start + length > data.size) break
            val record = String(data, space + 1, start + length - space - 2, Charsets.UTF_8)
            val equals = record.indexOf('=')
            if (equals > 0) records[record.substring(0, equals)] = record.substring(equals + 1)
            start += length
        }
        return records
    }

    private fun copy(input: InputStream, output: java.io.OutputStream, size: Long) {
        val buffer = ByteArray(16 * 1024)
        var left = size
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) throw damaged()
            output.write(buffer, 0, n)
            left -= n
        }
    }

    private fun skip(input: InputStream, size: Long) {
        val buffer = ByteArray(16 * 1024)
        var left = size
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) throw damaged()
            left -= n
        }
    }
}
