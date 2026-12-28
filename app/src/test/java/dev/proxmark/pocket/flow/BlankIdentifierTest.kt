package dev.proxmark.pocket.flow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BlankIdentifierTest {
    private fun mifareInfo(magicLine: String) = """
        [+] UID: 04 A1 B2 C3
        [+] ATQA: 00 04
        [+] SAK: 08 [2]
        [+] $magicLine
        [+] Valid ISO 14443-A tag found: MIFARE Classic 1K
    """.trimIndent()

    @Test fun gen1aBlankIsIdentified() {
        val info = BlankIdentifier.fromHfInfo(mifareInfo("Magic capabilities... Gen 1a"))
        assertNotNull(info)
        assertEquals(BlankKind.MIFARE_GEN1A, info!!.kind)
        assertEquals("hf mf cload -f dump.bin", BlankIdentifier.writeCommandFor(info.kind, "dump.bin", "--1k"))
        // without the flag the client writes only the first 1K
        assertEquals("hf mf cload --4k -f dump.bin", BlankIdentifier.writeCommandFor(info.kind, "dump.bin", "--4k"))
    }

    @Test fun gen2CuidBlankIsIdentified() {
        val info = BlankIdentifier.fromHfInfo(mifareInfo("Magic capabilities... Gen 2 / CUID"))
        assertNotNull(info)
        assertEquals(BlankKind.MIFARE_GEN2_CUID, info!!.kind)
        assertEquals("hf mf restore --1k -f dump.bin", BlankIdentifier.writeCommandFor(info.kind, "dump.bin", "--1k"))
    }

    @Test fun gen3BlankIsIdentifiedButHasNoAutomaticWrite() {
        val info = BlankIdentifier.fromHfInfo(mifareInfo("Magic capabilities... Gen 3 / APDU ( possibly )"))
        assertNotNull(info)
        assertEquals(BlankKind.MIFARE_GEN3, info!!.kind)
        assertNull(BlankIdentifier.writeCommandFor(info.kind, "dump.bin", "--1k"))
    }

    @Test fun gen4BlankIsIdentified() {
        val info = BlankIdentifier.fromHfInfo(mifareInfo("Magic capabilities... Gen 4 GTU"))
        assertNotNull(info)
        assertEquals(BlankKind.MIFARE_GEN4, info!!.kind)
        assertEquals("hf mf gload --1k -f dump.bin", BlankIdentifier.writeCommandFor(info.kind, "dump.bin", "--1k"))
    }

    @Test fun nonMagicCardIsNotABlank() {
        val info = BlankIdentifier.fromHfInfo(mifareInfo("Prng detection..... weak"))
        assertNull(info)
    }

    @Test fun magicNtagIsIdentified() {
        val output = """
            [+] UID: 04 55 66 77 88 99 00
            [+] ATQA: 00 44
            [+] SAK: 00 [2]
            [+] NTAG 215 detected
            [+] Magic capabilities... Gen 2 / CUID
        """.trimIndent()
        val info = BlankIdentifier.fromHfInfo(output)
        assertNotNull(info)
        assertEquals(BlankKind.MAGIC_NTAG, info!!.kind)
        assertEquals("hf mfu restore -f dump.bin", BlankIdentifier.writeCommandFor(info.kind, "dump.bin", "--1k"))
    }

    @Test fun t5577BlankIsIdentified() {
        val output = """
            [+] Chip type............ T55x7
            [+] Modulation......... ASK
            [+] Bit rate............ 32 - RF/32
            [+] Password set........ No
        """.trimIndent()
        val info = BlankIdentifier.fromT55xxDetect(output)
        assertNotNull(info)
        assertEquals(BlankKind.T5577, info!!.kind)
        // LF credential writes use their own clone/sim command, not a generic blank-write command.
        assertNull(BlankIdentifier.writeCommandFor(info.kind, "dump.bin", "--1k"))
    }

    @Test fun em4305BlankIsIdentified() {
        val info = BlankIdentifier.fromEm4x05Info("[+] Chip type..... EM4305")
        assertNotNull(info)
        assertEquals(BlankKind.EM4305, info!!.kind)
        assertEquals("EM4305", info.label)
    }

    @Test fun em4469VariantIsIdentified() {
        val info = BlankIdentifier.fromEm4x05Info("[+] Chip type..... EM4469")
        assertNotNull(info)
        assertEquals(BlankKind.EM4305, info!!.kind)
        assertEquals("EM4469", info.label)
    }

    @Test fun fromAnyProbeOutputTriesEachParser() {
        assertEquals(BlankKind.MIFARE_GEN1A, BlankIdentifier.fromAnyProbeOutput(mifareInfo("Magic capabilities... Gen 1a"))!!.kind)
        assertEquals(
            BlankKind.T5577,
            BlankIdentifier.fromAnyProbeOutput("[+] Chip type............ T55x7\n[+] Password set........ No")!!.kind
        )
        assertEquals(BlankKind.EM4305, BlankIdentifier.fromAnyProbeOutput("[+] Chip type..... EM4305")!!.kind)
        assertNull(BlankIdentifier.fromAnyProbeOutput("[+] no tag found"))
    }
}
