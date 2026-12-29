package dev.proxmark.pocket.tools

import dev.proxmark.pocket.HardwareTelemetryParser
import dev.proxmark.pocket.ProxmarkHardwareTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Output rebuilt from the client's own format strings, colour codes and all. */
class ClientOutputFormatTest {
    private val e = "\u001B"
    private fun ok(text: String) = "[$e[32m+$e[0m] $text\n"
    private fun info(text: String) = "[$e[33m=$e[0m] $text\n"
    private fun green(text: String) = "$e[32m$text$e[0m"

    private fun detected(command: String, output: String) =
        TagWorkflowEngine.ingest(WorkflowContext(), command, output).detectedTag

    // cmdlfhitag.c print_hitag2_configuration
    @Test
    fun hitagInfoIsNotAnIso14443Card() {
        val output = info("--- Tag Information ---------------------------") +
            ok("UID...... ${green("9B1A2C3D")}") +
            ok("TYPE..... ${green("PCF 7936")}")
        val tag = detected("lf hitag info", output)
        assertEquals(TagFamily.HITAG, tag?.family)
        assertEquals("9B1A2C3D", tag?.uidOrId)
        assertEquals(TagFrequency.LF_125, tag?.frequency)
        assertEquals("lf hitag info", tag?.readCommand)
    }

    // CmdLFHitagReader, CmdLFHitagSReader, CmdLFHitagUReader
    @Test
    fun everyHitagReaderNamesAHitag() {
        for ((command, uid) in listOf(
            "lf hitag reader" to "9B1A2C3D",
            "lf hitag hts reader" to "5F0A11C2",
            "lf hitag htu reader -@" to "0400112233AB"
        )) {
            val tag = detected(command, ok("UID.... ${green(uid)}"))
            assertEquals(command, TagFamily.HITAG, tag?.family)
            assertEquals(command, uid, tag?.uidOrId)
        }
        assertEquals("lf hitag hts reader", detected("lf hitag hts reader", ok("UID.... 5F0A11C2"))?.readCommand)
    }

    // cmdhw.c CmdVersion: a developer serial port is not a Bluetooth add-on
    @Test
    fun developerUsartIsNotABluetoothAddOn() {
        val generic = "  Firmware.................. PM3 GENERIC\n  FPC USART for developer... ${green("present")}\n"
        assertFalse(HardwareTelemetryParser.ingest(ProxmarkHardwareTelemetry(), generic, "hw version").hasBtAddon)
        val addon = "  FPC USART for BT add-on... ${green("present")}\n"
        assertTrue(HardwareTelemetryParser.ingest(ProxmarkHardwareTelemetry(), addon, "hw version").hasBtAddon)
    }

    // read_xerox_uid, CmdHFLTOReader and the CryptoRF reader print a UID and nothing that names the kind
    @Test
    fun aReaderThatPrintsOnlyAUidStillNamesItsKind() {
        for ((command, output, family) in listOf(
            Triple("hf xerox reader", ok(" UID..... 01 02 03 04 05 06 07 08") + ok(" ATQB.... 50 00 00 00"), TagFamily.XEROX),
            Triple("hf lto reader", info("UID......... ${green("0102030405")}"), TagFamily.LTO),
            Triple("hf cryptorf reader", ok(" UID: ${green("0A1B2C3D")}"), TagFamily.ISO14443B)
        )) {
            val tag = detected(command, output)
            assertEquals(command, family, tag?.family)
            assertEquals(command, TagFrequency.HF_13_56, tag?.frequency)
        }
    }
}
