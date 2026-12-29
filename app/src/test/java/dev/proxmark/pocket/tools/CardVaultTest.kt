package dev.proxmark.pocket.tools

import android.content.Context
import android.os.Looper
import dev.proxmark.pocket.cards.CardsModel
import dev.proxmark.pocket.nativebridge.Pm3Resources
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CardVaultTest {
    private val outside: File = Files.createTempDirectory("pm3-outside-").toFile()
    private val root: File = Files.createTempDirectory("pm3-vault-").toFile()
    private val vault = CardVault(root)

    @After
    fun tearDown() {
        root.deleteRecursively()
        outside.deleteRecursively()
    }

    private fun file(name: String, bytes: ByteArray) =
        File(root, name).apply { parentFile!!.mkdirs(); writeBytes(bytes) }

    private fun file(name: String, text: String) = file(name, text.toByteArray())

    @Test
    fun numberedNamesUseAsciiDigitsInAnyLanguage() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            file("dump.bin", "x")
            assertEquals("dump-001.bin", SafeFiles.uniqueFile(root, "dump.bin").name)
        } finally {
            Locale.setDefault(before)
        }
    }

    /** A MIFARE Classic 1K with the given Key A in every trailer. */
    private fun classic(keyA: Byte): ByteArray {
        val bytes = ByteArray(1024)
        byteArrayOf(0x04, 0x11, 0x22, 0x33, 0x04, 0x08, 0x04, 0x00).copyInto(bytes)
        for (sector in 0 until 16) {
            val trailer = (sector * 4 + 3) * 16
            for (i in 0 until 6) bytes[trailer + i] = keyA
            byteArrayOf(-1, 7, -128, 105).copyInto(bytes, trailer + 6)
            for (i in 10 until 16) bytes[trailer + i] = -1
        }
        return bytes
    }

    // Keys

    @Test
    fun aDictionaryIsNotTakenForAKeyFile() {
        fun keyFile(output: String) = TagParser.extractSavedArtifacts(output).second
        assertNull(keyFile("[+] loaded 1420 keys from dictionary file `/x/dictionaries/mfc_default_keys.dic`"))
        assertNull(keyFile("[=] loaded decryption key from iclass_decryptionkey.bin"))
        assertEquals(
            "/x/.proxmark3/hf-mf-AABBCCDD-key-001.bin",
            keyFile("[+] Found keys have been dumped to `/x/.proxmark3/hf-mf-AABBCCDD-key-001.bin`")
        )
        assertEquals("hf-mf-AABBCCDD-key.bin", keyFile("[+] Saved 192 bytes to binary file `hf-mf-AABBCCDD-key.bin`"))
    }

    @Test
    fun keysAreNotHarvestedFromOtherFamiliesAndAUsersDictionaryIsKept() {
        SmartKeyring.clearCacheForTest()
        file("hf-legic-01020304-dump.bin", classic(0x5A))
        file("hf-mf-04112233-dump.bin", classic(0x6B))
        val mine = file("dictionaries/${SmartKeyring.SMART_DICT_NAME}.dic", "# my own list\nC0FFEEC0FFEE\n")

        val built = SmartKeyring.buildSmartDictionary(root)
        val keys = KeyDictionaryStore.read(built.file).keys

        assertTrue("6B6B6B6B6B6B" in keys)
        assertFalse("A LEGIC dump was read as MIFARE", "5A5A5A5A5A5A" in keys)
        assertTrue("C0FFEEC0FFEE" in keys)
        val kept = File(mine.parentFile, "${SmartKeyring.SMART_DICT_NAME}-user.dic")
        assertEquals("# my own list\nC0FFEEC0FFEE\n", kept.readText())
        // A rebuild replaces only what it generated itself.
        SmartKeyring.clearCacheForTest()
        SmartKeyring.buildSmartDictionary(root)
        assertFalse(File(mine.parentFile, "${SmartKeyring.SMART_DICT_NAME}-user-001.dic").exists())

        assertEquals(emptyList<String>(), DumpInterop.extractKeysFromFile(File(root, "hf-legic-01020304-dump.bin")))
    }

    @Test
    fun aKnownCardIsNeverAKeyOrNonceFileAndCompleteBeatsPartial() {
        file("hf-mf-04112233-dump.bin", classic(1)).setLastModified(1_000)
        file("hf-mf-04112233-phone-partial.json", """{"FileType":"mfc v2","blocks":{}}""").setLastModified(5_000)
        file("hf-mf-04112233-key-001.bin", ByteArray(192) { -1 }).setLastModified(9_000)
        file("hf-mf-04112233-nonces.bin", ByteArray(64)).setLastModified(9_000)

        val known = SmartKeyring.findExistingVaultCard(root, "04 11 22 33")!!
        assertEquals("hf-mf-04112233-dump.bin", known.dumpFile.name)
        assertEquals("hf-mf-04112233-key-001.bin", known.keyFile?.name)
    }

    @Test
    fun aKnownCardIsMatchedByItsWholeUidAndARandomIdMatchesNothing() {
        // a 4 byte UID is the start of this 7 byte one, which is another card
        file("hf-mfu-04112233445566-dump.bin", ByteArray(64))
        assertNull(SmartKeyring.findExistingVaultCard(root, "04112233"))
        // a random ID is new at each scan: a file saved under it may be any card's
        file("hf-mf-08112233-dump.bin", classic(1))
        assertNull(SmartKeyring.findExistingVaultCard(root, "08112233"))
    }

    @Test
    fun aKnownCardSaysWhenItsSavedDumpsDisagree() {
        file("hf-mf-04112233-dump.bin", classic(1)).setLastModified(1_000)
        file("hf-mf-04112233-dump-001.bin", classic(1)).setLastModified(2_000)
        file("hf-mf-04112233-phone-partial.json", """{"FileType":"mfc v2","blocks":{}}""").setLastModified(3_000)
        assertFalse(SmartKeyring.findExistingVaultCard(root, "04112233")!!.differs)

        file("hf-mf-04112233-dump-002.bin", classic(1).also { it[64] = 9 }).setLastModified(9_000)
        val known = SmartKeyring.findExistingVaultCard(root, "04112233")!!
        assertEquals("hf-mf-04112233-dump-002.bin", known.dumpFile.name)
        assertTrue(known.differs)
    }

    @Test
    fun whatWasReadIsOfferedBeforeAnEditedCopy() {
        file("hf-mf-04112233-dump.bin", classic(1)).setLastModified(1_000)
        file("hf-mf-04112233-dump_edited.bin", classic(1)).setLastModified(9_000)
        assertEquals("hf-mf-04112233-dump.bin", SmartKeyring.findExistingVaultCard(root, "04112233")!!.dumpFile.name)
    }

    @Test
    fun analysisFollowsTheIdentifiedType() {
        assertNull(DumpIntelligence.analyzeFile(file("hf-legic-01020304-dump.bin", classic(1))))
        assertNull("Only the length says MIFARE", DumpIntelligence.analyzeFile(file("card.bin", ByteArray(1024))))
        assertEquals(16, DumpIntelligence.analyzeFile(file("hf-mf-04112233-dump.bin", classic(1)))!!.totalSectors)
    }

    @Test
    fun theLengthOfAnUnnamedBinaryProvesNothing() {
        // 192 bytes is an Ultralight C and also a MIFARE 1K key file; 32 bytes a T5577 page and also a Hitag 2.
        for (size in listOf(192, 540, 32)) {
            val unnamed = file("card$size.bin", ByteArray(size) { -1 })
            assertNull("$size", DumpDocument.load(unnamed))
            assertNull("$size", vault.open(unnamed).structured)
        }
        // A JSON file holds a card even when it does not say which.
        val rows = (0 until 45).joinToString(",") { "\"$it\":\"04112233\"" }
        assertEquals(DumpKind.MIFARE_ULTRALIGHT, DumpDocument.load(file("x.json", """{"blocks":{$rows}}"""))!!.kind)
    }

    @Test
    fun onlyIdentifiedDumpsAreOfferedToThePhone() {
        file("hf-mf-04112233-dump.bin", classic(1)).setLastModified(2_000)
        file("unnamed.bin", ByteArray(1024)).setLastModified(3_000)
        file("hf-mf-04112233-key.bin", ByteArray(192) { -1 })
        file("hf-legic-01020304-dump.bin", classic(2))
        val rows = (0 until 64).joinToString(",") { "\"$it\":\"${if (it == 1) "??".repeat(16) else "00".repeat(16)}\"" }
        file("hf-mf-AABBCCDD-dump.json", """{"FileType":"mfc v2","blocks":{$rows}}""").setLastModified(1_000)

        val sources = vault.writeSources(DumpKind.MIFARE_CLASSIC)
        assertEquals(listOf("hf-mf-04112233-dump.bin", "hf-mf-AABBCCDD-dump.json"), sources.map { it.file.name })
        assertEquals((16 until 32).toSet(), sources[1].document.unknown)
        assertEquals(emptyList<WriteSource>(), vault.writeSources(DumpKind.MIFARE_ULTRALIGHT))
    }

    @Test
    fun aPartlyReadUltralightStillConverts() {
        val header = ByteArray(56).also { it[11] = 22 }
        val pages = ByteArray(92)
        byteArrayOf(0x04, 0x11, 0x22, 0xBF.toByte(), 0x33, 0x44, 0x55, 0x66, 0x44).copyInto(pages)
        val partial = file("hf-mfu-04112233445566-phone-partial.bin", header + pages)
        val document = vault.open(partial).document!!
        for (format in document.formats) {
            assertNotNull(format.label, document.export(format))
        }
        val json = JSONObject(vault.save(partial, document, DumpExportFormat.ICEMAN_JSON, false).readText())
        assertEquals("mfu", json.getString("FileType"))
        assertEquals(23, json.getJSONObject("blocks").length())
    }

    @Test
    fun theWalletDropsNothing() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("wallet-test", Context.MODE_PRIVATE)
        val store = TagWalletStore(prefs)
        fun tag(number: Int) = SavedTag(
            id = "id$number", label = "Tag $number", family = TagFamily.EM410X, frequency = TagFrequency.LF_125,
            title = "EM410x", summaryBadge = "", uidOrId = "$number"
        )
        store.save((1..150).map(::tag))
        assertEquals(150, store.load().size)

        // An entry from a newer version survives a save by this one.
        val stored = JSONArray(prefs.getString("saved_tag_wallet", "[]"))
        stored.put(JSONObject().put("id", "future").put("family", "SOMETHING_NEW"))
        prefs.edit().putString("saved_tag_wallet", stored.toString()).commit()
        store.save(store.load().drop(1))
        assertEquals(149, store.load().size)
        assertTrue("SOMETHING_NEW" in prefs.getString("saved_tag_wallet", "")!!)

        prefs.edit().putString("saved_tag_wallet", "not json").commit()
        store.save(listOf(tag(1)))
        assertEquals("not json", prefs.getString("saved_tag_wallet_unreadable", null))
    }

    @Test
    fun theWalletKeepsWhatIsKnownAboutTheCard() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("wallet-flags", Context.MODE_PRIVATE)
        val card = SavedTag(
            id = "t55", label = "Fob", family = TagFamily.T55XX, frequency = TagFrequency.LF_125,
            title = "T55xx", summaryBadge = "", uidOrId = "000880E0",
            magicType = MagicCardType.GEN2_CUID, passwordLocked = true, t55xxPassword = "51243648"
        )
        TagWalletStore(prefs).save(listOf(card))
        val loaded = TagWalletStore(prefs).load().single().toDetectedTag()
        assertEquals(MagicCardType.GEN2_CUID, loaded.magicType)
        assertTrue(loaded.passwordLocked)
        assertEquals("51243648", loaded.t55xxPassword)
    }

    @Test
    fun keyFilesOfOtherFamiliesAreNotOfferedAsTheCardsDump() {
        val folder = Files.createTempDirectory("vault-lookup").toFile()
        try {
            File(folder, "hf-mfp-04AABBCCDDEEFF-key.json").writeText("""{"FileType":"mfpkeys"}""")
            File(folder, "hf-mfdes-04AABBCCDDEEFF-key.json").writeText("""{"FileType":"mfdes"}""")
            File(folder, "hf-iclass-04AABBCCDDEEFF-key.bin").writeBytes(ByteArray(8))
            assertNull(SmartKeyring.findExistingVaultCard(folder, "04AABBCCDDEEFF"))
        } finally {
            folder.deleteRecursively()
        }
    }

    // Saving

    @Test
    fun savingNeverReplacesTheSourceAndKeepsTheUltralightMetadata() {
        val blocks = (0 until 45).joinToString(",") { "\"$it\":\"00000000\"" }
        val signature = "11".repeat(32)
        val text = """{"FileType":"mfu","Card":{"UID":"04112233445566","Version":"0004040201000F03",""" +
            """"Signature":"$signature","Counter0":"010000","Tearing0":"BD"},"blocks":{$blocks},"Custom":"kept"}"""
        val source = file("hf-mfu-04112233445566-dump.json", text)
        val document = vault.open(source).document!!
        val edited = document.edited(document.bytes.copyOf().also { it[16] = 0x42 }, 16..16)

        val copy = vault.save(source, edited, DumpExportFormat.ICEMAN_JSON, edited = true)
        assertEquals("hf-mfu-04112233445566-dump_edited.json", copy.name)
        val again = vault.save(source, edited, DumpExportFormat.ICEMAN_JSON, edited = true)
        assertEquals("hf-mfu-04112233445566-dump_edited-001.json", again.name)
        assertEquals(text, source.readText())
        val saved = JSONObject(copy.readText())
        assertEquals("kept", saved.getString("Custom"))
        assertEquals(signature, saved.getJSONObject("Card").getString("Signature"))
        assertEquals("42000000", saved.getJSONObject("blocks").getString("4"))

        // The binary form carries the client's header, with the signature and counter in it.
        val binary = vault.save(source, document, DumpExportFormat.BIN, edited = false).readBytes()
        assertEquals(56 + 180, binary.size)
        assertEquals(0x11, binary[12].toInt())
        assertEquals(1, binary[44].toInt())
    }

    @Test
    fun unreadBytesStayMarkedOrNameTheCopyPartial() {
        val rows = (0 until 64).joinToString(",") { block ->
            val data = when {
                block == 1 -> "??".repeat(16)
                block % 4 == 3 -> "FFFFFFFFFFFFFF078069FFFFFFFFFFFF"
                else -> "00".repeat(16)
            }
            "\"$block\":\"$data\""
        }
        val source = file("hf-mf-AABBCCDD-dump.json", """{"FileType":"mfc v2","blocks":{$rows}}""")
        val document = vault.open(source).document!!
        assertEquals((16 until 32).toSet(), document.unknown)

        val json = vault.save(source, document, DumpExportFormat.ICEMAN_JSON, edited = false)
        assertEquals("??".repeat(16), JSONObject(json.readText()).getJSONObject("blocks").getString("1"))
        assertEquals(document.unknown, vault.open(json).document!!.unknown)
        assertEquals("hf-mf-AABBCCDD-dump-partial.bin", vault.save(source, document, DumpExportFormat.BIN, false).name)
    }

    // Files

    @Test
    fun filesStayInsideTheVaultAndAreNeverOverwritten() {
        val first = vault.import("", "my card.bin", ByteArray(4) { 1 })
        assertEquals("my_card.bin", first.name)
        val second = vault.import("", "my card.bin", ByteArray(4) { 2 })
        assertEquals("my_card-001.bin", second.name)
        assertArrayEquals(ByteArray(4) { 1 }, first.readBytes())
        assertEquals("hidden.bin", vault.import("", "..hidden.bin", ByteArray(1)).name)
        assertTrue(runCatching { vault.import("../", "x.bin", ByteArray(1)) }.exceptionOrNull() is IOException)

        // The extension stays, and a taken name is numbered instead of replaced.
        val renamed = vault.rename(second, "my_card")
        assertEquals("my_card-001.bin", renamed.name)
        assertArrayEquals(ByteArray(4) { 1 }, first.readBytes())
        assertEquals("door.bin", vault.rename(renamed, "door").name)
        assertEquals("my_card-001.bin", vault.rename(File(root, "door.bin"), "my_card.bin").name)
        assertEquals("semi_colon.bin", vault.rename(File(root, "my_card-001.bin"), "semi;colon").name)

        val secret = File(outside, "secret.bin").apply { writeBytes(ByteArray(1)) }
        assertFalse(vault.delete(secret))
        assertFalse(vault.delete(root))
        val folder = File(root, "folder").apply { mkdirs() }
        Files.createSymbolicLink(File(folder, "link").toPath(), outside.toPath())
        assertTrue(vault.delete(folder))
        assertFalse(folder.exists())
        assertTrue("A link took its target with it", secret.exists())
    }

    @Test
    fun comparisonsSkipKeyFilesAndReportUnreadBytes() {
        val dump = file("hf-mf-04112233-dump.bin", classic(1))
        val other = file("hf-mf-04112234-dump.bin", classic(2))
        file("hf-mf-04112233-key.bin", ByteArray(192))
        file(".bundled-dictionaries.json", """{"mfc_default_keys.dic":"0"}""".toByteArray())
        assertEquals(listOf(other.name), vault.comparisonCandidates(dump).map { it.name })
        val comparison = vault.compare(dump, other)!!
        assertEquals(16 * 6, comparison.diff.differingBytes)
        assertEquals(emptySet<Int>(), comparison.unknownA)
    }

    @Test
    fun theAppsOwnHiddenFilesAreNotOfferedAsSavedDumps() {
        val application = RuntimeEnvironment.getApplication()
        val directory = Pm3Resources.pm3Dir(application).apply { deleteRecursively(); mkdirs() }
        File(directory, "hf-mf-04112233-dump.bin").writeBytes(classic(1))
        File(directory, ".bundled-dictionaries.json").writeText("""{"mfc_default_keys.dic":"0"}""")
        assertEquals(listOf("hf-mf-04112233-dump.bin"), Pm3Resources.listDumps(application))
    }

    @Test
    fun openingGivesTheActionsWhatTheyNeed() {
        val dump = file("hf-mf-04112233-dump.bin", classic(1))
        file("hf-mf-04112233-key.bin", ByteArray(192) { -1 })
        val detail = vault.open(dump)
        assertEquals(listOf("hf-mf-04112233-key.bin"), detail.vaultFile.keyFiles.map { it.name })
        assertNotNull(detail.structured)
        assertNotNull(detail.document)

        val dictionary = vault.createDictionary("site", "A0A1A2A3A4A5\n51243648")
        assertEquals(setOf(4, 6), vault.open(dictionary).vaultFile.keyLengths)
        assertTrue(runCatching { vault.createDictionary("site") }.isFailure)
        assertEquals(1, vault.addKeysFrom(file("hf-mf-04112299-key.bin", ByteArray(192) { 7 }), "site"))
        assertEquals(
            listOf("A0A1A2A3A4A5", "51243648", "070707070707"),
            KeyDictionaryStore.read(dictionary).keys
        )
        // one already there is added to, whatever its name has in it
        val other = File(dictionary.parentFile, "site (old).dic").apply { writeText("") }
        assertEquals(1, vault.addKeysFrom(file("hf-mf-04112298-key.bin", ByteArray(192) { 8 }), other.nameWithoutExtension))
        assertEquals(listOf("080808080808"), KeyDictionaryStore.read(other).keys)
    }

    @Test
    fun theCardsModelWorksOffTheMainThreadAndReportsWhatHappened() {
        val application = RuntimeEnvironment.getApplication()
        val directory = Pm3Resources.pm3Dir(application).apply { deleteRecursively(); mkdirs() }
        File(directory, "hf-mf-04112233-dump.bin").writeBytes(classic(1))
        val model = CardsModel(application)
        fun await(job: kotlinx.coroutines.Job) {
            val deadline = System.currentTimeMillis() + 10_000
            while (!job.isCompleted && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue("The model did not finish", job.isCompleted)
        }

        await(model.refresh())
        assertEquals(listOf("hf-mf-04112233-dump.bin"), model.entries.map { it.file.name })
        await(model.open(model.entries.single().file))
        assertEquals(DumpKind.MIFARE_CLASSIC, model.detail!!.identity.kind)

        val commands = mutableListOf<String>()
        val view = VaultActions.forFile(model.detail!!.vaultFile).first { it.id == "view" }
        await(model.run(view, view.defaults) { commands += it })
        assertTrue(commands.single().startsWith("hf mf view -f "))

        await(model.createDictionary("site", ""))
        await(model.createDictionary("site", ""))
        assertTrue(model.message!!, model.message!!.contains("already exists"))

        await(model.delete(model.detail!!.file))
        assertNull(model.detail)
        assertEquals(listOf("dictionaries"), model.entries.map { it.file.name })
    }
}
