package dev.proxmark.pocket.passport

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PassportReviewTest {
    private val root: File = Files.createTempDirectory("passport-review-").toFile()
    private val user = File(root, "user").apply { mkdirs() }

    @After fun tearDown() {
        root.deleteRecursively()
    }

    /** What `hf emrtd dump` in the terminal leaves: a second dump takes -001 names. */
    private fun terminalDump(files: Map<String, ByteArray>, suffix: String, time: Long) {
        var at = time
        for (name in listOf("EF_CardAccess", "EF_COM", "EF_DG1", "EF_DG2", "EF_DG11", "EF_SOD")) {
            val data = files[name] ?: continue
            File(user, "$name$suffix.bin").apply { writeBytes(data) }.setLastModified(at)
            at += 1_000
        }
    }

    private fun anna() = SyntheticPassport.files()
    private fun bert() = SyntheticPassport.files().toMutableMap().apply {
        put("EF_DG1", getValue("EF_DG1").toString(Charsets.ISO_8859_1).replace("ERIKSSON", "SVENSSON")
            .toByteArray(Charsets.ISO_8859_1))
        remove("EF_DG11")
    }

    @Test fun twoTerminalDumpsAreTwoPassports() {
        val store = PassportStore(user)
        // the first has no EF_DG11, so that of the second is written without a suffix
        terminalDump(bert(), "", 1_000_000)
        val second = anna()
        var at = 2_000_000L
        for (name in listOf("EF_COM", "EF_DG1", "EF_DG2", "EF_DG11", "EF_SOD")) {
            val suffix = if (name == "EF_DG11") "" else "-001"
            File(user, "$name$suffix.bin").apply { writeBytes(second.getValue(name)) }.setLastModified(at)
            at += 1_000
        }
        val dumps = store.dumps()
        assertEquals(2, dumps.size)
        val records = dumps.map { PassportRecord.load(it) }
        assertEquals(listOf("ERIKSSON", "SVENSSON"), records.map { it.mrz?.surname }.sortedBy { it })
        val bertRecord = records.single { it.mrz?.surname == "SVENSSON" }
        assertFalse(bertRecord.has("EF_DG11"))
        assertTrue(records.single { it.mrz?.surname == "ERIKSSON" }.has("EF_DG11"))

        // deleting one leaves the other, whichever goes first
        val annaDump = dumps[records.indexOfFirst { it.mrz?.surname == "ERIKSSON" }]
        assertTrue(store.delete(annaDump).isEmpty())
        val left = store.dumps()
        assertEquals(1, left.size)
        assertEquals("SVENSSON", PassportRecord.load(left.single()).mrz?.surname)
        assertTrue(user.list()!!.none { it.startsWith("EF_DG11") })
        assertTrue(store.delete(left.single()).isEmpty())
        assertTrue(store.dumps().isEmpty())
    }

    @Test fun aReadThatLostDataGroupsSaysSo() {
        val missing = anna().toMutableMap().apply { remove("EF_DG2"); remove("EF_SOD") }
        val record = PassportRecord.load(SyntheticPassport.write(File(root, "dump"), missing))
        assertTrue(record.warnings.toString(), record.warnings.any { "DG2" in it && "not read" in it })
        assertTrue(record.warnings.toString(), record.warnings.any { "EF_SOD" in it })
        // fingerprints are locked away from everyone, their absence is no loss
        assertFalse(record.warnings.any { "DG3" in it })
        val whole = PassportRecord.load(SyntheticPassport.write(File(root, "whole")))
        assertTrue(whole.warnings.toString(), whole.warnings.isEmpty())
    }

    @Test fun aLostFileInTheClientOutputIsAnError() {
        fun title(line: String) = PassportErrors.classify(
            listOf("[=] External authentication with BAC successful", "[=] Read EF_COM, len 24", line))?.title
        assertEquals("Part of the chip was not read", title("[!!] Failed to read 0102"))
        assertEquals("Part of the chip was not read", title("[-] Failed to read EF_SOD"))
        assertEquals(null, title("[!!] Failed to read 0103"))
    }

    @Test fun aLeftoverLine2DoesNotOverrideTheTypedFields() {
        val both = PassportKey("L898902C3", "740812", "120415", line2 = SyntheticPassport.LINE2)
        assertNotNull(both.problem())
    }

    @Test fun aKeyIdIsNotAVersion() {
        // ChipAuthenticationPublicKeyInfo: the protocol, the key, then the key's id
        val oid = byteArrayOf(4, 0, 0x7F, 0, 7, 2, 2, 1, 2)
        val member = SyntheticPassport.tlv(0x30, SyntheticPassport.tlv(0x06, oid), SyntheticPassport.tlv(0x30, byteArrayOf()),
            SyntheticPassport.tlv(0x02, byteArrayOf(5)))
        val line = SecurityInfos.describe(SyntheticPassport.tlv(0x31, member)).single()
        assertEquals("Chip Authentication public key (ECDH) · key 5", line)
    }
}
