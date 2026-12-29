package dev.proxmark.pocket.nfc

import dev.proxmark.pocket.tools.MfuLayout

private const val PAGE = 4

/**
 * The answer to [command] when [accept] takes it. A refused command leaves the tag idle, so it is
 * selected again (and [authenticate] repeated), which also tells a refusal from a tag that left.
 */
private fun RawCard.ask(command: ByteArray, authenticate: ByteArray?, accept: (ByteArray) -> Boolean): ByteArray? {
    val answer = transceive(command)
    if (answer != null && accept(answer)) return answer
    reselect()
    val page = transceive(byteArrayOf(0x30, 0x00))
    if (page == null || page.size < 16) {
        reselect()
        // A lone byte is a refusal, so the tag is there. Silence can also mean that page 0 is protected.
        if (page == null && transceive(byteArrayOf(0x60)) == null) throw CardGone()
    }
    if (authenticate != null) transceive(authenticate)
    return null
}

/** The answer when it has at least [length] bytes; a lone NAK byte is shorter than any of them. */
private fun RawCard.askFor(command: ByteArray, length: Int, authenticate: ByteArray? = null): ByteArray? =
    ask(command, authenticate) { it.size >= length }

/** A write is answered by the ACK nibble, which some phones keep to themselves. */
private fun RawCard.askToWrite(command: ByteArray, authenticate: ByteArray?): Boolean =
    ask(command, authenticate) { it.isEmpty() || (it[0].toInt() and 0x0F) == 0x0A } != null

/** Which Type 2 part is on the antenna. [layout] is null when it could not be told. */
data class Type2Identity(val name: String, val layout: MfuLayout?, val version: ByteArray?)

data class Type2WritePlan(
    /** Pages only, without the client's 56-byte header. */
    val dump: ByteArray,
    val unknown: Set<Int> = emptySet(),
    val password: ByteArray? = null,
    /** Also write CFG0, CFG1, PWD and PACK where that cannot lock the tag. */
    val includeConfigPages: Boolean = false,
    /** The source's `GET_VERSION` reply, from the dump's header, where it has one. */
    val version: ByteArray? = null
)

data class PageIssue(val page: Int, val reason: String)

data class Type2WriteReport(
    val target: String,
    val written: List<Int>,
    val failed: List<PageIssue>,
    val skipped: List<PageIssue>,
    val notes: List<String>,
    val cardGone: Boolean = false,
    /** Set when nothing was attempted. */
    val refusal: String? = null,
    /** User pages the dump holds that this tag was not given, because its user area ends before them. */
    val leftOut: List<Int> = emptyList(),
    /** The tag's kind could not be told, so it was only trusted with pages 4..15. It may hold more. */
    val unidentified: Boolean = false,
    val passwordRejected: Boolean = false
) {
    val ok: Boolean
        get() = refusal == null && !cardGone && failed.isEmpty() && leftOut.isEmpty() && written.isNotEmpty()
}

/** What a phone read from a Type 2 tag: the leading pages it could read, plus the client's header. */
class Type2DumpResult(
    val identity: Type2Identity,
    val pages: ByteArray,
    /** The client's 56-byte `mfu_dump_t` header. */
    val header: ByteArray,
    val complete: Boolean,
    val notes: List<String>,
    val cardGone: Boolean,
    val passwordRejected: Boolean = false
) {
    /** `.bin` as `hf mfu dump` writes it. */
    fun file(): ByteArray = header.copyOf().also { it[11] = (pages.size / PAGE - 1).toByte() } + pages
}

object Type2Ops {

    fun identify(card: RawCard): Type2Identity {
        // Asked twice: after one lost reply a newer part would pass for an older one with more user pages.
        fun getVersion() = card.askFor(byteArrayOf(0x60), 8)
        (getVersion() ?: getVersion())?.let { version ->
            val info = PhoneNfcProtocol.parseGetVersion(version)
            if (info != null) return Type2Identity(info.chipName, MfuLayout.forPageCount(info.totalPages), version.copyOf(8))
        }
        // Older parts have no GET_VERSION; probe them in the order the client does.
        val challenge = card.askFor(byteArrayOf(0x1A, 0x00), 9)
        if (challenge != null && challenge[0] == 0xAF.toByte()) {
            card.reselect()
            return layoutOf(48)
        }
        fun readable(page: Int) = card.askFor(byteArrayOf(0x30, page.toByte()), 16) != null
        return when {
            !readable(0x26) -> layoutOf(16)
            // NTAG203 has this page. A part that stops before it has 41 pages, with less room for the user.
            !readable(0x29) -> layoutOf(41)
            !readable(0x2C) -> layoutOf(42)
            readable(0x30) -> layoutOf(45)
            else -> Type2Identity("Unidentified Type 2 tag", null, null)
        }
    }

    private fun layoutOf(pages: Int): Type2Identity {
        val layout = MfuLayout.forPageCount(pages)
        // The card page knows these by their full name.
        val name = layout?.name?.let { if (it.startsWith("Ultralight")) "MIFARE $it" else it }
        return Type2Identity(name ?: "Type 2 tag", layout, null)
    }

    /** Sends PWD_AUTH; returns the PACK, or null when the tag rejected the password. */
    private fun login(card: RawCard, password: ByteArray): ByteArray? =
        card.askFor(byteArrayOf(0x1B) + password, 2)

    fun write(card: RawCard, plan: Type2WritePlan, progress: (String) -> Unit = {}): Type2WriteReport {
        fun refuse(target: String, why: String) =
            Type2WriteReport(target, emptyList(), emptyList(), emptyList(), emptyList(), refusal = why)

        val dumpPages = plan.dump.size / PAGE
        if (plan.dump.size % PAGE != 0 || dumpPages < 5) return refuse("", "The file is not an Ultralight / NTAG dump.")
        val written = ArrayList<Int>()
        val failed = ArrayList<PageIssue>()
        val skipped = ArrayList<PageIssue>()
        val notes = ArrayList<String>()
        var leftOut = emptyList<Int>()
        var unidentified = false
        var target = "Type 2 tag"
        var gone = false
        try {
            val identity = identify(card)
            target = identity.name
            val auth = plan.password?.let { byteArrayOf(0x1B) + it }
            if (plan.password != null && login(card, plan.password) == null) {
                return refuse(
                    target,
                    "The tag rejected the password, so nothing was written. Wrong attempts can lock a tag for good: " +
                        "check the password before trying again."
                ).copy(passwordRejected = true)
            }
            fun dumpPage(page: Int) = plan.dump.copyOfRange(page * PAGE, (page + 1) * PAGE)
            fun unread(page: Int) = (page * PAGE until (page + 1) * PAGE).any { it in plan.unknown }
            fun writePage(page: Int) = card.askToWrite(byteArrayOf(0xA2.toByte(), page.toByte()) + dumpPage(page), auth)

            val targetUserLast = identity.layout?.userLast ?: 15
            val sourcePages = plan.version?.let(PhoneNfcProtocol::parseGetVersion)?.totalPages
            // A header without a version, as of a part without GET_VERSION.
            val noVersion = plan.version?.all { it == 0.toByte() } == true
            val sourceUserLast = MfuLayout.dumpUserLast(dumpPages, sourcePages, noVersion)
            val range = MfuLayout.copyRange(dumpPages, targetUserLast, sourcePages, noVersion)
            // A length no chip has, in a file that names none, can be this tag's own layout with pages cut off or
            // added. What lies past the user area of a tag at least that long are its lock and configuration pages.
            val ownTail = !noVersion && (sourcePages ?: 0) == 0 && !MfuLayout.isKnownPageCount(dumpPages) &&
                dumpPages <= (identity.layout?.pages ?: 0)
            leftOut = if (ownTail) emptyList() else (range.last + 1..minOf(sourceUserLast, dumpPages - 1)).filterNot(::unread)
            unidentified = identity.layout == null
            if (unidentified) {
                notes += "The tag was not identified, so only pages 4..15 were written."
            } else if (leftOut.isNotEmpty()) {
                notes += "The tag holds user pages up to $targetUserLast; " +
                    "pages ${leftOut.first()}..${leftOut.last()} of the dump were not written."
            }
            // A dump of part of a tag does not hold the rest of its user area. Without a version nothing says how
            // large that was, so a file that stops short of page 39 is measured against the largest such part.
            val absent = dumpPages..minOf(if (noVersion && dumpPages < 40) 39 else sourceUserLast, targetUserLast)
            if (noVersion && dumpPages == 16 && !absent.isEmpty()) {
                // This can as well be a whole Ultralight, so the pages are not counted as skipped.
                notes += "The file holds pages 0..15 only, so pages 16..${absent.last} of this tag were not written."
            } else {
                for (page in absent) skipped += PageIssue(page, "never read from the source")
            }

            for (page in range) {
                if (unread(page)) {
                    skipped += PageIssue(page, "never read from the source")
                    continue
                }
                progress("Writing page $page of ${range.last}…")
                if (writePage(page)) written += page else failed += PageIssue(page, "the tag refused the write (locked or protected)")
            }

            // Page 3 is one-time programmable, so it is only reported.
            val current = card.askFor(byteArrayOf(0x30, 0x03), 16, auth)
            if (current != null && !unread(3) && !current.copyOf(PAGE).contentEquals(dumpPage(3))) {
                notes += "Page 3 (capability container / OTP) differs. It can only be set once and was not written."
            }

            if (plan.includeConfigPages) {
                writeConfig(identity, dumpPages, ::dumpPage, ::unread, ::writePage, written, failed, skipped, notes)
            }
        } catch (_: CardGone) {
            gone = true
        }
        return Type2WriteReport(target, written, failed, skipped, notes, gone, leftOut = leftOut, unidentified = unidentified)
    }

    private fun writeConfig(
        identity: Type2Identity,
        dumpPages: Int,
        dumpPage: (Int) -> ByteArray,
        unread: (Int) -> Boolean,
        writePage: (Int) -> Boolean,
        written: MutableList<Int>,
        failed: MutableList<PageIssue>,
        skipped: MutableList<PageIssue>,
        notes: MutableList<String>
    ) {
        val layout = identity.layout
        val passwordPart = layout != null && layout.role(dumpPages - 1) == "PACK" && identity.name != "NTAG210u"
        if (identity.version == null || layout?.pages != dumpPages || !passwordPart) {
            notes += "Configuration pages were not written: that needs a tag of the same password-capable type as the dump."
            return
        }
        val cfg0 = dumpPages - 4
        val cfg1 = dumpPages - 3
        val pwd = dumpPages - 2
        val pack = dumpPages - 1
        fun put(page: Int): Boolean {
            val ok = writePage(page)
            if (ok) written += page else failed += PageIssue(page, "the tag refused the write (locked or protected)")
            return ok
        }

        // A password reads back as zeros, so a dump made without it holds none.
        val passwordKnown = !unread(pwd) && !unread(pack) && dumpPage(pwd).any { it.toInt() != 0 }
        var passwordSet = false
        if (passwordKnown) {
            passwordSet = put(pwd) && put(pack)
        } else {
            skipped += PageIssue(pwd, "the dump does not hold the password")
            skipped += PageIssue(pack, "the dump does not hold the password")
        }

        if (unread(cfg1)) {
            skipped += PageIssue(cfg1, "never read from the source")
        } else {
            val access = dumpPage(cfg1)[0].toInt() and 0xFF
            when {
                access and 0x40 != 0 -> skipped += PageIssue(cfg1, "it sets CFGLCK, which locks the configuration for good")
                access and 0x07 != 0 -> skipped += PageIssue(cfg1, "it limits password attempts, which can lock the tag for good")
                else -> put(cfg1)
            }
        }

        if (unread(cfg0)) {
            skipped += PageIssue(cfg0, "never read from the source")
        } else if ((dumpPage(cfg0)[3].toInt() and 0xFF) < dumpPages && !passwordSet) {
            skipped += PageIssue(cfg0, "it turns password protection on, and the password was not written")
        } else {
            put(cfg0)
        }
    }

    fun dump(card: RawCard, password: ByteArray?, progress: (String) -> Unit = {}): Type2DumpResult {
        val header = ByteArray(56)
        val notes = ArrayList<String>()
        var identity = Type2Identity("Type 2 tag", null, null)
        var gone = false
        var pages = ByteArray(0)
        var complete = false
        var rejected = false
        try {
            identity = identify(card)
            identity.version?.copyInto(header, 0, 0, 8)
            var auth: ByteArray? = null
            var pack: ByteArray? = null
            if (password != null) {
                pack = login(card, password)
                rejected = pack == null
                if (pack == null) notes += "The tag rejected the password; only unprotected pages were read."
                else auth = byteArrayOf(0x1B) + password
            }
            val layout = identity.layout
            // Ultralight C never returns its key pages (44..47).
            val total = if (layout?.pages == 48) 44 else layout?.pages
            if (layout?.pages == 48) notes += "The 3DES key pages of an Ultralight C cannot be read."

            val buffer = ByteArray((total ?: 256) * PAGE)
            var read = 0
            try {
                if (total != null) {
                    var page = 0
                    while (page < total) {
                        progress("Reading pages $page of $total…")
                        val data = card.askFor(byteArrayOf(0x30, page.toByte()), 16, auth) ?: break
                        val count = minOf(4, total - page)
                        data.copyInto(buffer, page * PAGE, 0, count * PAGE)
                        page += count
                        read = page
                    }
                    // Past a protection boundary READ wraps to page 0, so the last pages are checked singly.
                    val from = if (read < total) maxOf(0, read - 4) else (total - 1) / 4 * 4
                    read = from
                    read = readSingly(card, auth, buffer, from, total) { read = it }
                } else {
                    read = readSingly(card, auth, buffer, 0, 256) { read = it }
                }
            } catch (_: CardGone) {
                gone = true
                // The pages read last may have wrapped, and nothing is left to check them against.
                read = maxOf(0, read - 4)
            }
            complete = !gone && total != null && read == total
            pages = buffer.copyOf(read * PAGE)

            if (!gone) readExtras(card, auth, identity, header)
            // A 41-page file without a version is copied as user data up to page 39, which is where PWD goes here.
            if (complete && pack != null && layout != null && layout.role(layout.pages - 1) == "PACK" &&
                (identity.version != null || layout.pages != 41)
            ) {
                // As the client does: the password and PACK read back as zeros.
                password?.copyInto(pages, (layout.pages - 2) * PAGE)
                pack.copyInto(pages, (layout.pages - 1) * PAGE, 0, 2)
            }
        } catch (_: CardGone) {
            gone = true
        }
        return Type2DumpResult(identity, pages, header, complete, notes, gone, rejected)
    }

    /** Reads page by page from [from] until the tag refuses; returns the number of leading pages held. */
    private fun readSingly(
        card: RawCard,
        auth: ByteArray?,
        into: ByteArray,
        from: Int,
        total: Int,
        held: (Int) -> Unit
    ): Int {
        var page = from
        while (page < total) {
            val data = card.askFor(byteArrayOf(0x30, page.toByte()), 16, auth) ?: break
            // A part that wraps instead of refusing repeats its UID page.
            if (page > 4 && data.copyOf(PAGE).contentEquals(into.copyOf(PAGE))) break
            data.copyInto(into, page * PAGE, 0, PAGE)
            page++
            held(page)
        }
        return page
    }

    /** Signature, counters and tearing flags, where the part has them. */
    private fun readExtras(card: RawCard, auth: ByteArray?, identity: Type2Identity, header: ByteArray) {
        if (identity.version == null) return
        try {
            card.askFor(byteArrayOf(0x3C, 0x00), 32, auth)?.copyInto(header, 12, 0, 32)
            val first = if (identity.name.startsWith("NTAG")) 2 else 0
            for (counter in first..2) {
                card.askFor(byteArrayOf(0x39, counter.toByte()), 3, auth)?.copyInto(header, 44 + counter * 4, 0, 3)
                card.askFor(byteArrayOf(0x3E, counter.toByte()), 1, auth)?.copyInto(header, 47 + counter * 4, 0, 1)
            }
        } catch (_: CardGone) {
            // The pages are already read; the extras stay zero, as when the tag does not have them.
        }
    }
}
