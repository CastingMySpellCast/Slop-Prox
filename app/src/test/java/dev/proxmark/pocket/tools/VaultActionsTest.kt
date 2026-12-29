package dev.proxmark.pocket.tools

import dev.proxmark.pocket.HostPm3Launcher
import dev.proxmark.pocket.nfc.Iso15693DumpResult
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VaultActionsTest {
    private val root: File = Files.createTempDirectory("pm3-actions-").toFile()
    private val vault = CardVault(root)

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun file(name: String, bytes: ByteArray) = File(root, name).apply { writeBytes(bytes) }
    private fun file(name: String, text: String) = file(name, text.toByteArray())
    private fun json(name: String, type: String) = file(name, """{"Created":"proxmark3","FileType":"$type","blocks":{}}""")

    private fun flipper(name: String, type: String, data: String) =
        file("$name.rfid", "Filetype: Flipper RFID key\nVersion: 1\nKey type: $type\nData: $data\n")

    private fun actions(file: File): List<VaultAction> = VaultActions.forFile(vault.open(file).vaultFile)

    private fun command(file: File, id: String, values: Map<String, String> = emptyMap()): String? {
        val vaultFile = vault.open(file).vaultFile
        val action = VaultActions.forFile(vaultFile).single { it.id == id }
        return VaultActions.prepare(vaultFile, action, action.defaults + values)
    }

    /** A MIFARE Classic image with transport access bits and default keys in every trailer. */
    private fun classic(size: Int): ByteArray {
        val bytes = ByteArray(size)
        byteArrayOf(0x04, 0x11, 0x22, 0x33, 0x04, 0x08, 0x04, 0x00).copyInto(bytes)
        val trailer = byteArrayOf(-1, -1, -1, -1, -1, -1, -1, 7, -128, 105, -1, -1, -1, -1, -1, -1)
        var block = 3
        while (block * 16 < size) {
            trailer.copyInto(bytes, block * 16)
            block += if (block >= 127) 16 else 4
        }
        return bytes
    }

    /** A client `mfu_dump_t` with [pages] pages. */
    private fun ultralight(pages: Int): ByteArray {
        val header = ByteArray(56)
        header[11] = (pages - 1).toByte()
        val data = ByteArray(pages * 4)
        byteArrayOf(0x04, 0x11, 0x22, 0xBF.toByte(), 0x33, 0x44, 0x55, 0x66, 0x44).copyInto(data)
        return header + data
    }

    private fun samples(): Map<DumpKind, List<File>> = mapOf(
        DumpKind.MIFARE_CLASSIC to listOf(
            file("hf-mf-04112233-dump.bin", classic(1024)),
            file("hf-mf-04112234-dump.bin", classic(320)),
            file("hf-mf-04112235-dump.bin", classic(1152)),
            file("hf-mf-04112236-dump.bin", classic(4096))
        ),
        DumpKind.MIFARE_ULTRALIGHT to listOf(
            file("hf-mfu-04112233445566-dump.bin", ultralight(45)),
            file("hf-mfu-04112233445567-dump.bin", ultralight(48))
        ),
        DumpKind.ICLASS to listOf(file("hf-iclass-0102030405FF12E0-dump.bin", ByteArray(256))),
        DumpKind.ISO15693 to listOf(json("hf-15-E004-dump.json", "15693 v5")),
        DumpKind.ISO14B to listOf(file("hf-14b-D0020000-dump.bin", ByteArray(512))),
        DumpKind.LEGIC to listOf(file("hf-legic-0A0B0C0D-dump.bin", ByteArray(1024))),
        // The client's FeliCa dumps carry no FileType, only their systems.
        DumpKind.FELICA to listOf(file("hf-felica-0101-dump.json", """{"systems":[]}""")),
        DumpKind.TOPAZ to listOf(file("hf-topaz-0102-dump.bin", ByteArray(120))),
        DumpKind.DESFIRE to listOf(json("hf-mfdes-04A1-dump.json", "mfdes v1")),
        DumpKind.DESFIRE_KEYS to listOf(json("hf-mfdes-04A1-keys.json", "mfdes v2")),
        DumpKind.MIFARE_PLUS_KEYS to listOf(json("hf-mfp-04A1-key.json", "mfpkeys")),
        DumpKind.NTAG424 to listOf(file("hf-ntag424-04A1-dump.bin", ByteArray(448))),
        DumpKind.FUDAN to listOf(file("hf-fudan-01-dump.bin", ByteArray(64))),
        DumpKind.XEROX to listOf(file("hf-xerox-01-dump.bin", ByteArray(64))),
        DumpKind.CEPAS to listOf(json("hf-cepas-01-dump.json", "cepas")),
        DumpKind.CHINA_TRANSIT to listOf(json("hf-gp-transit-01.json", "china-transit")),
        DumpKind.LTO to listOf(file("hf-lto-01-dump.bin", ByteArray(8160))),
        DumpKind.T55XX to listOf(file("lf-t55xx-000880E0-dump.bin", ByteArray(48))),
        DumpKind.T5555 to listOf(json("lf-t55xx-q5-dump.json", "t5555")),
        DumpKind.EM4X05 to listOf(file("lf-4x05-01-dump.bin", ByteArray(64))),
        DumpKind.EM4X69 to listOf(file("lf-4469-01-dump.bin", ByteArray(64))),
        DumpKind.EM4X50 to listOf(file("lf-4x50-01-dump.bin", ByteArray(136))),
        DumpKind.HITAG1 to listOf(file("lf-hitag-01020304-dump.bin", ByteArray(256))),
        DumpKind.HITAG2 to listOf(file("lf-hitag-05060708-dump.bin", ByteArray(32))),
        DumpKind.HITAGS to listOf(file("lf-hitags-01-dump.bin", ByteArray(256))),
        DumpKind.HITAGU to listOf(file("lf-htu-01-dump.bin", ByteArray(64))),
        DumpKind.HITAG3 to listOf(file("lf-ht3-01-dump.bin", ByteArray(64))),
        DumpKind.HITAGAES to listOf(file("lf-htaes-01-dump.bin", ByteArray(64))),
        DumpKind.HITAGPRO to listOf(file("lf-htpro-01-dump.bin", ByteArray(64))),
        DumpKind.HID_CREDENTIAL to listOf(json("hf-iclass-01-credential.json", "hid credential")),
        DumpKind.NDEF to listOf(file("tag.ndef", ByteArray(8))),
        DumpKind.MIFARE_KEY_FILE to listOf(file("hf-mf-04112233-key.bin", ByteArray(192) { -1 })),
        DumpKind.KEY_DICTIONARY to listOf(
            file("mixed.dic", "51243648\nA0A1A2A3A4A5\nAFA785A7DAB33378\n00112233445566778899AABBCCDDEEFF\n")
        ),
        DumpKind.NONCES to listOf(file("hf-mf-04112233-nonces.bin", ByteArray(64))),
        DumpKind.FLIPPER_RFID to listOf(
            flipper("badge", "EM4100", "01 02 03 04 05"),
            flipper("gate", "H10301", "01 00 2A"),
            flipper("door", "Indala26", "00 11 22 33"),
            flipper("lift", "IoProxXSF", "00 11 22 33")
        ),
        DumpKind.PM3_SAMPLES to listOf(file("capture.pm3", "1\n-1\n")),
        DumpKind.TRACE to listOf(file("session.trace", ByteArray(16))),
        DumpKind.SCRIPT to listOf(file("mine.lua", "print(1)")),
        DumpKind.TAGINFO to listOf(file("scan.txt", "** TagInfo scan (version 5) **\n"))
    )

    /** Every command the actions can produce, with each input tried. */
    private fun everyCommand(files: List<File>): List<String> {
        val commands = LinkedHashSet<String>()
        for (file in files) {
            val vaultFile = vault.open(file).vaultFile
            for (action in VaultActions.forFile(vaultFile)) {
                val variants = mutableListOf(action.defaults)
                val toggles = LinkedHashMap<String, String>()
                for (input in action.inputs) {
                    when (input) {
                        is ActionInput.Toggle -> {
                            variants += action.defaults + (input.id to "on")
                            toggles[input.id] = "on"
                        }
                        is ActionInput.Hex -> input.byteLengths.forEach { length ->
                            variants += action.defaults + (input.id to "A5".repeat(length))
                            toggles[input.id] = "A5".repeat(length)
                        }
                        is ActionInput.Choice -> input.options.forEach { (value, _) ->
                            variants += action.defaults + (input.id to value)
                        }
                        is ActionInput.Number -> variants += action.defaults + (input.id to input.range.first.toString())
                    }
                }
                variants += action.defaults + toggles
                variants.forEach { values -> VaultActions.prepare(vaultFile, action, values)?.let(commands::add) }
            }
        }
        return commands.toList()
    }

    private fun client(commands: String): String {
        val launcher = HostPm3Launcher(File(root, ".client"))
        assumeTrue(launcher.unavailableReason ?: "", launcher.unavailableReason == null)
        val process = launcher.startTool("proxmark3", listOf("-c", commands), 200, emptyMap())
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor(60, TimeUnit.SECONDS)
        return output.replace(Regex("\u001B\\[[0-9;]*m"), "")
    }

    @Test
    fun everyKindIsOfferedOnlyOptionsItsCommandHas() {
        val samples = samples()
        samples.forEach { (kind, files) ->
            files.forEach { assertEquals(it.name, kind, vault.open(it).identity.kind) }
        }
        val silent = setOf(DumpKind.CALYPSO, DumpKind.CRYPTORF, DumpKind.SETTINGS, DumpKind.UNKNOWN)
        assertEquals("A kind without a sample", DumpKind.entries.toSet() - silent, samples.keys)
        samples.forEach { (kind, files) -> assertTrue("No action for $kind", files.any { actions(it).isNotEmpty() }) }
        samples.getValue(DumpKind.FLIPPER_RFID).forEach {
            assertEquals(it.name, listOf("clone", "sim"), actions(it).map { action -> action.id })
        }

        val segments = everyCommand(samples.values.flatten()).flatMap { it.split(';') }.map { it.trim() }
        val used = LinkedHashMap<String, MutableSet<String>>()
        for (segment in segments) {
            val tokens = segment.split(' ').filter { it.isNotEmpty() }
            val name = tokens.takeWhile { !it.startsWith("-") && !it.startsWith("/") && !it.startsWith("\"") }.joinToString(" ")
            used.getOrPut(name) { mutableSetOf() }.addAll(tokens.drop(name.split(' ').size).filter { it.startsWith("-") })
        }
        assertTrue("Only ${used.size} commands", used.size > 60)

        val output = client(used.keys.joinToString("; ") { "$it -h" })
        val sections = output.split("pm3 --> ").drop(1).associate { section ->
            section.lineSequence().first().trim().removeSuffix(" -h") to section
        }
        val option = Regex("""^\s+(-[A-Za-z0-9?])?(?:,\s*)?(--[A-Za-z0-9+_.-]+)?""")
        for ((name, flags) in used) {
            val help = sections[name]
            assertTrue("No help for `$name`:\n$output", help != null && "options:" in help)
            val declared = help!!.substringAfter("options:").substringBefore("examples/notes:").lineSequence()
                .mapNotNull { option.find(it) }
                .flatMap { listOf(it.groupValues[1], it.groupValues[2]) }
                .filter { it.isNotEmpty() }
                .toSet()
            val unknown = flags - declared
            assertTrue("`$name` has no option $unknown; it declares $declared", unknown.isEmpty())
        }
    }

    @Test
    fun loadersOnlyGetTheFormatsTheyRead() {
        assertEquals(emptyList<String>(), actions(file("hf-felica-02-dump.bin", ByteArray(64))).map { it.id })
        assertEquals(listOf("view", "sim"), actions(file("hf-felica-03-dump.json", """{"systems":[]}""")).map { it.id })
        // A `.bin` that is not the client's ISO 15693 structure loads nowhere.
        assertEquals(emptyList<String>(), actions(file("hf-15-raw-dump.bin", ByteArray(112))).map { it.id })
        assertTrue(actions(file("hf-15-full-dump.bin", ByteArray(2236))).any { it.id == "restore" })
        assertEquals(emptyList<String>(), actions(file("lf-ht3-03-dump.eml", "00112233\n")).map { it.id })
    }

    @Test
    fun ev1DumpsLoadAll72BlocksIntoTheEmulator() {
        val dump = file("hf-mf-04112235-dump.bin", classic(1152))
        assertEquals("hf mf eload --2k -q 72 -f ${dump.absolutePath}", command(dump, "eload"))
        assertEquals(
            "hf mf eload --2k -q 72 -f ${dump.absolutePath}; hf mf sim --2k",
            command(dump, "sim")
        )
        val plain = file("hf-mf-04112233-dump.bin", classic(1024))
        assertEquals("hf mf eload --1k -f ${plain.absolutePath}", command(plain, "eload"))
    }

    @Test
    fun restoreWritesTheKeyFileItNeedsBesideTheDumpWithoutReplacingAny() {
        val dump = file("hf-mf-04112233-dump.bin", classic(1024))
        val existing = file("hf-mf-04112233-restore-key.bin", ByteArray(192) { 1 })
        val command = command(dump, "restore", mapOf("keys" to VaultActions.KEYS_FROM_DUMP))!!
        assertTrue(command, command.startsWith("hf mf restore --1k -k ${root.canonicalPath}/hf-mf-04112233-restore-key-001.bin"))
        assertEquals(192, File(root, "hf-mf-04112233-restore-key-001.bin").length().toInt())
        assertTrue(existing.readBytes().all { it == 1.toByte() })
    }

    @Test
    fun gapsAreExplainedAndUnreadableFormsBlocked() {
        val rows = (0 until 64).joinToString(",") { block ->
            val data = if (block == 1) "??".repeat(16) else if (block % 4 == 3) "FFFFFFFFFFFFFF078069FFFFFFFFFFFF" else "00".repeat(16)
            "\"$block\":\"$data\""
        }
        val partial = file("hf-mf-AABBCCDD-partial.json", """{"FileType":"mfc v2","blocks":{$rows}}""")
        val vaultFile = vault.open(partial).vaultFile
        val eload = VaultActions.forFile(vaultFile).single { it.id == "eload" }
        assertTrue(VaultActions.needsConfirmation(vaultFile, eload))
        assertTrue(VaultActions.warnings(vaultFile, eload).single().contains("only up to the first of them"))

        val sectors = (0 until 16).joinToString("\n") { sector ->
            "+Sector: $sector\n" + "--------------------------------\n" + "00000000000000000000000000000000\n" +
                "00000000000000000000000000000000\nFFFFFFFFFFFFFF078069FFFFFFFFFFFF"
        }
        val mct = vault.open(file("card.mct", sectors)).vaultFile
        assertTrue(VaultActions.blockedReason(mct)!!.contains("JSON"))
        assertEquals(emptyList<VaultAction>(), VaultActions.forFile(mct))
    }

    @Test
    fun dictionaryChecksFollowTheKeyLengths() {
        val passwords = actions(file("pwds.dic", "51243648\n000D8787\n"))
        assertEquals(listOf("t55", "em4x05", "em4x50", "hitagpwd"), passwords.map { it.id })
        val t55 = passwords.first()
        assertTrue(t55.caution!!.contains("brick"))
        assertEquals(listOf("mfp", "ulc", "desfire"), actions(file("aes.dic", "0".repeat(32) + "\n")).map { it.id })
    }

    @Test
    fun aPathWithSpacesReachesTheClientWhole() {
        val folder = File(root, "my cards").apply { mkdirs() }
        val dump = File(folder, "hf-mf-04112233-dump.bin").apply { writeBytes(classic(1024)) }
        val output = client(command(dump, "view")!!)
        assertTrue(output, output.contains("04 11 22 33") && output.contains("FF FF FF FF FF FF FF 07 80 69"))
    }

    @Test
    fun aKeyFileOfEveryCardLayoutOffersTheDump() {
        val sizes = mapOf(60 to "--mini", 192 to "--1k", 204 to "--1k", 216 to "--1k", 384 to "--2k", 480 to "--4k")
        for ((size, flag) in sizes) {
            val keys = file("hf-mf-%08X-key.bin".format(size), ByteArray(size) { -1 })
            val dump = command(keys, "dump")
            assertTrue("$size bytes: $dump", dump.orEmpty().startsWith("hf mf dump $flag -k "))
        }
    }

    @Test
    fun typedOrMadeUpValuesCannotAddACommand() {
        val dump = file("hf-mf-04112233-dump.bin", classic(1024))
        assertEquals(null, command(dump, "restore", mapOf("keys" to "x; hw reset")))
        file("x; hw reset-key.bin", ByteArray(192))
        val keys = actions(dump).single { it.id == "restore" }.inputs.filterIsInstance<ActionInput.Choice>().single()
        assertTrue(keys.options.none { ';' in it.first })
        val trace = file("session.trace", ByteArray(16))
        assertEquals(null, command(trace, "list", mapOf("protocol" to "14a; hw reset")))
        // A hex field takes hex of the right length or nothing is built.
        val iclassKeys = file("iclass.dic", "AFA785A7DAB33378\n")
        actions(iclassKeys).forEach { action ->
            action.inputs.filterIsInstance<ActionInput.Hex>().forEach { input ->
                assertEquals(null, command(iclassKeys, action.id, mapOf(input.id to "00; hw reset")))
            }
        }
    }

    @Test
    fun theClientReadsEveryCopyTheEditorSaves() {
        val iso = Iso15693DumpResult(
            uid = byteArrayOf(1, 2, 3, 4, 5, 6, 4, -32), dsfid = 0, afi = 0, icReference = 1, blockSize = 4,
            blocks = (0 until 8).associateWith { byteArrayOf(0x5A, 0x5B, 0x5C, it.toByte()) },
            declaredBlocks = 8, locks = emptyMap(), cardGone = false
        )
        val t55 = ByteArray(48).also { byteArrayOf(0x00, 0x08, -128, -32).copyInto(it) }
        val sources = listOf(
            file("hf-mf-04112233-dump.bin", classic(1024)) to "04 11 22 33",
            file("hf-mfu-04112233445566-dump.bin", ultralight(45)) to "04 11 22 BF",
            file("lf-t55xx-000880E0-dump.bin", t55) to "000880E0"
        )
        val commands = LinkedHashMap<String, String>()
        for ((source, marker) in sources) {
            val document = vault.open(source).document!!
            for (format in document.formats) {
                val copy = vault.save(source, document, format, edited = true)
                val view = command(copy, "view")
                commands[view!!] = marker
            }
        }
        commands[command(file("hf-15-E004-phone-dump.json", iso.json()!!), "view")!!] = "5A 5B 5C 07"

        val output = client(commands.keys.joinToString("; "))
        val sections = output.split("pm3 --> ").drop(1).associateBy { it.lineSequence().first().trim() }
        for ((command, marker) in commands) {
            val section = sections.getValue(command)
            assertTrue("$command:\n$section", marker.replace(" ", "") in section.replace(" ", ""))
            assertTrue("$command:\n$section", "[!!]" !in section && "[-]" !in section)
        }
    }

    @Test
    fun namesTheClientWouldSplitAreNeverSent() {
        val hostile = file("hf-mf-x; hw reset.bin", classic(1024))
        val vaultFile = vault.open(hostile).vaultFile
        assertEquals(emptyList<VaultAction>(), VaultActions.forFile(vaultFile))
        assertTrue(VaultActions.blockedReason(vaultFile)!!.contains("Rename"))
    }
}
