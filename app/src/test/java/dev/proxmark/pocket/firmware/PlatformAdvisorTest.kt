package dev.proxmark.pocket.firmware

import dev.proxmark.pocket.nativebridge.Pm3Capabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformAdvisorTest {
    private val platforms = listOf(
        "rdv4", "rdv4-bt", "generic", "generic-flash", "generic-flash-smartcard", "generic-256",
        "easy", "icopyx", "ultimate", "pm5", "pm5-bwm", "pm5-icsd"
    ).map { FirmwarePlatform(it, it) }

    private fun platform(id: String) = platforms.first { it.id == id }

    // the lines of `hw version`: cmdhw.c prints the firmware's own version string
    private val hwVersion = """
        [=]   External flash............ present
        [=]   FPC USART for BT add-on... present
        [=]  [ ARM ]
        [=]   Bootrom.... Iceman/pocket/1111aaaa 2026-01-01 10:00:00 0123abcde
        [=]   OS......... Iceman/pocket/2222bbbb-unclean 2026-02-02 11:00:00 0123abcde
        [=]  [ FPGA ]
        [=]   fpga_pm3_hf.ncd image 2s30vq100 27-12-2026 23:41:31
        [=]   --= Embedded flash memory ${'\u001B'}[33m512K${'\u001B'}[0m bytes ( 92% used )
    """.trimIndent().replace("[=] ", "")

    private fun traits(text: String = hwVersion, capabilities: Pm3Capabilities? = Pm3Capabilities(isRdv4 = true)) =
        PlatformAdvisor.traits(true, false, capabilities, text, bluetoothClassic = false)

    private fun suggest(traits: ReaderTraits, remembered: String? = null, icopyx: Boolean = false) =
        PlatformAdvisor.suggest(traits, platforms, icopyx, remembered)

    @Test
    fun aProxmark5ThatReportsASmartCardModuleKeepsIt() {
        val all = listOf("pm5", "pm5-bwm", "pm5-smartcard", "pm5-bwm-smartcard", "pm5-icsd", "pm5-icsd-smartcard")
            .map { FirmwarePlatform(it, it) }
        fun pick(bwm: Boolean, remembered: String? = null) = PlatformAdvisor.suggest(
            ReaderTraits(connected = true, isPm5 = true, hasBwm = bwm, hasSmartcard = true), all, false, remembered
        )
        assertEquals("pm5-smartcard", pick(bwm = false))
        assertEquals("pm5-bwm-smartcard", pick(bwm = true))
        assertEquals("pm5-icsd-smartcard", pick(bwm = false, remembered = "pm5-icsd-smartcard"))
        // the build flashed last lacked the module the reader now reports
        assertEquals("pm5-smartcard", pick(bwm = false, remembered = "pm5-icsd"))
    }

    @Test
    fun readsTheReaderFromHwVersion() {
        val traits = traits()
        assertEquals(true, traits.isRdv4)
        assertEquals(true, traits.hasBtAddon)
        assertEquals(512, traits.flashKb)
        assertNull(traits.fpga)
        assertEquals("Iceman/pocket/1111aaaa 2026-01-01 10:00:00 0123abcde", traits.bootromVersion)
        assertEquals("Iceman/pocket/2222bbbb-unclean 2026-02-02 11:00:00 0123abcde", traits.osVersion)
        assertEquals(
            ReaderTraits.Fpga.ICOPYX, traits("   fpga_icopyx_hf.ncd image 3s100evq100", null).fpga
        )
        assertEquals(1024, traits("  --= Nonvolatile Program Memory Size: 1024 KB, Used: 1 bytes", null).flashKb)
        assertEquals(ReaderTraits(), PlatformAdvisor.traits(false, false, null, hwVersion, false))
    }

    @Test
    fun comparesTheRunningFirmwareWithTheBundledOne() {
        val traits = traits()
        assertEquals(ReaderFirmware.BUNDLED, PlatformAdvisor.readerFirmware(traits, "Iceman/pocket/2222bbbb-unclean"))
        assertEquals(ReaderFirmware.OTHER, PlatformAdvisor.readerFirmware(traits, "Iceman/pocket/2222bbb"))
        assertEquals(ReaderFirmware.UNKNOWN, PlatformAdvisor.readerFirmware(traits, null))
        assertEquals(ReaderFirmware.UNKNOWN, PlatformAdvisor.readerFirmware(ReaderTraits(connected = true), "x"))
    }

    @Test
    fun preselectsFromTheConnectedReader() {
        assertEquals("rdv4-bt", suggest(traits()))
        assertEquals("rdv4", suggest(ReaderTraits(connected = true, isRdv4 = true)))
        assertEquals("pm5-bwm", suggest(ReaderTraits(connected = true, isPm5 = true, hasBwm = true)))
        assertEquals("pm5", suggest(ReaderTraits(connected = true, isPm5 = true)))
        // a PM5 build the reader cannot be told apart from stays selected once flashed
        assertEquals("pm5-icsd", suggest(ReaderTraits(connected = true, isPm5 = true), "pm5-icsd"))
        assertEquals("ultimate", suggest(ReaderTraits(connected = true, fpga = ReaderTraits.Fpga.ULTIMATE)))
        assertEquals("icopyx", suggest(ReaderTraits(connected = true), icopyx = true))
        assertEquals("generic-256", suggest(ReaderTraits(connected = true, flashKb = 256), "easy"))
        assertEquals("generic", suggest(ReaderTraits(connected = true)))
        assertEquals("easy", suggest(ReaderTraits(connected = true, flashKb = 512), "easy"))
        assertEquals("generic", suggest(ReaderTraits(connected = true, flashKb = 512), "generic-256"))
        assertEquals("generic-flash", suggest(ReaderTraits(connected = true, hasFlash = true), "easy"))
        assertEquals(
            "generic-flash-smartcard",
            suggest(ReaderTraits(connected = true, hasFlash = true, hasSmartcard = true))
        )
        // not connected, as with a reader waiting in its bootloader: the last one, if any
        assertEquals("easy", suggest(ReaderTraits(), "easy"))
        assertNull(suggest(ReaderTraits()))
        assertNull(suggest(ReaderTraits(), "gone"))
    }

    @Test
    fun warnsWhenThePlatformDoesNotFitTheReader() {
        fun warnings(id: String, traits: ReaderTraits) = PlatformAdvisor.warnings(platform(id), traits)
        val rdv4 = ReaderTraits(connected = true, isRdv4 = true, hasBtAddon = true)
        assertEquals(emptyList<String>(), warnings("rdv4-bt", rdv4))
        assertTrue(warnings("rdv4", rdv4).single().contains("Blue Shark"))
        assertTrue(warnings("generic", rdv4).single().contains("RDV4"))
        assertTrue(warnings("pm5", rdv4).any { "not a Proxmark5" in it })
        assertTrue(warnings("generic", ReaderTraits(connected = true, isPm5 = true)).any { "refuses" in it })
        assertTrue(warnings("generic", ReaderTraits(connected = true, flashKb = 256)).single().contains("256K"))
        assertTrue(warnings("generic-256", ReaderTraits(connected = true, flashKb = 512)).single().contains("512K"))
        assertTrue(warnings("icopyx", ReaderTraits()).single().contains("iCopy-X"))
        assertTrue(warnings("generic", ReaderTraits(connected = true, hasFlash = true)).single().contains("flash unused"))
        assertEquals(emptyList<String>(), warnings("generic", ReaderTraits()))
    }
}
