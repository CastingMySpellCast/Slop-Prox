package dev.proxmark.pocket

import android.content.Context
import androidx.core.content.FileProvider
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.terminal.TerminalLineBuffer
import dev.proxmark.pocket.tools.DeviceCapabilities
import dev.proxmark.pocket.tools.DumpInspector
import dev.proxmark.pocket.tools.SavedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagWalletStore
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.WorkflowContext
import java.io.File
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MobileUpgradesTest {

    @Test fun terminalLineBufferHandlesCrProgressOverwritesCsi2kAndRingCap() {
        val buf = TerminalLineBuffer(maxLines = 4)
        val esc = 27.toChar()

        // Upstream ui.c STYLE_VALUE prints trailing `\r`: reading must stay visible until next overwrite!
        buf.append("[=] Measuring LF antenna at 125.00 kHz\n")
        buf.append("[=] 23800 mV / 23 V / 24 Vmax   \r")
        assertEquals(2, buf.snapshot().size)
        assertTrue(buf.plainText().contains("23800 mV"))

        // Next progress update overwrites the same line in-place instead of appending a 3rd line.
        buf.append("\b${esc}[2K\r${esc}[32m[=]${esc}[0m 24580 mV / 24 V / 24 Vmax   \r")
        assertEquals(2, buf.snapshot().size)
        assertFalse(buf.plainText().contains("23800 mV"))
        assertTrue(buf.plainText().contains("24580 mV"))
        assertFalse(buf.plainText().contains('\b'))

        // Committing more lines enforces maxLines ring cap cleanly.
        buf.append("\nline3\nline4\nline5\nline6\n")
        assertEquals(4, buf.snapshot().size)
        assertEquals("line3\nline4\nline5\nline6", buf.plainText())
    }

    @Test fun tagWalletPersistsRealTagsAcrossReloadsAndKeepsDemoSeparate() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences("wallet_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = TagWalletStore(prefs)

        val scanned = TagWorkflowEngine.ingest(
            WorkflowContext(),
            "auto",
            "[+] UID: 04 A1 B2 C3\n[+] ATQA: 00 04\n[+] SAK: 08\n[+] Prng detection: weak\n[+] MIFARE Classic 1K"
        ).let {
            TagWorkflowEngine.ingest(
                it,
                "hf mf autopwn --1k -f mfc_default_keys",
                "[+] Saved 192 bytes to binary file `hf-mf-04A1B2C3-key.bin`\n" +
                    "[+] Saved 1024 bytes to binary file `hf-mf-04A1B2C3-dump.bin`"
            )
        }

        val realSaved = SavedTag.fromWorkflow(scanned, label = "Office Badge", notes = "Front entrance", demo = false)!!
        val demoSaved = SavedTag.fromWorkflow(scanned, label = "Demo Card", notes = "", demo = true)!!
        store.save(listOf(demoSaved, realSaved))

        // Reload in fresh store instance: demo tag must be excluded, real tag fully restored.
        val reloaded = TagWalletStore(prefs).load()
        assertEquals(1, reloaded.size)
        assertEquals("Office Badge", reloaded[0].label)
        assertEquals("Front entrance", reloaded[0].notes)
        assertEquals(TagFamily.MIFARE_CLASSIC, reloaded[0].family)
        assertEquals("hf-mf-04A1B2C3-dump.bin", reloaded[0].dumpFile)
        assertEquals("hf-mf-04A1B2C3-key.bin", reloaded[0].keyFile)

        // Restoring saved tag back to WorkflowContext immediately offers Step 2 Clone/Restore commands!
        val restoredCtx = reloaded[0].toWorkflowContext(DeviceCapabilities(detected = true))
        val steps = restoredCtx.nextSteps()
        // the blank is checked first, since which write works depends on it
        assertEquals("hf mf info", steps.first().command)
        assertEquals("hf mf cload -f hf-mf-04A1B2C3-dump.bin", steps.first { it.id == "mf_step2_cload" }.command)
    }

    @Test fun dumpInspectorDecodesMifare1kBinaryAndEmlWithAccessBitValidation() {
        val dump = ByteArray(1024)
        // Block 0: 4-byte UID 04 A1 B2 C3, BCC = 04^A1^B2^C3 = D4, SAK = 08, ATQA = 04 00
        dump[0] = 0x04
        dump[1] = 0xA1.toByte()
        dump[2] = 0xB2.toByte()
        dump[3] = 0xC3.toByte()
        dump[4] = (0x04 xor 0xA1 xor 0xB2 xor 0xC3).toByte()
        dump[5] = 0x08
        dump[6] = 0x04
        dump[7] = 0x00

        // Sector 0 trailer (block 3, offset 48): factory transport FF 07 80 69, keys FFFFFFFFFFFF
        val s0 = 3 * 16
        for (i in 0 until 6) dump[s0 + i] = 0xFF.toByte()
        dump[s0 + 6] = 0xFF.toByte(); dump[s0 + 7] = 0x07; dump[s0 + 8] = 0x80.toByte(); dump[s0 + 9] = 0x69
        for (i in 10 until 16) dump[s0 + i] = 0xFF.toByte()

        // Sector 1 trailer (block 7, offset 112): MAD/NDEF access bits 78 77 88 00, KeyA A0A1A2A3A4A5
        val s1 = 7 * 16
        byteArrayOf(0xA0.toByte(), 0xA1.toByte(), 0xA2.toByte(), 0xA3.toByte(), 0xA4.toByte(), 0xA5.toByte())
            .copyInto(dump, s1)
        dump[s1 + 6] = 0x78; dump[s1 + 7] = 0x77; dump[s1 + 8] = 0x88.toByte(); dump[s1 + 9] = 0x00

        // Sector 2 trailer (block 11, offset 176): intentionally invalid access bits 00 00 00
        // (complement nibbles fail XOR == 0x0F check)

        val summary = DumpInspector.inspectBytes(dump)
        assertNotNull(summary)
        assertEquals(16, summary!!.sectors.size)
        assertEquals("04 A1 B2 C3", summary.uidHex)
        assertEquals(true, summary.bccValid)
        assertEquals("08", summary.sakHex)
        assertEquals("04 00", summary.atqaHex)

        assertTrue(summary.sectors[0].accessValid)
        assertEquals("FFFFFFFFFFFF", summary.sectors[0].keyA)
        assertTrue(summary.sectors[0].accessSummary.contains("Factory transport"))

        assertTrue(summary.sectors[1].accessValid)
        assertEquals("A0A1A2A3A4A5", summary.sectors[1].keyA)
        assertTrue(summary.sectors[1].accessSummary.contains("MAD/NDEF"))

        assertFalse(summary.sectors[2].accessValid)
        assertTrue(summary.sectors[2].accessSummary.contains("Invalid access bits"))

        // EML ASCII-hex representation parses identically
        val eml = (0 until 64).joinToString("\n") { blk ->
            (0 until 16).joinToString("") { b -> "%02X".format(dump[blk * 16 + b].toInt() and 0xFF) }
        }
        val emlBytes = DumpInspector.parseEmlBytes(eml)
        assertNotNull(emlBytes)
        assertEquals(1024, emlBytes!!.size)
        assertEquals("04 A1 B2 C3", DumpInspector.inspectBytes(emlBytes)!!.uidHex)

        // Unsupported size returns null
        assertNull(DumpInspector.inspectBytes(ByteArray(123)))
    }

    @Test fun tuneStreamParserReadsProgressLinesAndIgnoresThePlaceholderAndHwTune() {
        val esc = 27.toChar()
        // ui.c print_progress: value style, then mixed style
        val styleValue = "[=] 0 mV / 0 V / 71 Vmax   \r[=] 24580 mV / 24 V / 24 Vmax   \r"
        assertEquals(listOf(TuneReading(24580)), TuneStreamParser.extractReadings(styleValue))

        val styleMixed = "\b${esc}[2K\r[${esc}[33m=${esc}[0m] ${esc}[32m#####${esc}[0m [ 18420 mV / 18 V / 21 Vmax ]"
        assertEquals(listOf(TuneReading(18420)), TuneStreamParser.extractReadings(styleMixed))
        assertEquals(emptyList<TuneReading>(), TuneStreamParser.extractReadings("[=] 0 mV / 0 V / 65 Vmax\r"))

        // one measurement, not a live meter
        val hwTune = "[+] 125.00 kHz ........... 24.10 V\n[+] 13.56 MHz............. 18.42 V\n"
        assertEquals(emptyList<TuneReading>(), TuneStreamParser.extractReadings(hwTune))
        assertFalse(TuneStreamParser.isLiveTune("hw tune"))
    }

    @Test fun tuneCommandsAskForNumbersAndCouplingNeedsARealDrop() {
        assertEquals("lf tune --value", TuneStreamParser.withNumbers("lf tune"))
        assertEquals("hf tune -n 5 --value", TuneStreamParser.withNumbers("hf tune -n 5"))
        assertEquals("lf tune --mix", TuneStreamParser.withNumbers("lf tune --mix"))
        assertEquals("lf tune --bar", TuneStreamParser.withNumbers("lf tune --bar"))
        assertEquals("lf tune -h", TuneStreamParser.withNumbers("lf tune -h"))
        assertEquals("hf search", TuneStreamParser.withNumbers("hf search"))
        assertFalse(TuneStreamParser.isLiveTune("lf tune --bar"))

        // unloaded LF antenna around 30 V: noise is not a tag, a few volts are
        assertNull(TuneCoupling.of(latestMv = 29_800, peakMv = 30_100))
        assertEquals(8_100, TuneCoupling.of(latestMv = 22_000, peakMv = 30_100)?.dropMv)
        assertNull(TuneCoupling.of(latestMv = 0, peakMv = 30_000))
    }

    @Test fun fileProviderExportsRealBinaryDumpUriFromProxmarkWorkspace() {
        val ctx = RuntimeEnvironment.getApplication()
        val pm3Dir = Pm3Resources.pm3Dir(ctx).apply { mkdirs() }
        val dumpFile = File(pm3Dir, "test-export-1k.bin")
        dumpFile.writeBytes(ByteArray(1024) { 0x5A })
        try {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", dumpFile)
            assertEquals("content", uri.scheme)
            assertEquals("${ctx.packageName}.fileprovider", uri.authority)
            assertTrue(uri.toString().contains("pm3_workspace"))
            assertTrue(uri.toString().endsWith("test-export-1k.bin"))
        } finally {
            dumpFile.delete()
        }
    }
}
