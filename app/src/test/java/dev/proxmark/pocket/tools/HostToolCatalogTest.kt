package dev.proxmark.pocket.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Checks the Host Tools catalog against each binary's real argv shape, read from
 * app/build/pm3-host/src/tools and confirmed by compiling and running a host copy of every
 * bundled tool. See native/build.py's `_tools()` for the full bundled set (28 tools).
 */
class HostToolCatalogTest {

    @Test fun everyBundledToolFromNativeBuildPyHasACatalogEntry() {
        val bundled = listOf(
            "nonce2key", "staticnested_0nt", "staticnested_1nt", "staticnested_2nt",
            "staticnested_2x1nt_rf08s", "staticnested_2x1nt_rf08s_1key",
            "mfkey32", "mfkey32v2", "mfkey32nested", "mfkey64",
            "mf_nonce_brute", "mf_trace_brute",
            "mfd_aes_brute", "brute_key", "mfd_multi_brute", "mfulc_des_brute",
            "cm", "sm", "sma", "sma_multi",
            "ht2crack2buildtable", "ht2crack2search", "ht2crack2gentest", "ht2crack2search_multi",
            "ht2crack3", "ht2crack3test", "ht2crack4", "ht2crack5"
        )
        assertEquals(bundled.size, HostToolCatalog.known.size)
        for (name in bundled) {
            val tool = HostToolCatalog.forBinary(name)
            assertEquals(name, tool.binary)
            assertTrue("$name needs a non-blank summary", tool.summary.isNotBlank())
            assertTrue("$name needs a non-blank usage line", tool.usage.isNotBlank())
        }
    }

    @Test fun unknownBinaryStillGetsARunnableFreeformEntry() {
        val tool = HostToolCatalog.forBinary("some_future_tool")
        assertEquals("some_future_tool", tool.binary)
        assertTrue(tool.freeform)
        assertFalse(tool.missingRequired(emptyMap()))
        assertEquals(listOf("-h"), tool.buildArgs(mapOf("args" to "-h")))
    }

    @Test fun mfkey32BuildsArgsInOrderAndRequiresAllSix() {
        val tool = HostToolCatalog.forBinary("mfkey32")
        assertFalse(tool.freeform)
        val values = mapOf(
            "uid" to "12345678", "nt" to "1AD8DF2B", "nr_0" to "1D316024",
            "ar_0" to "620EF048", "nr_1" to "C52077E2", "ar_1" to "837AC61A"
        )
        assertFalse(tool.missingRequired(values))
        assertEquals(
            listOf("12345678", "1AD8DF2B", "1D316024", "620EF048", "C52077E2", "837AC61A"),
            tool.buildArgs(values)
        )
        assertTrue(tool.missingRequired(values - "ar_1"))
    }

    @Test fun mfkey64OptionalTrailingEncBlocksAreSplitOnWhitespace() {
        val tool = HostToolCatalog.forBinary("mfkey64")
        val required = mapOf(
            "uid" to "9c599b32", "nt" to "82a4166c", "nr" to "a1e458ce",
            "ar" to "6eea41e0", "at" to "5cadf439"
        )
        assertFalse(tool.missingRequired(required))
        assertEquals(5, tool.buildArgs(required).size)

        val withEnc = required + ("enc" to "7093df99 9972428ce2e8523f456b99c831e769dced09")
        assertEquals(
            listOf("9c599b32", "82a4166c", "a1e458ce", "6eea41e0", "5cadf439", "7093df99", "9972428ce2e8523f456b99c831e769dced09"),
            tool.buildArgs(withEnc)
        )
    }

    @Test fun mfTraceBruteNextCmdIsRequiredBecauseTheToolReadsItUnconditionally() {
        // mf_trace_brute.c reads argv[5] with no argc check beyond argc < 3, so a run missing
        // next_cmd reads past the end of argv. The catalog must never let the Run button fire
        // without it.
        val tool = HostToolCatalog.forBinary("mf_trace_brute")
        val withoutNextCmd = mapOf(
            "uid" to "aabbccdd", "partial_key" to "aabbccdd",
            "nt" to "11223344", "nr" to "55667788"
        )
        assertTrue(tool.missingRequired(withoutNextCmd))
        assertEquals(4, tool.buildArgs(withoutNextCmd).size) // would be an unsafe argv if actually run

        val complete = withoutNextCmd + ("next_cmd" to "30000000000000000000000000000000000000")
        assertFalse(tool.missingRequired(complete))
        assertEquals(5, tool.buildArgs(complete).size)
    }

    @Test fun ht2crack4EmitsGetoptFlagsOnlyForFieldsThatAreFilled() {
        val tool = HostToolCatalog.forBinary("ht2crack4")
        val required = mapOf("uid" to "12345678", "noncefile" to "/workspace/nrar.txt")
        assertFalse(tool.missingRequired(required))
        assertEquals(listOf("-u", "12345678", "-n", "/workspace/nrar.txt"), tool.buildArgs(required))

        val withOptional = required + mapOf("count" to "16", "tablesize" to "500000")
        assertEquals(
            listOf("-u", "12345678", "-n", "/workspace/nrar.txt", "-N", "16", "-t", "500000"),
            tool.buildArgs(withOptional)
        )
        assertTrue(tool.missingRequired(required - "noncefile"))
    }

    @Test fun mfulcDesBruteModeFlagIsAPlainPositionalField() {
        val tool = HostToolCatalog.forBinary("mfulc_des_brute")
        val values = mapOf(
            "mode" to "-c", "ct1" to "F35C740106ECED87", "ct2" to "E9E0DC67B35919FC",
            "basekey" to "00000000000000000000000000000000", "segment" to "2", "threads" to "4"
        )
        assertFalse(tool.missingRequired(values))
        assertEquals(
            listOf("-c", "F35C740106ECED87", "E9E0DC67B35919FC", "00000000000000000000000000000000", "2", "4"),
            tool.buildArgs(values)
        )
    }

    @Test fun variadicCryptoRfToolsStayFreeformWithRealUsageDocumented() {
        for (name in listOf("sma", "sma_multi")) {
            val tool = HostToolCatalog.forBinary(name)
            assertTrue("$name should stay freeform", tool.freeform)
            assertTrue(tool.usage.contains("simulate"))
            assertTrue(tool.usage.contains("<Ci>"))
        }
    }

    @Test fun ht2crack2BuildtableTakesNoArgumentsAndWarnsAboutDiskUse() {
        val tool = HostToolCatalog.forBinary("ht2crack2buildtable")
        assertTrue(tool.freeform)
        assertEquals(emptyList<String>(), tool.buildArgs(mapOf("args" to "")))
        assertTrue(tool.notes.orEmpty().contains("TB"))
    }

    @Test fun cryptoMemoryAndSecureMemorySimulatorsAreNotMislabelledAsKeyRecovery() {
        assertTrue(HostToolCatalog.forBinary("cm").summary.contains("simulator"))
        assertTrue(HostToolCatalog.forBinary("sm").summary.contains("simulator"))
        assertTrue(HostToolCatalog.forBinary("sma").summary.contains("recovery"))
    }

    @Test fun staticnested2x1ntRf08sTakesBareDictFileNames() {
        val tool = HostToolCatalog.forBinary("staticnested_2x1nt_rf08s")
        val values = mapOf(
            "dict1" to "keys_5c467f63_00_456ace4e.dic",
            "dict2" to "keys_5c467f63_00_e56f9fa2.dic"
        )
        assertEquals(values.values.toList(), tool.buildArgs(values))
    }

    @Test fun everyKnownToolHasAUniqueBinaryName() {
        val names = HostToolCatalog.known.map { it.binary }
        assertEquals(names.size, names.toSet().size)
    }

    @Test fun everyFixedShapeToolListsRequiredParamsBeforeOptionalOnes() {
        for (tool in HostToolCatalog.known) {
            if (tool.freeform) continue
            val firstOptionalIndex = tool.params.indexOfFirst { !it.required }
            if (firstOptionalIndex == -1) continue
            val laterRequired = tool.params.drop(firstOptionalIndex + 1).any { it.required }
            assertFalse(
                "${tool.binary} has a required field after an optional one, which buildArgs cannot fill in correctly",
                laterRequired
            )
        }
    }
}
