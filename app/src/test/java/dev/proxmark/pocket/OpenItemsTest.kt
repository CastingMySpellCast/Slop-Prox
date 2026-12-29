package dev.proxmark.pocket

import android.app.Application
import dev.proxmark.pocket.tools.DumpDocument
import dev.proxmark.pocket.tools.DumpKind
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OpenItemsTest {
    // the lines of cmdhflegic.c decode_and_print_memory
    private val legic = "[=] --- Tag Information ----\n[+]  CDF: System Area\n" +
        "[+] MCD: 3C MSN: 01 02 03  MCC: 4A ( ok )\n[+] DCF: 60000 (60 EA) Token Type = IM-S (OLE = 0)"

    @Test fun legicInfoUpdatesTheCardButViewingAFileDoesNot() {
        val tag = TagParser.parseTag(legic, "hf legic info")!!
        assertEquals(TagFamily.LEGIC, tag.family)
        assertEquals("3C010203", tag.uidOrId)
        assertNull(TagParser.parseTag(legic, "hf legic view -f x.bin"))
    }

    @Test fun em4x70InfoIsRecognised() {
        // the lines of cmdlfem4x70.c em4x70_print_info_result
        val tag = TagParser.parseTag(
            "[=] --- Tag Information ---\n[=]   3   |   AB CD  |  ID\n[=] Tag ID:    AB CD 12 34\n[=] Lockbit 0: 0\n",
            "lf em 4x70 info"
        )!!
        assertEquals(TagFamily.EM4X70, tag.family)
        assertEquals("ABCD1234", tag.uidOrId)
    }

    @Test fun unsavedEditsComeBackFromSavedState() {
        val before = InspectorEdits().apply {
            document = DumpDocument("a.bin", DumpKind.MIFARE_CLASSIC, ByteArray(1024) { 7 }, unknown = setOf(16, 17))
            dirty = true
            type("b:3", "00", "FF")
        }
        val after = InspectorEdits().apply { restore(before.save()!!) }
        assertArrayEquals(before.document!!.bytes, after.document!!.bytes)
        assertEquals(setOf(16, 17), after.document!!.unknown)
        assertEquals("block 3", after.pending())
        assertEquals(true, after.dirty)
        assertNull(InspectorEdits().save())
    }
}
