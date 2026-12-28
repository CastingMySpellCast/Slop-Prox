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

/** Commands that change a tag, the reader or its firmware, which the browser confirms first. */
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
        "pinchange", "pinreset", "pinunblock", "unblock", "setkey", "setpin", "lock", "unlock", "bootloader"
    )
    private val commands = setOf(
        "hf iclass encode", "hf mf encodehid", "hf mf setmod", "hf mfdes setconfig", "hf ntag424 setconfig",
        "mem load", "mem spiffs copy", "pm5 bwm setcap", "pm5 bwm ble forget"
    )

    fun needsConfirmation(command: String): Boolean =
        command in commands || command.substringAfterLast(' ') in verbs
}
