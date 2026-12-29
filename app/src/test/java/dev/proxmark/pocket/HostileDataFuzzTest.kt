package dev.proxmark.pocket

import android.content.Context
import dev.proxmark.pocket.flow.AutomationRule
import dev.proxmark.pocket.flow.AutomationRuleStore
import dev.proxmark.pocket.flow.RuleAction
import dev.proxmark.pocket.flow.RuleCondition
import dev.proxmark.pocket.nativebridge.Pm3Graph
import dev.proxmark.pocket.nfc.PhoneNfcProtocol
import dev.proxmark.pocket.passport.Mrz
import dev.proxmark.pocket.passport.MrzText
import dev.proxmark.pocket.passport.PassportRecord
import dev.proxmark.pocket.passport.SyntheticPassport
import dev.proxmark.pocket.plot.PictureFormat
import dev.proxmark.pocket.terminal.CommandHistory
import dev.proxmark.pocket.terminal.TerminalMacro
import dev.proxmark.pocket.terminal.TerminalMacroStore
import dev.proxmark.pocket.tools.DumpDocument
import dev.proxmark.pocket.tools.DumpType
import dev.proxmark.pocket.tools.KeyDictionaryStore
import dev.proxmark.pocket.tools.SavedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagFrequency
import dev.proxmark.pocket.tools.TagWalletStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Damaged and hostile stored data: nothing may throw or hang, and a save must not cost the user data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HostileDataFuzzTest {
    private val root: File = Files.createTempDirectory("pm3-hostile-").toFile()
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("hostile", Context.MODE_PRIVATE)

    @Before fun empty() { prefs.edit().clear().commit() }

    @After fun tearDown() { root.deleteRecursively() }

    private fun mutate(random: Random, seed: ByteArray): ByteArray {
        var bytes = seed.copyOf()
        repeat(1 + random.nextInt(4)) {
            val at = if (bytes.isEmpty()) 0 else random.nextInt(bytes.size)
            bytes = when (random.nextInt(7)) {
                0 -> bytes.copyOf(at)
                1 -> bytes.also { if (it.isNotEmpty()) it[at] = random.nextInt().toByte() }
                2 -> bytes.copyOf(at) + random.nextBytes(random.nextInt(1, 9)) + bytes.copyOfRange(at, bytes.size)
                3 -> bytes.copyOf(at) + bytes.copyOfRange(minOf(bytes.size, at + random.nextInt(1, 40)), bytes.size)
                4 -> bytes.also { if (it.isNotEmpty()) it[at] = listOf(0, 0x7F, 0x80, 0x84, 0xFF, 0x30, 0x1F)[random.nextInt(7)].toByte() }
                5 -> bytes + bytes.copyOfRange(at, bytes.size)
                else -> bytes.copyOf(at) + byteArrayOf(-124, 127, -1, -1, -1) + bytes.copyOfRange(at, bytes.size)
            }
        }
        return bytes
    }

    private fun fuzz(rounds: Int, seed: Int, seeds: List<ByteArray>, parse: (ByteArray) -> Unit) {
        val random = Random(seed)
        repeat(rounds) { round ->
            val bytes = if (round % 10 == 9) random.nextBytes(random.nextInt(600)) else mutate(random, seeds[random.nextInt(seeds.size)])
            try {
                parse(bytes)
            } catch (t: Throwable) {
                throw AssertionError("round $round: ${bytes.take(200).joinToString("") { "%02X".format(it) }}", t)
            }
        }
    }

    // ---- passport ----

    @Test(timeout = 90_000) fun damagedPassportFilesNeverThrow() {
        val files = SyntheticPassport.files()
        val random = Random(11)
        val directory = File(root, "passport")
        repeat(600) { round ->
            directory.deleteRecursively()
            val names = files.keys.toList()
            val damaged = names[random.nextInt(names.size)]
            val changed = files + (damaged to mutate(random, files.getValue(damaged)))
            SyntheticPassport.write(directory, changed)
            try {
                PassportRecord.load(directory).run {
                    listOf(placeOfBirth, issuingAuthority, dateOfIssue, fullDateOfBirth, personalNumber, personalNumberSource)
                    mrz?.run { listOf(birthText, expiryText, expired().toString(), failedChecks.toString()) }
                }
            } catch (t: Throwable) {
                throw AssertionError("round $round, $damaged", t)
            }
        }
    }

    @Test(timeout = 30_000) fun aSignedContentInMillionsOfPiecesDoesNotHang() {
        fun tlv(tag: Int, value: ByteArray): ByteArray = SyntheticPassport.tlv(tag, value)
        fun long(tag: Int, value: ByteArray) = byteArrayOf(tag.toByte(), 0x83.toByte(),
            (value.size shr 16).toByte(), (value.size shr 8).toByte(), value.size.toByte()) + value
        val piece = byteArrayOf(0x04, 0x01, 0x41)
        val pieces = ByteArray(1_800_000) { piece[it % 3] }
        val oid = byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x07, 0x02)
        val content = long(0x30, tlv(0x06, byteArrayOf(0x2A)) + long(0xA0, long(0x24, pieces)))
        val signed = long(0x30, tlv(0x02, byteArrayOf(3)) + tlv(0x31, byteArrayOf()) + content + tlv(0x31, byteArrayOf()))
        val sod = long(0x77, long(0x30, oid + long(0xA0, signed)))
        val directory = File(root, "pieces")
        SyntheticPassport.write(directory, mapOf("EF_SOD" to sod))
        assertTrue(PassportRecord.load(directory).sod.available)
    }

    @Test fun mutatedMrzTextNeverThrows() {
        val seeds = listOf(
            SyntheticPassport.LINE1 + "\n" + SyntheticPassport.LINE2,
            "I<UTOD231458907<<<<<<<<<<<<<<<\n7408122F1204159UTO<<<<<<<<<<<6\nERIKSSON<<ANNA<MARIA<<<<<<<<<<"
        ).map { it.toByteArray() }
        fuzz(3000, 12, seeds) { bytes ->
            val text = String(bytes, Charsets.ISO_8859_1)
            MrzText.read(text)
            Mrz.parse(text.lines())?.run { listOf(birthText, expiryText, expired().toString()) }
            Mrz.parseRun(text.replace("\n", ""))
            Mrz.longDate(text.take(12))
            Mrz.unverifiable(text.take(20))
        }
    }

    // ---- NFC ----

    @Test fun mutatedCardRepliesNeverThrow() {
        val seeds = listOf(
            "6F1A840E325041592E5359532E4444463031A5088801015F2D02656E9000",
            "70215A0841111111111111115F24032512315F200A43415244484F4C4445520057110000",
            "000F0102030405060708E0000000001B030100",
            "0004040201000F03"
        ).map { PhoneNfcProtocol.hexToBytes(it) ?: it.toByteArray() }
        fuzz(5000, 13, seeds) { bytes ->
            PhoneNfcProtocol.parseBerTlv(bytes)
            PhoneNfcProtocol.extractEmvSummary(listOf(bytes, bytes))
            PhoneNfcProtocol.parseIso15693SystemInfo(bytes)
            PhoneNfcProtocol.parseGetVersion(bytes)
            PhoneNfcProtocol.parseDesfireVersion(bytes, bytes, bytes)
            PhoneNfcProtocol.parseDesfireAids(bytes)
            PhoneNfcProtocol.hexToBytes(String(bytes, Charsets.UTF_8))
            PictureFormat.of(bytes)
        }
    }

    // ---- files ----

    @Test fun mutatedGraphExportsNeverThrow() {
        val graph = ByteBuffer.allocate(200).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x47334D50); putInt(1); putInt(1); putInt(1); putInt(4); putInt(4)
            position(96); putInt(1); put(ByteArray(36)); repeat(4) { putInt(it) }; repeat(4) { putInt(it) }; put(ByteArray(4))
        }.array()
        val file = File(root, "graph.bin")
        fuzz(1500, 14, listOf(graph)) { bytes ->
            file.writeBytes(bytes)
            Pm3Graph.read(file)
        }
    }

    @Test(timeout = 20_000) fun aFlipperFileFullOfSpacesDoesNotHangTheVault() {
        val spaces = " ".repeat(200_000)
        for (text in listOf(
            "Filetype: Flipper NFC device\nDevice type:${spaces}x\ny",
            "Filetype: Flipper NFC device\nDevice type:$spaces\n\n",
            "Filetype: Flipper NFC device\nDevice type: NTAG215\nSignature:$spaces\u0001x\nPage 0: 04 11 22 33\n",
            "Filetype: Flipper NFC device\nDevice type: NTAG215\n" + "\n".repeat(100_000) + "Page 0: 04 11 22 33\n"
        )) {
            val file = File(root, "x.nfc").apply { writeText(text) }
            DumpDocument.load(file, DumpType.identify(file))
        }
    }

    @Test(timeout = 20_000) fun aTraceTableWithHugeLinesDoesNotHang() {
        val header = " Start | End | Src | Data | CRC | Annotation"
        val dashes = " - ".repeat(30_000)
        TraceTimelineParser.parseTable("$dashes\n$header\n  0 | 1 | Rdr | 26 | | x\n")
        TraceTimelineParser.parseTable("Timings ".repeat(5_000) + "\n$header\n")
    }

    @Test fun removingAKeyFromACarriageReturnFileKeepsTheOthers() {
        val file = File(root, "mac.dic").apply { writeText("AAAAAAAAAAAA # first\rBBBBBBBBBBBB\rCCCCCCCCCCCC\r") }
        assertTrue(KeyDictionaryStore.removeKey(file, "AAAAAAAAAAAA"))
        assertEquals("BBBBBBBBBBBB\rCCCCCCCCCCCC\r", file.readText())
    }

    @Test fun pastedKeysMayCarryComments() {
        val file = File(root, "paste.dic")
        val (added, rejected) = KeyDictionaryStore.addKeys(
            file, "A0A1A2A3A4A5 # MAD key\r\n# old, FFFFFFFFFFFF; gone\nB0B1B2B3B4B5, D3F7D3F7D3F7\n"
        )
        assertEquals(emptyList<String>(), rejected)
        assertEquals(3, added)
        assertEquals(listOf("A0A1A2A3A4A5", "B0B1B2B3B4B5", "D3F7D3F7D3F7"), KeyDictionaryStore.read(file).keys)
    }

    @Test fun mutatedDictionariesKeepEveryOtherKey() {
        val seed = "# c\r\nA0A1A2A3A4A5\r\nFFFFFFFFFFFF # x\nB0B1B2B3B4B5\rD3F7D3F7D3F7\n".toByteArray()
        val file = File(root, "f.dic")
        fuzz(800, 15, listOf(seed)) { bytes ->
            file.writeBytes(bytes)
            val before = KeyDictionaryStore.read(file).keys
            val victim = before.firstOrNull() ?: return@fuzz
            KeyDictionaryStore.removeKey(file, victim)
            val after = KeyDictionaryStore.read(file).keys
            assertEquals(before - victim, after)
            KeyDictionaryStore.addKeys(file, "001122334455")
            assertEquals((after + "001122334455").distinct(), KeyDictionaryStore.read(file).keys)
        }
    }

    // ---- what the app keeps ----

    private fun rule(label: String) = AutomationRule(label = label, condition = RuleCondition.ANY_CARD, action = RuleAction.SAVE_CARD)

    @Test fun savingRulesKeepsWhatThisVersionCannotRead() {
        val file = File(root, "rules.json")
        val store = AutomationRuleStore(file)
        store.save(listOf(rule("mine")))
        val array = JSONArray(file.readText())
        array.put(JSONObject().put("label", "newer").put("condition", "FROM_THE_FUTURE").put("action", "DUMP"))
        file.writeText(array.toString())
        store.save(store.load() + rule("second"))
        assertEquals(listOf("mine", "second"), store.load().map { it.label })
        assertTrue(file.readText().contains("FROM_THE_FUTURE"))
    }

    @Test fun aDamagedRuleFileIsSetAsideNotReplaced() {
        val file = File(root, "rules.json").apply { writeText("[{\"label\":\"cut off") }
        val store = AutomationRuleStore(file)
        assertTrue(store.load().isEmpty())
        store.save(listOf(rule("new")))
        store.save(listOf(rule("newer")))
        assertTrue(root.listFiles()!!.any { it.name != file.name && it.readText() == "[{\"label\":\"cut off" })
    }

    private fun tag(label: String) = SavedTag(
        label = label, family = TagFamily.MIFARE_CLASSIC, frequency = TagFrequency.HF_13_56,
        title = "t", summaryBadge = "b", uidOrId = "01020304"
    )

    @Test fun anEntryThatCannotBeWrittenBackDoesNotEmptyTheWallet() {
        val store = TagWalletStore(prefs)
        for (odd in listOf("{\"n\":1e999}", "7", "\"text\"", "[1]", "null")) {
            prefs.edit().clear().putString("saved_tag_wallet", "[$odd]").commit()
            store.save(listOf(tag("kept")))
            assertEquals(odd, listOf("kept"), store.load().map { it.label })
            val stored = prefs.all.values.joinToString("\n")
            assertTrue("$odd -> $stored", stored.contains(odd.removePrefix("{").removeSuffix("}").removeSurrounding("\"")))
        }
    }

    @Test fun oneBadMacroDoesNotCostTheOthers() {
        prefs.edit().putString("terminal_macros_v1", "[{\"id\":\"1\",\"label\":\"a\",\"command\":\"hw ping\"},7]").commit()
        assertEquals(listOf("a"), TerminalMacroStore(prefs).load().map { it.label })
    }

    @Test fun mutatedStoresNeverThrow() {
        TagWalletStore(prefs).save(listOf(tag("a"), tag("b")))
        History(prefs).save(listOf(Report(TestKind.LINK, "d", "s", listOf("a" to "b"), listOf(1))))
        TerminalMacroStore(prefs).save(listOf(TerminalMacro("1", "l", "c")))
        CommandHistory(prefs).record("hw ping")
        val file = File(root, "rules.json")
        AutomationRuleStore(file).save(listOf(rule("x")))
        val keys = listOf("saved_tag_wallet", "reports", "terminal_macros_v1", "cmd_history")
        val seeds = keys.map { prefs.getString(it, "")!!.toByteArray() } + file.readBytes() +
            "[{\"kind\":\"LINK\",\"time\":1e999}]".toByteArray()
        fuzz(1500, 16, seeds) { bytes ->
            val text = String(bytes, Charsets.UTF_8)
            prefs.edit().clear().apply { keys.forEach { putString(it, text) } }.commit()
            file.writeText(text)
            TagWalletStore(prefs).run { save(load() + tag("z")); assertTrue(load().any { it.label == "z" }) }
            History(prefs).run { save(load()) }
            TerminalMacroStore(prefs).run { save(load()) }
            CommandHistory(prefs).run { older(""); record("hw ping") }
            AutomationRuleStore(file).run { save(load() + rule("z")); assertTrue(load().any { it.label == "z" }) }
        }
    }
}
