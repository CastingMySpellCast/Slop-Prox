package dev.proxmark.pocket.tools

import dev.proxmark.pocket.PhoneNfcScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondPassTest {
    private val source = DetectedTag(
        TagFamily.MIFARE_CLASSIC, TagFrequency.HF_13_56, "MIFARE Classic 1K", "UID 04A1B2C3", "04A1B2C3",
        mifareSizeFlag = "--1k"
    )

    @Test fun afterADumpTheNextThingIsToCheckWhatTheBlankIs() {
        val steps = WorkflowContext(
            detectedTag = source, lastDumpFile = "hf-mf-04A1B2C3-dump.bin", lastKeyFile = "hf-mf-04A1B2C3-key.bin",
            lastHfDump = HfDumpArtifact(source.family, source.title, source.uidOrId, "hf-mf-04A1B2C3-dump.bin",
                "hf-mf-04A1B2C3-key.bin", "--1k")
        ).nextSteps()
        val primary = steps.filter { it.isPrimary }
        assertEquals(listOf("hf mf info"), primary.map { it.command })
        assertFalse(primary.single().isDestructive)
        assertTrue(primary.single().placementPrompt!!.contains("blank"))
        // every way of writing stays on offer
        assertTrue(steps.map { it.id }.containsAll(listOf("mf_step2_cload", "mf_step2_restore", "mf_step2_gload")))
    }

    @Test fun aChipKnownOnlyByItsFamilyIsNeverTheSameCard() {
        val chip = DetectedTag(
            TagFamily.EM4X05, TagFrequency.LF_125, "EM4x05 chip", "No ID read", "EM4x05", chipset = "EM4x05"
        )
        val dumped = WorkflowContext(detectedTag = chip, lastDumpFile = "lf-4x05-dump.bin")
        val again = TagWorkflowEngine.ingest(dumped, "lf search", "[+] Chipset... EM4x05 / EM4x69\n")
        assertNotNull(again.detectedTag)
        assertNull(again.lastDumpFile)
    }

    @Test fun aSecureCardIsSaidToBeImpossibleToCopy() {
        fun tag(family: TagFamily, sak: String? = null) = DetectedTag(
            family, TagFrequency.HF_13_56, family.label, "UID 04112233", "04112233",
            fields = listOfNotNull(sak?.let { "SAK" to it })
        )
        assertNotNull(TagWorkflowEngine.cannotBeCopied(tag(TagFamily.DESFIRE)))
        assertNotNull(TagWorkflowEngine.cannotBeCopied(tag(TagFamily.ISO14443A_OTHER, "20")))
        assertNull(TagWorkflowEngine.cannotBeCopied(tag(TagFamily.ISO14443A_OTHER, "00")))
        assertNull(TagWorkflowEngine.cannotBeCopied(source))
    }

    @Test fun aWifiTagShowsTheNetworkButNeverThePassword() {
        fun attribute(type: Int, value: ByteArray) = byteArrayOf(
            (type shr 8).toByte(), type.toByte(), (value.size shr 8).toByte(), value.size.toByte()
        ) + value
        val payload = attribute(0x100E,
            attribute(0x1045, "HomeNet".toByteArray()) + attribute(0x1027, "hunter2secret".toByteArray()))
        val text = PhoneNfcScanner.decodeNdefPayload(
            android.nfc.NdefRecord.TNF_MIME_MEDIA, "application/vnd.wfa.wsc".toByteArray(), payload
        )!!
        assertTrue(text, "HomeNet" in text)
        assertFalse(text, "hunter2" in text)
    }

    @Test fun anEv1DumpIsNotOfferedToAWriteThatRefusesIt() {
        val ctx = TagWorkflowEngine.ingest(
            TagWorkflowEngine.ingest(
                WorkflowContext(), "hf 14a info",
                "[+]  UID: 04 A1 B2 C3\n[+] ATQA: 00 04\n[+]  SAK: 08 [2]\n[+]    MIFARE Classic 1K"
            ),
            "hf mf autopwn",
            "[+] Saved 1152 bytes to binary file `/pm3/hf-mf-04A1B2C3-dump.bin`\n" +
                "[+] Found keys have been dumped to `/pm3/hf-mf-04A1B2C3-key.bin`"
        )
        val commands = TagWorkflowEngine.suggestNextSteps(ctx).map { it.command }
        assertTrue(commands.toString(), commands.none { it.startsWith("hf mf cload") })
        assertTrue(commands.toString(), commands.any { it.startsWith("hf mf gload --1k+ ") })
        assertTrue(commands.toString(), commands.any { it.startsWith("hf mf eload --2k -q 72 ") })
    }

    @Test fun theKeysOfARestoreOfAnEditedCopyAreNotTakenForTheCards() {
        val dir = kotlin.io.path.createTempDirectory("keys").toFile()
        try {
            fun file(name: String, size: Int, age: Long) = java.io.File(dir, name).apply {
                writeBytes(ByteArray(size))
                setLastModified(System.currentTimeMillis() - age)
            }
            file("hf-mf-04A1B2C3-dump.bin", 1024, 20_000)
            val own = file("hf-mf-04A1B2C3-key.bin", 192, 10_000)
            file("hf-mf-04A1B2C3-dump_edited-restore-key.bin", 192, 0)
            assertEquals(own.name, SmartKeyring.findExistingVaultCard(dir, "04A1B2C3")?.keyFile?.name)
        } finally {
            dir.deleteRecursively()
        }
    }
}
