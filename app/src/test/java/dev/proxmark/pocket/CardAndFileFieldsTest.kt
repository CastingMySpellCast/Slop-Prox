package dev.proxmark.pocket

import dev.proxmark.pocket.commands.FileKind
import dev.proxmark.pocket.tools.HostToolCatalog
import dev.proxmark.pocket.tools.ToolCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CardAndFileFieldsTest {
    @Test fun aFormatWithoutAFacilityCodeNeedsNone() {
        for (id in listOf("lf_hid_clone", "lf_hid_sim")) {
            val check = ToolCatalog.tools.first { it.id == id }.check!!
            for (format in listOf("H10302", "H10320", "HCP32", "HGen37", "Casi40")) {
                assertNull(check(mapOf("fmt" to format, "cn" to "1234")))
                assertNotNull(check(mapOf("fmt" to format)))
            }
            assertNotNull(check(mapOf("fmt" to "H10301", "cn" to "1234")))
            assertNotNull(check(mapOf("cn" to "1234")))
        }
    }

    @Test fun fileFieldsOfHostToolsCanBeChosen() {
        val kinds = HostToolCatalog.known.flatMap { tool -> tool.params.map { "${tool.binary}.${it.id}" to it.fileKind } }.toMap()
        assertEquals(FileKind.KEY, kinds["staticnested_2x1nt_rf08s.dict1"])
        assertEquals(FileKind.ANY, kinds["ht2crack4.noncefile"])
        assertEquals(FileKind.ANY, kinds["ht2crack3.nrarfile"])
        assertNull(kinds["staticnested_2x1nt_rf08s_1key.key1"])
    }
}
