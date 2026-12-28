package dev.proxmark.pocket

import dev.proxmark.pocket.tools.MagicCardType
import dev.proxmark.pocket.tools.SmartKeyring
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagFrequency
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.WorkflowContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Parsers and guided workflows against genuine client output for the simulator's
 * HF 14A / MIFARE Classic family (app/src/test/resources/pm3sim/mifare, recorded
 * with native/test/capture.py against native/test/fake_pm3.py --hf mfc1k /
 * mfc1k-gen1a / mfc4k). The simulator checks keys by plain comparison (no real
 * Crypto1), so these fixtures exercise `hf search`, `hf mf info`, `chk`,
 * `autopwn`'s dictionary stage, `rdbl`/`wrbl`, `sim` and the Gen1A magic-card
 * path end to end against the real host client; `nested`/`hardnested` are not
 * modelled and are not covered here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SimMifareParserTest {
    private fun fixture(path: String): String =
        checkNotNull(javaClass.getResource("/pm3sim/mifare/$path.txt")) { "Missing fixture $path" }.readText()

    private fun ingest(context: WorkflowContext, command: String, path: String) =
        TagWorkflowEngine.ingest(context, command, fixture(path))

    @Test
    fun hf14aReaderAndSearchDetectMifare1k() {
        for (command in listOf("hf_14a_reader" to "hf 14a reader", "hf_search" to "hf search")) {
            val (path, cmd) = command
            val tag = ingest(WorkflowContext(), cmd, "mfc1k/$path").detectedTag
            assertNotNull("$cmd: nothing detected", tag)
            assertEquals(TagFamily.MIFARE_CLASSIC, tag!!.family)
            assertEquals(TagFrequency.HF_13_56, tag.frequency)
            assertEquals("1A2B3C4D", tag.uidOrId)
            assertEquals("--1k", tag.mifareSizeFlag)
            assertTrue("$cmd: title ${tag.title}", tag.title.contains("1K"))
        }
    }

    @Test
    fun mifare4kIsSizedFromTheRealAtqaAndSak() {
        // Regression check for the ATQA byte order the client prints
        // (card.atqa[1], card.atqa[0]): a real RDV4 prints "00 02" for a 4K
        // card, not "02 00". A tag whose model swapped the bytes would mis-size
        // every 4K card as 1K, since --4k is keyed off this exact SAK/ATQA text.
        val raw = fixture("mfc4k/hf_search")
        assertTrue("ATQA byte order regressed: $raw", raw.contains("00 02"))
        val tag = ingest(WorkflowContext(), "hf search", "mfc4k/hf_search").detectedTag
        assertNotNull(tag)
        assertTrue("title was ${tag!!.title}", tag.title.contains("4K"))
        assertEquals("--4k", tag.mifareSizeFlag)
        assertEquals("11223344", tag.uidOrId)
    }

    @Test
    fun hfMfInfoReportsWeakPrngAndKeys() {
        val context = ingest(WorkflowContext(), "hf mf info", "mfc1k/hf_mf_info")
        val tag = context.detectedTag
        assertNotNull(tag)
        assertEquals(TagFamily.MIFARE_CLASSIC, tag!!.family)
        assertEquals("Weak", tag.prngStrength)
    }

    @Test
    fun gen1aCardIsFlaggedMagicByHfMfInfo() {
        val context = ingest(WorkflowContext(), "hf mf info", "mfc1k-gen1a/hf_mf_info")
        val tag = context.detectedTag
        assertNotNull(tag)
        assertEquals("DEADBEEF", tag!!.uidOrId)
        assertEquals(MagicCardType.GEN1A, tag.magicType)
    }

    @Test
    fun autopwnIsSuggestedBeforeAnyDumpAndMarksWritesUnsucceeded() {
        var context = ingest(WorkflowContext(), "hf 14a reader", "mfc1k/hf_14a_reader")
        assertTrue(context.nextSteps().any { it.id == "mf_step1_autopwn" })

        context = ingest(context, "hf mf autopwn --1k -k FFFFFFFFFFFF --ns",
            "mfc1k/hf_mf_autopwn_1k_k_FFFFFFFFFFFF_ns")
        // autopwn's own table ("D"/"S"/"U"/...) is not a write command, and
        // TagParser.extractSavedArtifacts finds no "Saved ... file" line with
        // --ns: the workflow must not claim a dump exists yet.
        assertNull("--ns saved nothing", context.lastDumpFile)
        assertEquals(false, context.lastWriteSucceeded)
    }

    /**
     * BUG (SmartKeyring.kt): `hf mf autopwn`'s own key table marks each recovered
     * key with a letter -- D(ictionary)/S(darkside)/U(ser)/R(eused)/N(ested)/
     * H(ardnested)/C(statiCnested)/A(keyA) -- never "0"/"1". SmartKeyring's
     * `tableRowRe` requires the result columns to be exactly `[01]`
     * (`\|\s*([0-9A-Fa-f]{12}|-{12})\s*\|\s*([01])\s*\|...`), so it matches a
     * bare `hf mf chk` table (which does print 0/1, see
     * hfMfChkTableIsHarvestedButAutopwnsIsNot below) but never autopwn's. Since
     * `hf mf autopwn` is exactly what TagWorkflowEngine's own "Step 1 · Smart
     * Autopwn" suggests (`hf mf autopwn $sizeFlag -f pocket_smart_keys`), this
     * means the app's main guided MIFARE flow harvests zero keys into
     * custom_keys.dic after a real, successful autopwn. Real output, from
     * mfc1k/hf_mf_autopwn_1k_k_FFFFFFFFFFFF_ns.txt:
     *   [+]  000 | 003 | FFFFFFFFFFFF | D | FFFFFFFFFFFF | D
     * This test asserts the correct behaviour and currently FAILS against it.
     */
    @Test
    fun autopwnKeysAreHarvestedIntoTheSmartKeyring() {
        val output = fixture("mfc1k/hf_mf_autopwn_1k_k_FFFFFFFFFFFF_ns")
        val harvested = SmartKeyring.extractKeysFromOutput(output)
        assertTrue(
            "SmartKeyring harvested nothing from a successful `hf mf autopwn` " +
                "(tableRowRe wants [01], autopwn prints D/S/U/...): $harvested",
            harvested.contains("FFFFFFFFFFFF")
        )
    }

    @Test
    fun hfMfChkTableIsHarvestedByTheSmartKeyring() {
        // Contrast with the autopwn bug above: a bare `hf mf chk` does print
        // 0/1 in the result column, so this table is harvested correctly.
        val output = fixture("mfc1k/hf_mf_chk_1k_k_FFFFFFFFFFFF")
        val harvested = SmartKeyring.extractKeysFromOutput(output)
        assertTrue("$harvested", harvested.contains("FFFFFFFFFFFF"))
    }

    @Test
    fun rdblAndWrblDoNotCountAsAGuidedWorkflowWrite() {
        // Captured against the real client: `hf mf rdbl --blk 1 ...` reads the
        // untouched block (all zero bytes) and a following `hf mf wrbl` then
        // genuinely writes it ("Write ( ok )"); a live rdbl afterwards (run by
        // hand against the simulator, not fixtured here since the two rdbl
        // calls share one command line and would collide under --split) reads
        // back the exact 16 bytes just written, confirming the simulator's
        // block storage round-trips real client traffic correctly.
        var context = ingest(WorkflowContext(), "hf 14a reader", "mfc1k/hf_14a_reader")
        context = ingest(context, "hf mf rdbl --blk 1 -k FFFFFFFFFFFF", "mfc1k/hf_mf_rdbl_blk_1_k_FFFFFFFFFFFF")
        // A plain read is not a write command and must not flip lastWriteSucceeded.
        assertEquals(false, context.lastWriteSucceeded)

        val wrblOutput = fixture("mfc1k/hf_mf_wrbl_blk_1_k_FFFFFFFFFFFF_d_112233445566778899AABBCCDDEEFF00")
        assertTrue("genuinely succeeded on the real client", wrblOutput.contains("Write"))
        context = ingest(
            context,
            "hf mf wrbl --blk 1 -k FFFFFFFFFFFF -d 112233445566778899AABBCCDDEEFF00",
            "mfc1k/hf_mf_wrbl_blk_1_k_FFFFFFFFFFFF_d_112233445566778899AABBCCDDEEFF00"
        )
        // `hf mf wrbl` is not one of TagParser.isWriteCommand's recognized write
        // commands (cload/restore/csetuid/clone), so a bare block write does not
        // register as a guided-workflow "write succeeded" -- this is the actual
        // boundary TagParser.isWriteCommand draws, exercised against a real,
        // genuinely-successful "Write ( ok )" line rather than asserted in the
        // abstract.
        assertEquals(false, context.lastWriteSucceeded)
    }

    @Test
    fun simStartsWithoutBlockingTheEngine() {
        // Matches the app's own command for its "Load & Simulate Dump on
        // Proxmark" step. Without `-i`, CmdHF14AMfSim never waits for a reply
        // to CMD_HF_MIFARE_SIMULATE, so ingest must not block or hang here.
        val context = ingest(WorkflowContext(), "hf mf sim --1k -u 1A2B3C4D", "mfc1k/hf_mf_sim_1k_u_1A2B3C4D")
        assertEquals("hf mf sim --1k -u 1A2B3C4D", context.lastCommand)
    }
}
