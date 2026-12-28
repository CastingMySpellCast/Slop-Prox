package dev.proxmark.pocket.nfc

import org.json.JSONObject

private const val MAX_BLOCKS = 256
/** READ errors that mean there is no such block, as the client takes them. */
private val NO_SUCH_BLOCK = setOf(0x0F, 0x10)

/** What a phone read from an ISO 15693 tag. */
class Iso15693DumpResult(
    /** Wire order, so the last byte is `E0`. */
    val uid: ByteArray,
    val dsfid: Int,
    val afi: Int,
    val icReference: Int,
    val blockSize: Int,
    /** Blocks by number; the ones the tag refused are absent. */
    val blocks: Map<Int, ByteArray>,
    /** The size the tag reports, or null when it does not say. */
    val declaredBlocks: Int?,
    val locks: Map<Int, Int>,
    val cardGone: Boolean,
    /** For a tag that does not say its size: it was read until it answered that there is no further block. */
    val reachedEnd: Boolean = false
) {
    /** Blocks from 0 without a gap. Only these go into the client's image, so no unread block is restored. */
    val leading: Int = generateSequence(0) { it + 1 }.first { it !in blocks }

    val complete: Boolean get() = !cardGone && leading > 0 && (declaredBlocks?.let { leading >= it } ?: reachedEnd)

    /** The client's `15693 v5` JSON, or null when block 0 was not read. */
    fun json(): String? {
        if (leading == 0) return null
        fun hex(value: Int) = "%02X".format(value and 0xFF)
        fun hex(value: ByteArray) = PhoneNfcProtocol.bytesToCompactHex(value)
        val card = JSONObject()
            .put("uid", hex(uid))
            .put("dsfid", hex(dsfid))
            .put("dsfidlock", "00")
            .put("afi", hex(afi))
            .put("afilock", "00")
            .put("bytesperpage", hex(blockSize))
            // Two bytes, little endian.
            .put("pagescount", hex(leading) + hex(leading ushr 8))
            .put("ic", hex(icReference))
            .put("locks", (0 until leading).joinToString("") { hex(locks[it] ?: 0) })
            .put("random", "0000")
            .put("privacypasswd", "00000000")
            .put("state", "00")
        val rows = JSONObject()
        for ((index, data) in blocks.toSortedMap()) rows.put(index.toString(), hex(data))
        return JSONObject()
            .put("Created", "proxmark3")
            .put("FileType", "15693 v5")
            .put("Card", card)
            .put("blocks", rows)
            .toString(2)
    }
}

object Iso15693Ops {

    fun dump(card: RawCard, tagId: ByteArray, progress: (String) -> Unit = {}): Iso15693DumpResult {
        var uid = when {
            tagId.size == 8 && tagId[0] == 0xE0.toByte() && tagId[7] != 0xE0.toByte() -> tagId.reversedArray()
            else -> tagId.copyOf(8)
        }
        var dsfid = 0
        var afi = 0
        var icReference = 0
        var blockSize = 4
        var declared: Int? = null
        val blocks = LinkedHashMap<Int, ByteArray>()
        val locks = HashMap<Int, Int>()
        var gone = false
        var silent = 0
        var reachedEnd = false

        fun send(command: ByteArray): ByteArray? {
            repeat(2) {
                card.transceive(command)?.let { answer ->
                    silent = 0
                    return answer
                }
                card.reselect()
            }
            // A tag that answers nothing several times in a row has left.
            if (++silent >= 3) throw CardGone()
            return null
        }

        try {
            progress("Querying ISO 15693 system information…")
            val info = send(byteArrayOf(0x02, 0x2B))
            if (info != null && info.size >= 10 && info[0] == 0x00.toByte()) {
                val flags = info[1].toInt()
                uid = info.copyOfRange(2, 10)
                var at = 10
                fun next() = if (at < info.size) info[at++].toInt() and 0xFF else 0
                if (flags and 0x01 != 0) dsfid = next()
                if (flags and 0x02 != 0) afi = next()
                if (flags and 0x04 != 0 && at + 1 < info.size) {
                    declared = next() + 1
                    blockSize = (next() and 0x1F) + 1
                }
                if (flags and 0x08 != 0) icReference = next()
            }

            val wanted = declared ?: MAX_BLOCKS
            for (block in 0 until minOf(wanted, MAX_BLOCKS)) {
                progress("Reading block ${block + 1}${declared?.let { "/$it" } ?: ""}…")
                val answer = send(byteArrayOf(0x02, 0x20, block.toByte()))
                val data = answer?.takeIf { it.size > 1 && it[0] == 0x00.toByte() }?.copyOfRange(1, answer.size)
                if (data != null) {
                    if (blocks.isEmpty()) blockSize = data.size
                    if (data.size == blockSize) blocks[block] = data
                }
                if (declared == null && block !in blocks) {
                    // Without a reported size only "no such block" marks the end; anything else is a failed read.
                    reachedEnd = answer != null && answer.size > 1 && answer[0].toInt() and 0x01 != 0 &&
                        answer[1].toInt() and 0xFF in NO_SUCH_BLOCK
                    break
                }
            }
            if (blocks.size == MAX_BLOCKS) reachedEnd = true

            // Lock status of each block, where the tag offers it.
            var first = 0
            while (first < blocks.size) {
                val count = minOf(32, blocks.size - first)
                val answer = send(byteArrayOf(0x02, 0x2C, first.toByte(), (count - 1).toByte()))
                if (answer == null || answer.size < count + 1 || answer[0] != 0x00.toByte()) break
                for (i in 0 until count) locks[first + i] = answer[i + 1].toInt() and 0xFF
                first += count
            }
        } catch (_: CardGone) {
            gone = true
        }
        return Iso15693DumpResult(uid, dsfid, afi, icReference, blockSize, blocks, declared, locks, gone, reachedEnd)
    }
}
