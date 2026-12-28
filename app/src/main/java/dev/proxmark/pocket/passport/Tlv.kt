package dev.proxmark.pocket.passport

/*
 * The BER-TLV reader of the eMRTD data groups, as in tools/ePassport/epassport/emrtd/tlv.py:
 * truncated dumps give a partial result rather than an error.
 */

/** [encoded] is the whole object, tag and length included. */
internal class Tlv(val tag: Int, val value: ByteArray, val encoded: ByteArray, val children: List<Tlv>) {
    val constructed: Boolean get() = (encoded[0].toInt() and 0x20) != 0
    val tagHex: String get() = "%02X".format(tag).let { if (it.length % 2 == 0) it else "0$it" }

    fun walk(): Sequence<Tlv> = sequence {
        yield(this@Tlv)
        for (child in children) yieldAll(child.walk())
    }

    fun find(tag: Int): Tlv? = walk().firstOrNull { it.tag == tag }
    fun findAll(tag: Int): List<Tlv> = walk().filter { it.tag == tag }.toList()

    companion object {
        private const val MAX_DEPTH = 32

        fun parse(data: ByteArray): List<Tlv> = parse(data, 0)

        private fun parse(data: ByteArray, depth: Int): List<Tlv> {
            val out = ArrayList<Tlv>()
            var pos = 0
            while (pos < data.size) {
                // padding between objects
                if (data[pos].toInt() == 0 || data[pos] == 0xFF.toByte()) {
                    pos++
                    continue
                }
                val start = pos
                val first = data[pos++].toInt() and 0xFF
                var tag = first
                if (first and 0x1F == 0x1F) {
                    do {
                        if (pos >= data.size || tag > 0xFFFFFF) return out
                        tag = (tag shl 8) or (data[pos].toInt() and 0xFF)
                    } while (data[pos++].toInt() and 0x80 != 0)
                }
                if (pos >= data.size) return out
                var length = (data[pos++].toInt() and 0xFF).toLong()
                if (length >= 0x80) {
                    val count = (length and 0x7F).toInt()
                    // indefinite lengths do not occur in these files
                    if (count == 0 || count > 4 || pos + count > data.size) return out
                    length = 0
                    repeat(count) { length = (length shl 8) or (data[pos++].toLong() and 0xFF) }
                }
                val end = minOf(pos + length, data.size.toLong()).toInt()
                val value = data.copyOfRange(pos, end)
                val children = if (first and 0x20 != 0 && depth < MAX_DEPTH) parse(value, depth + 1) else emptyList()
                out.add(Tlv(tag, value, data.copyOfRange(start, end), children))
                pos = end
            }
            return out
        }

        fun find(nodes: List<Tlv>, tag: Int): Tlv? = nodes.firstNotNullOfOrNull { it.find(tag) }

        /** An LDS text field, UTF-8 with a Latin-1 fallback. */
        fun text(value: ByteArray): String {
            val decoded = value.toString(Charsets.UTF_8)
            val text = if ('\uFFFD' in decoded) value.toString(Charsets.ISO_8859_1) else decoded
            return text.trimEnd('\u0000').trim()
        }
    }
}
