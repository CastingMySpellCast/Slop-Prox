package dev.proxmark.pocket.commands

import dev.proxmark.pocket.terminal.AnsiParser

/**
 * What `XX_internal_command_dump_XX` prints: every command of the client with whether it
 * can run right now, on the connected reader or offline, and a title per category.
 */
data class CommandDump(
    val available: Map<String, Boolean>,
    val descriptions: Map<String, String>,
    val categories: Map<String, String>
) {
    companion object {
        const val COMMAND = "XX_internal_command_dump_XX"
        private val row = Regex("""^(\S.*?)\s*\|([YN])\s*\|(.*)$""")

        fun parse(output: String): CommandDump {
            val available = linkedMapOf<String, Boolean>()
            val descriptions = linkedMapOf<String, String>()
            val categories = linkedMapOf<String, String>()
            var category: String? = null
            for (line in AnsiParser.stripAnsi(output).replace("\r", "").split('\n')) {
                val trimmed = line.trim()
                if (line.startsWith("### ")) {
                    category = line.removePrefix("### ").trim()
                    continue
                }
                if (category != null && trimmed.startsWith("{") && trimmed.endsWith("}")) {
                    categories[category] = trimmed.drop(1).dropLast(1).trim().removeSuffix("...").trim()
                    category = null
                    continue
                }
                val match = row.find(line) ?: continue
                val (name, state, description) = match.destructured
                available[name] = state == "Y"
                descriptions[name] = description.trim()
            }
            return CommandDump(available, descriptions, categories)
        }
    }

    /** Commands of the client that commands.json lacks; their help says how to use them. */
    fun missingFrom(catalog: CommandCatalog): List<CommandDoc> = available.keys
        .filter { it !in catalog.commands && it != "help" && !it.endsWith(" help") }
        .map { CommandDoc(name = it, description = descriptions[it].orEmpty()) }
}

/**
 * Commands that change a tag, the reader or its firmware, can damage one, or hand data or
 * control to someone else: the browser confirms them first.
 */
object CommandRisk {
    private val verbs = setOf(
        "write", "wrbl", "wrpg", "wrpwd", "wipe", "cwipe", "cwrite", "awrite", "erase", "format", "formatall",
        "formatpicc", "cformat", "restore", "clone", "cload", "csetblk", "csetuid", "setuid", "gload", "gsetblk",
        "gdmload", "gdmsetblk", "gdmsetcfg", "gdmsethidblk", "gdmsetsig", "gdmsetuid", "gdmwipe", "gen3blk",
        "gen3uid", "gen3freeze", "writeafi", "writedsfid", "writev2", "writerecord", "writebinary", "ndefwrite",
        "ndefformat", "madwrite", "setpwd", "changekey", "changefs", "chkey", "chkeysettings", "updkey",
        "updakey", "personalize", "initp", "create", "createapp", "createdelegateapp", "createfile",
        "createvaluefile", "createrecordfile", "createmacfile", "createmfcmapping", "createkeyfile", "createdir",
        "delete", "deleteapp", "deletefile", "clearrecfile", "remove", "protect", "passprotectafi",
        "passprotecteas", "slixwritepwd", "slixprotectpage", "slixprivacyenable", "slixprivacydisable",
        "slixeasenable", "slixeasdisable", "credit", "creditepurse", "purchase", "overdraft", "value", "upload",
        "upgrade", "factory", "provision", "tidprovision", "tidsetuid", "tidsetauth", "tidsetcard", "tiderase",
        "tidcreatebin", "tidcreatedf", "tidcreaterec", "dangerraw", "blacktears", "countertear", "otptear",
        "pinchange", "pinreset", "pinunblock", "unblock", "setkey", "setpin", "lock", "unlock", "bootloader",
        "settime", "timetravel"
    )
    private val commands = setOf(
        "hf iclass encode", "hf mf encodehid", "hf mf setmod", "hf mfdes setconfig", "hf ntag424 setconfig",
        "mem load", "mem spiffs copy", "pm5 bwm setcap", "pm5 bwm ble forget", "pm5 bwm wifi on",
        // saved on the module, and may cut the link the app is using
        "pm5 bwm ble off", "pm5 bwm wifi off",
        // irreversible, or the client warns that they can damage a tag
        "hf 15 cfinalize", "hf 14b tearoff", "hf 14a apdufind", "hf iclass liberate", "hf iclass tear",
        "hf iclass legrec", "hf mfu incr", "hf mfu tamper", "lf em 4x70 autorecover", "lf t55xx bruteforce",
        "lf t55xx chk", "lf t55xx recoverpw",
        // they write although their names do not say so
        "hf legic migrate", "hf mf gchpwd", "hf mfdes chfilesettings", "hf mfp chconf", "hf mfp commitp",
        "hf mfp wrp", "hf saflok modify", "hf st25ta pwd", "hf fmcos append", "hf fmcos key", "hf fmcos block",
        "hf fido make", "hf fido reg", "hf goodisplay load", "hf waveshare load",
        // the reader, its add-ons or what a script does; and what leaves the phone
        "hw tearoff", "hw standalone", "mem spiffs check", "usart btfactory", "usart btpin", "script run",
        "mqtt send", "ws"
    )
    // only with one of these flags
    internal val flagged = mapOf(
        // a tag without a password can be damaged once the client is told not to check
        "lf t55xx detect" to setOf("-o", "--override"),
        "lf t55xx dump" to setOf("-o", "--override"),
        "lf t55xx read" to setOf("-o", "--override"),
        // these write to the reader's flash, allow write frames, or open the reader to anyone near
        "lf t55xx deviceconfig" to setOf("-p", "--persist"),
        "mem info" to setOf("-w", "--write"),
        "hf felica seacraw" to setOf("--force"),
        "hf mf supercard" to setOf("-r", "--reset", "-u", "--uid"),
        "pm5 bwm ble pairing" to setOf("--off")
    )

    /** Whether a line the user saved or typed, `;` and all, holds a command to confirm. */
    fun lineNeedsConfirmation(line: String): Boolean = line.split(';').any { part ->
        val words = part.trim().split(' ').filter { it.isNotEmpty() }
        val name = words.takeWhile { !it.startsWith("-") }
        // without the list of commands, any start of the words may be the command's name
        (name.size downTo 1).any { needsConfirmation(name.take(it).joinToString(" "), part) }
    }

    /** Whether [line], a command line of [command], is one to confirm. */
    fun needsConfirmation(command: String, line: String = command): Boolean =
        command in commands || command.substringAfterLast(' ') in verbs ||
            line.split(' ').any { it in flagged[command].orEmpty() }
}
