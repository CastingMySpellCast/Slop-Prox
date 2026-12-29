package dev.proxmark.pocket.tools

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Faults found by review in parsing, the vault and the dump formats; each case failed before its fix. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReviewFindingsTest {
    private val root: File = Files.createTempDirectory("pm3-review-").toFile()
    private val vault = CardVault(root)

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun file(name: String, bytes: ByteArray) = File(root, name).apply { writeBytes(bytes) }
    private fun file(name: String, text: String) = file(name, text.toByteArray())

    /** A MIFARE Classic 1K image with transport access bits and [key] as both keys of every sector. */
    private fun classic(key: Byte = -1): ByteArray {
        val bytes = ByteArray(1024)
        byteArrayOf(0x04, 0x11, 0x22, 0x33, 0x04, 0x08, 0x04, 0x00).copyInto(bytes)
        val trailer = byteArrayOf(key, key, key, key, key, key, -1, 7, -128, 105, key, key, key, key, key, key)
        for (sector in 0 until 16) trailer.copyInto(bytes, (sector * 4 + 3) * 16)
        return bytes
    }

    private fun action(file: File, id: String): Pair<VaultFile, VaultAction> {
        val vaultFile = vault.open(file).vaultFile
        return vaultFile to VaultActions.forFile(vaultFile).single { it.id == id }
    }

    private fun command(file: File, id: String, values: Map<String, String> = emptyMap()): String? {
        val (vaultFile, action) = action(file, id)
        return VaultActions.prepare(vaultFile, action, action.defaults + values)
    }

    // parsers-1
    @Test fun aSavedJablotronTagIsRepairedFromItsFrame() {
        val store = TagWalletStore(RuntimeEnvironment.getApplication().getSharedPreferences("wallet", 0))
        val tag = TagParser.parseTag("[+] Jablotron - Card: 1b669, Raw: FFFF00001122335C")!!
        val saved = SavedTag.fromWorkflow(WorkflowContext(detectedTag = tag), "door")!!
        store.save(listOf(saved.copy(cloneCommand = "lf jablotron clone --cn 01B669", simCommand = "lf jablotron sim --cn 01B669")))
        assertEquals("lf jablotron clone --cn 0000112233", store.load().single().cloneCommand)
        assertEquals("lf jablotron sim --cn 0000112233", store.load().single().simCommand)
    }

    // dump-formats-1 = vault-3
    @Test fun theClientIsNotGivenAFlipperFileWithUnreadBytes() {
        val text = DumpInterop.toFlipperNfc(classic(), unknown = (48 until 54).toSet())!!
        val nfc = file("card.nfc", text)
        val vaultFile = vault.open(nfc).vaultFile
        assertTrue(VaultActions.blockedReason(vaultFile)!!.contains("save it as JSON"))
        assertEquals(emptyList<VaultAction>(), VaultActions.forFile(vaultFile))
        // a complete file still goes to the client as it is
        assertNull(VaultActions.blockedReason(vault.open(file("full.nfc", DumpInterop.toFlipperNfc(classic())!!)).vaultFile))
    }

    // vault-2
    @Test fun restorePreselectsAKeyFileOnlyWhenItsKeysAreTheDumps() {
        val old = file("hf-mf-04112233-key.bin", VaultActions.keyFileFromDump(classic())!!)
        val edited = file("hf-mf-04112233-dump.bin", classic(0x11))
        assertEquals(VaultActions.KEYS_FROM_DUMP, action(edited, "restore").second.defaults["keys"])
        // the card's own dump still picks it
        val same = file("hf-mf-04112233-dump-2.bin", classic())
        assertEquals(old.absolutePath, action(same, "restore").second.defaults["keys"])
    }

    // vault-1
    @Test fun theKeyTableOfARestoreIsNotTakenForADump() {
        val dump = file("hf-mf-04112233-dump.bin", classic(0x11))
        val command = command(dump, "restore", mapOf("keys" to VaultActions.KEYS_FROM_DUMP))!!
        val keys = File(Regex("""-k (\S+)""").find(command)!!.groupValues[1])
        assertEquals(DumpKind.MIFARE_KEY_FILE, DumpType.identify(keys).kind)
        // as written by earlier versions
        val earlier = file("hf-mf-04112233-dump-key.bin", keys.readBytes())
        assertEquals(DumpKind.MIFARE_KEY_FILE, DumpType.identify(earlier).kind)
    }
}
