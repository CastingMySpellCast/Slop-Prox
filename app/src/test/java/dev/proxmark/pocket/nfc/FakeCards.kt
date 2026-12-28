package dev.proxmark.pocket.nfc

/**
 * A MIFARE Classic card as a phone sees it: access conditions are enforced, a refused command ends the
 * session until the card is selected again, and changing the UID ends what the phone can authenticate.
 */
class FakeClassicCard(
    override val sectorCount: Int = 16,
    private val magic: Boolean = false,
    image: ByteArray? = null
) : ClassicCard {
    val memory: ByteArray = image?.copyOf() ?: blank(sectorCount)
    override val size: Int get() = memory.size

    /** Card commands left before the card "leaves"; negative means it stays. */
    var leaveAfter = -1
    /** Acknowledges a block 0 write and keeps what it had. */
    var keepsBlock0 = false
    val writes = ArrayList<Int>()
    var authentications = 0
        private set
    private var session: Pair<Int, Boolean>? = null
    private var halted = false
    private var uidChanged = false

    override fun blocksIn(sector: Int) = if (sector < 32) 4 else 16
    override fun firstBlock(sector: Int) = if (sector < 32) sector * 4 else 128 + (sector - 32) * 16
    private fun trailerOf(sector: Int) = firstBlock(sector) + blocksIn(sector) - 1

    private fun step() {
        if (leaveAfter == 0) throw CardGone()
        if (leaveAfter > 0) leaveAfter--
    }

    private fun condition(sector: Int, group: Int): Int {
        val at = trailerOf(sector) * 16
        val c1 = (memory[at + 7].toInt() ushr 4) and 0x0F
        val c2 = memory[at + 8].toInt() and 0x0F
        val c3 = (memory[at + 8].toInt() ushr 4) and 0x0F
        return (((c1 ushr group) and 1) shl 2) or (((c2 ushr group) and 1) shl 1) or ((c3 ushr group) and 1)
    }

    private fun keyBReadable(sector: Int) = condition(sector, 3) in setOf(0b000, 0b001, 0b010)

    override fun authenticate(sector: Int, key: ByteArray, keyB: Boolean): Boolean {
        step()
        authentications++
        halted = false
        session = null
        if (uidChanged) return false
        val at = trailerOf(sector) * 16 + if (keyB) 10 else 0
        if (!memory.copyOfRange(at, at + 6).contentEquals(key)) return false
        session = sector to keyB
        return true
    }

    /** The key type that may act on [block], or null when the session cannot act on it at all. */
    private fun keyFor(block: Int): Boolean? {
        val (sector, keyB) = session ?: return null
        if (halted || block !in firstBlock(sector)..trailerOf(sector)) return null
        // A readable Key B is data: the card refuses every access made with it.
        if (keyB && keyBReadable(sector)) return null
        return keyB
    }

    private fun group(sector: Int, block: Int): Int {
        val index = block - firstBlock(sector)
        return if (blocksIn(sector) == 4) index else index / 5
    }

    private fun refuse(): Nothing? {
        halted = true
        session = null
        return null
    }

    override fun read(block: Int): ByteArray? {
        step()
        val keyB = keyFor(block) ?: return refuse()
        val sector = session!!.first
        if (block == trailerOf(sector)) {
            val out = memory.copyOfRange(block * 16, block * 16 + 16)
            out.fill(0, 0, 6)
            if (keyB || !keyBReadable(sector)) out.fill(0, 10, 16)
            return out
        }
        val allowed = when (condition(sector, group(sector, block))) {
            0b111 -> false
            0b011, 0b101 -> keyB
            else -> true
        }
        return if (allowed) memory.copyOfRange(block * 16, block * 16 + 16) else refuse()
    }

    override fun write(block: Int, data: ByteArray): Boolean {
        step()
        val keyB = keyFor(block) ?: return refuse() != null
        val sector = session!!.first
        if (block == trailerOf(sector)) {
            val trailer = condition(sector, 3)
            val keysWritable = if (keyB) trailer in setOf(0b100, 0b011) else trailer in setOf(0b000, 0b001)
            val accessWritable = if (keyB) trailer in setOf(0b011, 0b101) else trailer == 0b001
            if (!keysWritable && !accessWritable) return refuse() != null
            if (keysWritable) {
                data.copyInto(memory, block * 16, 0, 6)
                data.copyInto(memory, block * 16 + 10, 10, 16)
            }
            if (accessWritable) data.copyInto(memory, block * 16 + 6, 6, 10)
            writes += block
            return true
        }
        val allowed = when (condition(sector, group(sector, block))) {
            0b000 -> true
            0b100, 0b110, 0b011 -> keyB
            else -> false
        }
        if (!allowed || (block == 0 && !magic)) return refuse() != null
        if (block == 0 && keepsBlock0) return writes.add(block)
        if (block == 0 && !data.copyOf(4).contentEquals(memory.copyOf(4))) uidChanged = true
        data.copyInto(memory, block * 16)
        writes += block
        return true
    }

    override fun reselect() {
        step()
        halted = false
        session = null
    }

    fun setTrailer(sector: Int, keyA: String, access: String, keyB: String) {
        val trailer = hex(keyA + access + keyB)
        require(trailer.size == 16)
        trailer.copyInto(memory, trailerOf(sector) * 16)
    }

    fun setBlock(block: Int, data: ByteArray) = data.copyInto(memory, block * 16)

    fun block(block: Int): ByteArray = memory.copyOfRange(block * 16, block * 16 + 16)

    companion object {
        const val TRANSPORT = "FF078069"

        fun hex(text: String): ByteArray = PhoneNfcProtocol.hexToBytes(text)!!

        /** A factory-fresh card: `FF` keys, transport access bits, zero data, UID DEADBEEF. */
        fun blank(sectors: Int): ByteArray {
            val blocks = if (sectors <= 32) sectors * 4 else 128 + (sectors - 32) * 16
            val out = ByteArray(blocks * 16)
            hex("DEADBEEF220804006263646566676869").copyInto(out)
            for (sector in 0 until sectors) {
                val trailer = if (sector < 32) sector * 4 + 3 else 128 + (sector - 32) * 16 + 15
                hex("FFFFFFFFFFFF" + TRANSPORT + "FFFFFFFFFFFF").copyInto(out, trailer * 16)
            }
            return out
        }
    }
}

/** An NTAG / Ultralight tag: raw commands, password protection, and READ rolling over at AUTH0. */
class FakeType2Card(
    private val pageCount: Int = 45,
    private val version: String? = "0004040201000F03",
    private val ultralightC: Boolean = false
) : RawCard {
    val memory = ByteArray(pageCount * 4).also { memory ->
        // UID 04 11 22 33 44 55 66 with its check bytes.
        PhoneNfcProtocol.hexToBytes("041122BF3344556644480000")!!.copyInto(memory)
    }
    var password = PhoneNfcProtocol.hexToBytes("FFFFFFFF")!!
    var pack = byteArrayOf(0x00, 0x00)
    /** First protected page; [pageCount] or more turns protection off. */
    var auth0 = 0xFF
    var protectReads = false
    val lockedPages = HashSet<Int>()
    val writes = ArrayList<Int>()
    var failedPasswords = 0
    var leaveAfter = -1
    private var authenticated = false
    private var idle = false

    private fun nak(): ByteArray? {
        idle = true
        authenticated = false
        return null
    }

    override fun transceive(command: ByteArray): ByteArray? {
        if (leaveAfter == 0) return null
        if (leaveAfter > 0) leaveAfter--
        if (idle) return null
        val argument = command.getOrNull(1)?.toInt()?.and(0xFF) ?: 0
        return when (command[0].toInt() and 0xFF) {
            0x60 -> version?.let { PhoneNfcProtocol.hexToBytes(it) } ?: nak()
            0x1A -> if (ultralightC) byteArrayOf(0xAF.toByte(), 1, 2, 3, 4, 5, 6, 7, 8) else nak()
            0x1B -> if (command.copyOfRange(1, 5).contentEquals(password)) {
                authenticated = true
                pack.copyOf()
            } else {
                failedPasswords++
                nak()
            }
            0x30 -> read(argument)
            0x39 -> byteArrayOf(5, 0, 0)
            0x3C -> ByteArray(32) { 0x5A }
            0x3E -> byteArrayOf(0xBD.toByte())
            0xA2 -> {
                val closed = !authenticated && argument >= auth0
                if (argument >= pageCount || argument < 2 || argument in lockedPages || closed) {
                    nak()
                } else {
                    command.copyInto(memory, argument * 4, 2, 6)
                    writes += argument
                    byteArrayOf(0x0A)
                }
            }
            else -> nak()
        }
    }

    private fun read(first: Int): ByteArray? {
        val limit = if (protectReads && !authenticated) minOf(auth0, pageCount) else pageCount
        if (first >= limit) return nak()
        val out = ByteArray(16)
        for (i in 0 until 4) {
            val page = (first + i).let { if (it < limit) it else it - limit }
            memory.copyInto(out, i * 4, page * 4, page * 4 + 4)
            // PWD and PACK read back as zeros.
            if (page >= pageCount - 2 && pageCount in setOf(20, 41, 45, 135, 231)) out.fill(0, i * 4, i * 4 + 4)
        }
        return out
    }

    override fun reselect() {
        if (leaveAfter == 0) throw CardGone()
        idle = false
        authenticated = false
    }

    fun page(page: Int): ByteArray = memory.copyOfRange(page * 4, page * 4 + 4)
}

/** An ISO 15693 tag with a fixed number of 4-byte blocks. */
class FakeVicinityTag(
    private val blockCount: Int = 28,
    private val reportsSize: Boolean = true
) : RawCard {
    /** Wire order: the last byte is E0. */
    val uid = PhoneNfcProtocol.hexToBytes("88776655443304E0")!!
    val refused = HashSet<Int>()
    /** The READ error the [refused] blocks get; blocks past the end always get 10. */
    var refusal = 0x10
    /** Blocks whose READ gets no answer at all. */
    val unanswered = HashSet<Int>()
    var leaveAfter = -1

    override fun transceive(command: ByteArray): ByteArray? {
        if (leaveAfter == 0) return null
        if (leaveAfter > 0) leaveAfter--
        return when (command[1].toInt() and 0xFF) {
            0x2B -> byteArrayOf(0, if (reportsSize) 0x0F else 0x0B) + uid + byteArrayOf(0x07, 0x09) +
                (if (reportsSize) byteArrayOf((blockCount - 1).toByte(), 3) else ByteArray(0)) + byteArrayOf(0x01)
            0x20 -> {
                val block = command[2].toInt() and 0xFF
                when {
                    block >= blockCount -> byteArrayOf(1, 0x10)
                    block in refused -> byteArrayOf(1, refusal.toByte())
                    block in unanswered -> null
                    else -> byteArrayOf(0, block.toByte(), 1, 2, 3)
                }
            }
            0x2C -> {
                val count = (command[3].toInt() and 0xFF) + 1
                byteArrayOf(0) + ByteArray(count) { if (it == 1) 1 else 0 }
            }
            else -> byteArrayOf(1, 1)
        }
    }

    override fun reselect() {
        if (leaveAfter == 0) throw CardGone()
    }
}
