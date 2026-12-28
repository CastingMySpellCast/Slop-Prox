package dev.proxmark.pocket

import dev.proxmark.pocket.tools.DumpInterop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A Flipper stores what it decoded, so the commands are built per card type from those fields. */
class FlipperRfidTest {
    private fun card(type: String, data: String) = DumpInterop.parseFlipperRfid(
        "Filetype: Flipper RFID key\nVersion: 1\nKey type: $type\nData: $data\n"
    )!!

    private fun assertCommands(type: String, data: String, clone: String?, sim: String?) {
        val card = card(type, data)
        assertEquals("$type clone", clone, card.cloneCommand)
        assertEquals("$type sim", sim, card.simCommand)
    }

    @Test
    fun awid26IsSentAsFacilityAndCardNumber() {
        // the example drawn in the Flipper's protocol_awid.c: facility 117, card 142
        assertCommands(
            "AWID", "1A BA 80 47 40 00 00 00 00",
            "lf awid clone --fmt 26 --fc 117 --cn 142", "lf awid sim --fmt 26 --fc 117 --cn 142"
        )
        // the fields of the other lengths are not known
        assertCommands("AWID", "22 BA 80 47 40 00 00 00 00", null, null)
        assertCommands("AWID", "1A BA 80", null, null)
    }

    @Test
    fun indalaIsRebuiltIntoTheFrameTheClientWrites() {
        assertCommands(
            "Indala26", "85 88 6D 88",
            "lf indala clone -r a0000000c2c436c1", "lf indala sim -r a0000000c2c436c1"
        )
        assertCommands("Indala26", "85 88 6D", null, null)
    }

    @Test
    fun ioProxIsSentAsVersionFacilityAndCardNumber() {
        assertCommands(
            "IoProxXSF", "65 01 05 39",
            "lf io clone --vn 1 --fc 101 --cn 1337", "lf io sim --vn 1 --fc 101 --cn 1337"
        )
    }

    @Test
    fun slowerEm4100VariantsKeepTheirClock() {
        assertCommands(
            "EM4100/32", "01 02 03 04 05",
            "lf em 410x clone --clk 32 --id 0102030405", "lf em 410x sim --clk 32 --id 0102030405"
        )
        assertCommands("EM4100/16", "01 02 03 04 05", "lf em 410x clone --clk 16 --id 0102030405", null)
    }

    @Test
    fun unknownTypesOfferNothing() {
        assertCommands("HIDProx", "20 06 EC 0C 86 00", null, null)
    }
}
