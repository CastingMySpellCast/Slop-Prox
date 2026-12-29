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
}
