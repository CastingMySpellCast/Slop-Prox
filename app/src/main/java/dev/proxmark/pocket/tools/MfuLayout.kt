package dev.proxmark.pocket.tools

/**
 * Page map of an Ultralight / NTAG part. Pages 0..3 (UID, lock bytes, OTP) and everything after
 * [userLast] (dynamic locks, counters, AUTH0, keys, password) must not be written by a plain copy.
 * Page counts follow upstream `UL_MEMORY_ARRAY`.
 */
data class MfuLayout(val pages: Int, val userLast: Int, val name: String) {

    val userPages: IntRange get() = 4..userLast

    fun role(page: Int): String = when {
        page == 0 -> "UID0–2 / BCC0"
        page == 1 -> "UID3–6"
        page == 2 -> "BCC1 / Int / Lock"
        page == 3 -> if (pages == 16 || pages == 48) "OTP" else "CC (NDEF)"
        page <= userLast -> "User"
        pages == 48 && page == 40 -> "Lock"
        pages == 48 && page == 41 -> "Counter"
        pages == 48 && page in 42..43 -> "AUTH0 / AUTH1"
        pages == 48 -> "3DES key"
        pages == 42 && page == 40 -> "Lock"
        pages == 42 -> "Counter"
        pages in PASSWORD_PARTS && page == pages - 1 -> "PACK"
        pages in PASSWORD_PARTS && page == pages - 2 -> "PWD"
        pages in PASSWORD_PARTS && page == pages - 3 -> "CFG1"
        pages in PASSWORD_PARTS && page == pages - 4 -> "CFG0"
        pages in PASSWORD_PARTS && page == pages - 5 -> "DynLock"
        else -> "Config / Key"
    }

    companion object {
        private val PASSWORD_PARTS = setOf(20, 41, 45, 135, 231)

        private val known = listOf(
            MfuLayout(11, 10, "Ultralight Nano"),
            MfuLayout(16, 15, "Ultralight"),
            MfuLayout(20, 15, "Ultralight EV1 / NTAG210"),
            MfuLayout(41, 35, "Ultralight EV1 / NTAG212"),
            MfuLayout(42, 39, "NTAG203"),
            MfuLayout(45, 39, "NTAG213"),
            MfuLayout(48, 39, "Ultralight C"),
            MfuLayout(56, 39, "Ultralight AES"),
            MfuLayout(60, 39, "NTAG223 DNA"),
            MfuLayout(76, 39, "NTAG224 DNA"),
            MfuLayout(135, 129, "NTAG215"),
            MfuLayout(231, 225, "NTAG216"),
            MfuLayout(234, 225, "NTAG I2C")
        ).associateBy { it.pages }

        fun forPageCount(pages: Int): MfuLayout? = known[pages]

        fun isKnownPageCount(pages: Int): Boolean = pages in known

        /**
         * Where the user area of a dump of [dumpPages] pages ends. The chip its header names, of
         * [versionPages] pages, is believed when the dump fits in it, so a dump of part of a tag is not
         * taken for a smaller tag. [noVersion] is a header that names no chip. Ultralight, Ultralight C
         * and NTAG203 have no version and no user memory past page 39, so such a file of up to 48 pages
         * is user data up to there, not a smaller part with configuration pages at its end. An
         * Ultralight C dump made without its key has 44 of the 48 pages. Files of 133 or 143 pages (532 and
         * 572 bytes) are an NTAG215 without PWD and PACK, or with a signature after them. Any other unlisted
         * length is a partial read, and all of it was read from the user area.
         */
        fun dumpUserLast(dumpPages: Int, versionPages: Int? = null, noVersion: Boolean = false): Int {
            versionPages?.let(::forPageCount)?.takeIf { dumpPages <= it.pages }?.let { return it.userLast }
            if (dumpPages == 133 || dumpPages == 143) return 129
            if (noVersion && dumpPages <= 48) return minOf(39, dumpPages - 1)
            return forPageCount(dumpPages)?.userLast ?: if (dumpPages == 44) 39 else dumpPages - 1
        }

        /** User pages of a dump that may be copied onto a tag: what it holds of both user areas. */
        fun copyRange(dumpPages: Int, targetUserLast: Int, versionPages: Int? = null, noVersion: Boolean = false): IntRange =
            4..minOf(dumpUserLast(dumpPages, versionPages, noVersion), targetUserLast, dumpPages - 1)
    }
}
