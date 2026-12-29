package dev.proxmark.pocket.nfc

import dev.proxmark.pocket.tools.DumpInspector
import dev.proxmark.pocket.tools.MifareAccess
import java.util.Locale

private const val BLOCK = 16
private const val KEY = 6

private fun hexOf(key: ByteArray) = PhoneNfcProtocol.bytesToCompactHex(key)

/** How many keys are tried between two progress messages, so that a long search is seen to move. */
private const val PROGRESS_EVERY = 32

/** Key B can be read back (and so cannot be used to authenticate) under these trailer conditions. */
private fun keyBReadable(trailer: ByteArray) =
    MifareAccess.hasValidComplement(trailer) && MifareAccess.condition(trailer, 3) in setOf(0b000, 0b001, 0b010)

/** What to write, decided before the card is touched. */
data class ClassicWritePlan(
    val dump: ByteArray,
    /** Offsets in [dump] that were never read; a block containing one is not written. */
    val unknown: Set<Int> = emptySet(),
    val writeBlock0: Boolean,
    val writeTrailers: Boolean,
    /** Also write trailers that lock the keys or access bits for good. */
    val allowIrreversible: Boolean = false,
    /** A block 0 with another UID length would make the card unselectable. */
    val targetUidLength: Int,
    /** Tried after the dump's own keys. */
    val keys: List<ByteArray>
)

data class BlockIssue(val block: Int, val reason: String)

data class ClassicWriteReport(
    val written: List<Int>,
    val failed: List<BlockIssue>,
    val skipped: List<BlockIssue>,
    /** What happened to the manufacturer block. */
    val block0: String,
    val cardGone: Boolean = false,
    /** Set when nothing was attempted. */
    val refusal: String? = null,
    /** The UID was asked for and is not on the card. */
    val uidMissed: Boolean = false,
    /** Sectors whose keys were asked for and are not on the card. */
    val keysMissed: Int = 0
) {
    val ok: Boolean
        get() = refusal == null && !cardGone && failed.isEmpty() && written.isNotEmpty() &&
            !uidMissed && keysMissed == 0
}

/** Writes a dump with a phone without doing anything the card cannot recover from. */
object ClassicWriter {

    fun sizeProblem(cardSize: Int, dumpSize: Int): String? = when {
        // A 1K EV1 dump carries two signature sectors that a 1K card does not have.
        cardSize == dumpSize || (cardSize == 1024 && dumpSize == 1152) -> null
        else -> "The card holds $cardSize bytes and the dump $dumpSize. Use a card of the dump's size."
    }

    /** Why the dump's block 0 must not be written to a card with a UID of [targetUidLength] bytes. */
    fun block0Problem(dump: ByteArray, unknown: Set<Int>, targetUidLength: Int): String? {
        if (dump.size < BLOCK || (0 until BLOCK).any { it in unknown }) return "the dump does not hold all of block 0"
        // Zeros pass the check byte, but they are what an unread block holds.
        if ((0 until BLOCK).all { dump[it] == 0.toByte() }) return "block 0 of the dump is empty"
        val identity = DumpInspector.mifareIdentity(dump.copyOf(BLOCK))
            ?: return "block 0 of the dump is not a valid manufacturer block (check byte or UID size bits are wrong)"
        return when {
            identity.uid.size != targetUidLength ->
                "the dump has a ${identity.uid.size}-byte UID and this card a $targetUidLength-byte UID"
            identity.sak and 0x04 != 0 -> "its SAK marks the UID as incomplete, which would make the card unselectable"
            identity.uid.size == 4 && identity.uid[0] == 0x88.toByte() -> "a 4-byte UID cannot start with 88"
            else -> null
        }
    }

    /** Why [trailer] must not be written, or null. */
    fun trailerProblem(trailer: ByteArray, allowIrreversible: Boolean): String? = when {
        !MifareAccess.hasValidComplement(trailer) -> "invalid access bits would brick the sector"
        !allowIrreversible && MifareAccess.freezesKeys(trailer) -> "it would lock the keys for good"
        !allowIrreversible && MifareAccess.freezesAccessBits(trailer) -> "it would lock the access bits for good"
        else -> null
    }

    fun write(card: ClassicCard, plan: ClassicWritePlan, progress: (String) -> Unit = {}): ClassicWriteReport {
        sizeProblem(card.size, plan.dump.size)?.let {
            return ClassicWriteReport(emptyList(), emptyList(), emptyList(), "not written", refusal = it)
        }
        val written = ArrayList<Int>()
        val failed = ArrayList<BlockIssue>()
        val skipped = ArrayList<BlockIssue>()
        var block0 = if (plan.writeBlock0) "not reached" else "not requested"
        val discovered = LinkedHashMap<String, ByteArray>()
        var gone = false

        // Sector 0 goes last: once the UID changes the phone can no longer authenticate this tag.
        val order = (1 until card.sectorCount) + 0
        try {
            for ((position, sector) in order.withIndex()) {
                val first = card.firstBlock(sector)
                val trailer = first + card.blocksIn(sector) - 1
                if ((trailer + 1) * BLOCK > plan.dump.size) continue
                progress("Writing sector ${position + 1}/${order.size}…")

                fun bytesOf(block: Int) = plan.dump.copyOfRange(block * BLOCK, (block + 1) * BLOCK)
                fun unread(block: Int) = (block * BLOCK until (block + 1) * BLOCK).any { it in plan.unknown }
                // No working card has access bytes of 00 00 00: the file was saved without this trailer, and its
                // empty blocks are most likely ones that were never read.
                val noTrailer = (trailer * BLOCK + 6 until trailer * BLOCK + 9)
                    .all { plan.dump[it] == 0.toByte() && it !in plan.unknown }

                val targets = ArrayList<Int>()
                for (block in first until trailer) {
                    if (block == 0) continue
                    when {
                        unread(block) -> skipped += BlockIssue(block, "never read from the source")
                        noTrailer && bytesOf(block).all { it == 0.toByte() } ->
                            skipped += BlockIssue(block, "empty, and the dump has no trailer for its sector")
                        else -> targets += block
                    }
                }
                if (sector == 0 && plan.writeBlock0) {
                    val problem = block0Problem(plan.dump, plan.unknown, plan.targetUidLength)
                    if (problem == null) {
                        targets += 0
                    } else {
                        skipped += BlockIssue(0, problem)
                        block0 = "skipped: $problem"
                    }
                }
                if (plan.writeTrailers) {
                    val problem = if (unread(trailer)) "its keys or access bits were never read"
                    else trailerProblem(bytesOf(trailer), plan.allowIrreversible)
                    if (problem == null) targets += trailer else skipped += BlockIssue(trailer, problem)
                }
                if (targets.isEmpty()) continue

                val dumpKeys = listOf(0, 10).mapNotNull { offset ->
                    val start = trailer * BLOCK + offset
                    if ((start until start + KEY).any { it in plan.unknown }) null
                    else plan.dump.copyOfRange(start, start + KEY)
                }
                val candidates = (dumpKeys + discovered.values + plan.keys).distinctBy(::hexOf)
                val session = SectorSession(card, sector, candidates) { tried ->
                    progress("Writing sector ${position + 1}/${order.size} · trying key $tried of ${candidates.size}…")
                }
                if (!session.open()) {
                    targets.forEach { failed += BlockIssue(it, "no known key opens sector $sector") }
                    if (0 in targets) block0 = "failed: no known key opens sector 0"
                    continue
                }
                for (block in targets) {
                    val data = bytesOf(block)
                    if (!session.write(block, data)) {
                        val renewed = block == trailer && 0 in written
                        failed += BlockIssue(
                            block,
                            if (renewed) "the card refused the write; write again now that it has its new UID"
                            else "the card refused the write"
                        )
                        if (block == 0) block0 = "failed: this card's block 0 is not writable (it is not a Gen2/CUID card)"
                        continue
                    }
                    written += block
                    // Said before the read-back, which the card may not stay for.
                    if (block == 0) block0 = "written, but not checked"
                    if (block == 0 || block == trailer) {
                        // Some cards acknowledge a write and keep the old contents.
                        val back = card.read(block)
                        if (back == null) card.reselect()
                        val compared = if (block == 0) 0 until BLOCK else 6 until 10
                        val kept = back != null && compared.any { back[it] != data[it] }
                        if (block == 0) block0 = if (kept) "failed: the card reads back different bytes" else "written"
                        if (kept) {
                            written.remove(block)
                            val old = if (block == 0) "block 0" else "access bits"
                            failed += BlockIssue(block, "the card acknowledged but kept its old $old")
                        }
                        if (back == null && block != targets.last()) session.open()
                    }
                }
                session.found().forEach { discovered.putIfAbsent(hexOf(it), it) }
            }
            for (block in card.firstBlock(card.sectorCount - 1) + card.blocksIn(card.sectorCount - 1) until plan.dump.size / BLOCK) {
                skipped += BlockIssue(block, "this card has no such block")
            }
        } catch (_: CardGone) {
            gone = true
        }
        val keysMissed = if (!plan.writeTrailers) 0 else (0 until card.sectorCount).count { sector ->
            val trailer = card.firstBlock(sector) + card.blocksIn(sector) - 1
            (trailer + 1) * BLOCK <= plan.dump.size && trailer !in written
        }
        return ClassicWriteReport(
            written.sorted(), failed, skipped, block0, gone,
            uidMissed = plan.writeBlock0 && 0 !in written, keysMissed = keysMissed
        )
    }

    /** The authenticated state of one sector, falling back to the other key type when a write needs it. */
    private class SectorSession(
        private val card: ClassicCard,
        private val sector: Int,
        private val candidates: List<ByteArray>,
        private val searching: (Int) -> Unit = {}
    ) {
        private val keys = arrayOfNulls<ByteArray>(2)
        /** Key types for which no candidate worked, so that the next refused block does not try them all again. */
        private val noKey = BooleanArray(2)
        private var side = 0

        fun found(): List<ByteArray> = keys.filterNotNull()

        fun open(): Boolean {
            keys[side]?.let { if (card.authenticate(sector, it, side == 1)) return true }
            for ((index, key) in candidates.withIndex()) {
                if (index > 0 && index % PROGRESS_EVERY == 0) searching(index)
                // Key A first: under the transport configuration Key B authenticates but may not write.
                for (candidateSide in 0..1) {
                    if (card.authenticate(sector, key, candidateSide == 1)) {
                        keys[candidateSide] = key
                        side = candidateSide
                        return true
                    }
                }
            }
            return false
        }

        private fun authenticate(which: Int): Boolean {
            keys[which]?.let { return card.authenticate(sector, it, which == 1) }
            if (noKey[which]) return false
            val key = candidates.withIndex().firstOrNull { (index, key) ->
                if (index > 0 && index % PROGRESS_EVERY == 0) searching(index)
                card.authenticate(sector, key, which == 1)
            }?.value
            keys[which] = key
            noKey[which] = key == null
            return key != null
        }

        fun write(block: Int, data: ByteArray): Boolean {
            if (card.write(block, data)) return true
            card.reselect()
            val other = 1 - side
            if (authenticate(other)) {
                if (card.write(block, data)) {
                    side = other
                    return true
                }
                card.reselect()
            }
            authenticate(side)
            return false
        }
    }
}

/** A phone read of a whole card. Every byte that was not read is listed in [unknown]. */
class ClassicDumpResult(
    val bytes: ByteArray,
    val unknown: Set<Int>,
    val keysA: List<ByteArray?>,
    val keysB: List<ByteArray?>,
    /** Sectors whose data and access bits were all read. */
    val completed: BooleanArray,
    val discovered: Set<String>,
    /** The sector at which the card left the field, or null. */
    val goneAt: Int?,
    val log: List<String>
) {
    val sectorsRead: Int get() = completed.count { it }
    val keysMissing: Int get() = keysA.count { it == null } + keysB.count { it == null }
    val anythingRead: Boolean get() = unknown.size < bytes.size

    /** The client's `*-key.bin` layout: every Key A, then every Key B, `FF` for keys not recovered. */
    fun keyFile(): ByteArray {
        val sectors = keysA.size
        val out = ByteArray(sectors * KEY * 2) { 0xFF.toByte() }
        for (sector in 0 until sectors) {
            keysA[sector]?.copyInto(out, sector * KEY)
            keysB[sector]?.copyInto(out, sectors * KEY + sector * KEY)
        }
        return out
    }

    fun resumeState(uidCompact: String) = PartialMfcDumpState(
        uidCompact = uidCompact,
        sectorCount = keysA.size,
        dumpBytes = bytes,
        keyBin = keyFile(),
        foundKeyAHex = keysA.map { it?.let(::hexOf) },
        foundKeyBHex = keysB.map { it?.let(::hexOf) },
        completedSectors = completed,
        discoveredKeys = discovered,
        unknown = unknown
    )
}

object ClassicDumper {

    fun dump(
        card: ClassicCard,
        dictionary: List<ByteArray>,
        exhaustiveKeyB: Boolean,
        resume: PartialMfcDumpState? = null,
        progress: (String) -> Unit = {}
    ): ClassicDumpResult {
        val sectors = card.sectorCount
        val bytes = resume?.dumpBytes?.copyOf() ?: ByteArray(card.size)
        val known = BooleanArray(card.size)
        val keysA = MutableList(sectors) { resume?.foundKeyAHex?.getOrNull(it)?.let(PhoneNfcProtocol::hexToBytes) }
        val keysB = MutableList(sectors) { resume?.foundKeyBHex?.getOrNull(it)?.let(PhoneNfcProtocol::hexToBytes) }
        val completed = resume?.completedSectors?.copyOf() ?: BooleanArray(sectors)
        val discovered = LinkedHashSet<String>().apply { resume?.discoveredKeys?.let(::addAll) }
        val log = ArrayList<String>()
        var goneAt: Int? = null

        if (resume != null) {
            for (sector in 0 until sectors) {
                val start = card.firstBlock(sector) * BLOCK
                val end = start + card.blocksIn(sector) * BLOCK
                for (offset in start until end) {
                    known[offset] = offset !in resume.unknown && (resume.unknown.isNotEmpty() || completed[sector])
                }
            }
        }

        fun line(sector: Int, note: String = "") = "  Sec %02d: KeyA=%-12s KeyB=%-12s%s".format(
            Locale.US,
            sector,
            keysA[sector]?.let(::hexOf) ?: "------------",
            keysB[sector]?.let(::hexOf) ?: "------------",
            note
        )

        var sector = 0
        try {
            while (sector < sectors) {
                // A sector whose data is in is opened again only to look for a key it still lacks.
                if (completed[sector] && !(exhaustiveKeyB && (keysA[sector] == null || keysB[sector] == null))) {
                    log += line(sector, " (resumed)")
                    sector++
                    continue
                }
                val status = "Sector ${sector + 1}/$sectors · Found ${discovered.size} key(s)"
                progress("$status…")
                readSector(card, sector, dictionary, exhaustiveKeyB, bytes, known, keysA, keysB, discovered) { tried, of ->
                    progress("$status · trying key $tried of $of…")
                }
                val first = card.firstBlock(sector)
                val trailer = first + card.blocksIn(sector) - 1
                completed[sector] = (first * BLOCK until trailer * BLOCK).all { known[it] } &&
                    (trailer * BLOCK + 6 until trailer * BLOCK + 10).all { known[it] }
                log += line(sector)
                sector++
            }
        } catch (_: CardGone) {
            goneAt = sector
        }
        val unknown = known.indices.filterNot { known[it] }.toSet()
        for (offset in unknown) bytes[offset] = 0
        return ClassicDumpResult(bytes, unknown, keysA, keysB, completed, discovered, goneAt, log)
    }

    private fun readSector(
        card: ClassicCard,
        sector: Int,
        dictionary: List<ByteArray>,
        exhaustiveKeyB: Boolean,
        bytes: ByteArray,
        known: BooleanArray,
        keysA: MutableList<ByteArray?>,
        keysB: MutableList<ByteArray?>,
        discovered: LinkedHashSet<String>,
        searching: (Int, Int) -> Unit
    ) {
        val first = card.firstBlock(sector)
        val trailer = first + card.blocksIn(sector) - 1
        val trailerAt = trailer * BLOCK
        val candidates = (discovered.mapNotNull(PhoneNfcProtocol::hexToBytes) + dictionary).distinctBy(::hexOf)
        var trailerRead: ByteArray? = null
        var trailerReadWithA = false

        fun remember(key: ByteArray, keyB: Boolean) {
            (if (keyB) keysB else keysA)[sector] = key
            discovered += hexOf(key)
        }

        fun keepKeys() {
            keysA[sector]?.let { key ->
                key.copyInto(bytes, trailerAt)
                known.fill(true, trailerAt, trailerAt + KEY)
            }
            keysB[sector]?.let { key ->
                key.copyInto(bytes, trailerAt + 10)
                known.fill(true, trailerAt + 10, trailerAt + BLOCK)
            }
        }

        fun blockDone(block: Int) = if (block == trailer) {
            (trailerAt + 6 until trailerAt + 10).all { known[it] }
        } else {
            (block * BLOCK until (block + 1) * BLOCK).all { known[it] }
        }

        fun readBlocks(keyB: Boolean) {
            val key = (if (keyB) keysB else keysA)[sector] ?: return
            if (!card.authenticate(sector, key, keyB)) return
            for (block in first..trailer) {
                if (blockDone(block)) continue
                val data = card.read(block)?.takeIf { it.size == BLOCK }
                if (data == null) {
                    card.reselect()
                    if (!card.authenticate(sector, key, keyB)) return
                    continue
                }
                if (block != trailer) {
                    data.copyInto(bytes, block * BLOCK)
                    known.fill(true, block * BLOCK, (block + 1) * BLOCK)
                    continue
                }
                trailerRead = data.copyOf()
                trailerReadWithA = !keyB
                data.copyInto(bytes, trailerAt + 6, 6, 10)
                known.fill(true, trailerAt + 6, trailerAt + 10)
            }
        }

        try {
            if (keysA[sector] == null && keysB[sector] == null) {
                search@ for ((index, candidate) in candidates.withIndex()) {
                    if (index > 0 && index % PROGRESS_EVERY == 0) searching(index, candidates.size)
                    for (keyB in listOf(false, true)) {
                        if (card.authenticate(sector, candidate, keyB)) {
                            remember(candidate, keyB)
                            break@search
                        }
                    }
                }
            }
            val startedWithB = keysA[sector] == null
            if (keysA[sector] == null && keysB[sector] == null) return
            readBlocks(startedWithB)

            // The other key: read it from the trailer where the access bits allow, otherwise search.
            val missingB = keysB[sector] == null
            val present = (if (missingB) keysA else keysB)[sector]
            if (present != null && (missingB || keysA[sector] == null)) {
                val data = trailerRead
                if (missingB && data != null && trailerReadWithA && keyBReadable(data)) {
                    remember(data.copyOfRange(10, BLOCK), true)
                } else {
                    val fast = PhoneNfcProtocol.fastKeyBCandidates(
                        present, if (missingB) data?.copyOfRange(10, BLOCK) else null, discovered
                    )
                    // The short list only serves to complete the key file. A missing Key A, or a key that data
                    // blocks are still waiting for, is looked for in the whole dictionary.
                    val needed = !missingB || (first until trailer).any { !blockDone(it) }
                    val search = if (exhaustiveKeyB || needed) (fast + candidates).distinctBy(::hexOf) else fast
                    for ((index, key) in search.withIndex()) {
                        if (index > 0 && index % PROGRESS_EVERY == 0) searching(index, search.size)
                        if (card.authenticate(sector, key, missingB)) {
                            remember(key, missingB)
                            break
                        }
                    }
                }
            }

            // Access bits may let only the other key read some blocks.
            if ((first..trailer).any { !blockDone(it) }) {
                card.reselect()
                readBlocks(!startedWithB)
            }
        } finally {
            keepKeys()
        }
    }
}
