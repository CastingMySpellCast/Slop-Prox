package dev.proxmark.pocket.nativebridge

/** The client's modes besides `--flash` that run once on a port and exit. */
sealed interface Pm3OneShot {
    fun arguments(port: String): List<String>

    /** `--reboot-to-bootloader` */
    data object RebootToBootloader : Pm3OneShot {
        override fun arguments(port: String) = listOf("-p", port, "--reboot-to-bootloader")
    }

    /**
     * `--dumpmem`: reads [length] bytes of the ARM flash from offset [address], or from
     * that absolute address with [raw], into [file]. The client appends .bin when it is
     * missing and numbers the name instead of overwriting.
     */
    data class DumpMemory(
        val file: String,
        val address: Long = 0,
        val length: Long = DEFAULT_LENGTH,
        val raw: Boolean = false
    ) : Pm3OneShot {
        override fun arguments(port: String) = buildList {
            add("-p")
            add(port)
            add("--dumpmem")
            add(file)
            add("--dumpaddr")
            add("0x%08x".format(address))
            add("--dumplen")
            add(length.toString())
            if (raw) add("--dumpraw")
        }

        companion object {
            /** The client's default, all of an AT91SAM7S512. */
            const val DEFAULT_LENGTH = 512L * 1024
            const val MAX_LENGTH = 16L * 1024 * 1024
        }
    }
}
