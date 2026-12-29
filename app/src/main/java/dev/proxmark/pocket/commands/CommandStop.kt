package dev.proxmark.pocket.commands

/**
 * How a running command ends, so a screen can say so and offer the right button. Read from
 * the client's sources: what it waits for, and whether it looks for Enter while it does.
 */
enum class CommandStop(val hint: String?) {
    /** It ends by itself; Stop interrupts the ones that take long. */
    ON_ITS_OWN(null),
    /** Runs until Stop, which presses Enter. */
    STOP("Runs until you tap Stop."),
    /** The client waits for the reader, and only the reader's button ends that. */
    BUTTON("Only the button on the Proxmark3 ends this; Stop cannot."),
    /** The command returns at once while the reader carries on. */
    READER_KEEPS_RUNNING("Returns at once while the reader carries on. Press its button to end it, or run hw break.");

    companion object {
        internal val buttonOnly = setOf(
            "hf iclass sniff", "hf 15 sniff", "hf epa sim", "lf em 4x50 brute",
            // the reader turns into a USB card reader and the client loses it
            "smart ccid"
        )
        internal val detached = setOf(
            "emv smart2nfc", "hw standalone", "lf em 4x05 brute", "lf hitag sim", "lf hitag hts sim", "lf hitag htu sim",
            "lf paxton sim"
        )
        /** These stay with the reader only when asked to, by one of the flags. */
        internal val interactive = mapOf(
            "hf 14a sniff" to setOf("-i", "--interactive"),
            "hf mf sim" to setOf("-i", "--interactive", "-e", "--emukeys"),
            "hf thinfilm sniff" to setOf("-i", "--interactive"),
            "hf secc sniff" to setOf("-i", "--interactive")
        )
        internal val live = setOf(
            "hf sniff", "hf tune", "lf tune", "lf sim", "lf simask", "lf simfsk", "lf simpsk", "lf relay",
            "lf em 410x brute", "hf 14a simaid", "hf 14a antifuzz",
            // these serve until Enter
            "mqtt receive", "smart pcsc", "ws"
        )
        private val liveWords = setOf("sim", "litesim", "tagsim", "sniff", "watch")
        // these capture one buffer, or do nothing yet, and return without being stopped
        internal val finite = setOf("lf sniff", "lf em 4x05 sniff", "lf nedap sniff", "lf t55xx sniff", "lf motorola sim")

        /** How [line], a command line of [command], ends. */
        fun of(command: String, line: String = command): CommandStop {
            val words = line.split(' ')
            return when {
                command in buttonOnly -> BUTTON
                command in detached -> READER_KEEPS_RUNNING
                command in interactive -> if (words.any { it in interactive.getValue(command) }) STOP else READER_KEEPS_RUNNING
                // a timeout the client can wait out ends it; otherwise the client does not wait
                command == "hf texkom sim" ->
                    if ((words.zipWithNext().firstOrNull { it.first == "--timeout" }?.second?.toIntOrNull() ?: 0) in 1..2799) ON_ITS_OWN
                    else READER_KEEPS_RUNNING
                "-@" in words -> STOP
                command in finite -> ON_ITS_OWN
                command in live || command.substringAfterLast(' ') in liveWords -> STOP
                else -> ON_ITS_OWN
            }
        }
    }
}
