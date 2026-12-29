package dev.proxmark.pocket.nfc

import android.nfc.TagLostException
import dev.proxmark.pocket.PhoneNfcScanResult
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wrong tag, a tag that leaves, and drafts a tag cannot hold. */
class PhoneNfcFaultsTest {
    private fun scan(sak: String?) = PhoneNfcScanResult(
        uidHex = "04 01 02 03", uidCompact = "04010203", atqaHex = null, sakHex = sak,
        techNames = listOf("NfcA"), cardTypeHint = "Some card", ndefPreview = null
    )

    @Test fun onlyType2TagsAreReadAndWrittenAsNtag() {
        for (sak in listOf("08", "18", "09", "20", "28")) assertNotNull(sak, PhoneNfcOperations.notType2(scan(sak)))
        assertNull(PhoneNfcOperations.notType2(scan("00")))
        // a phone that exposes the tag only as MifareUltralight gives no SAK
        assertNull(PhoneNfcOperations.notType2(scan(null)))
    }

    @Test fun anNdefWriteThatStopsSaysWhatMayBeOnTheTag() {
        val halfway = PhoneNfcOperations.ndefWriteFailed(scan("00"), TagLostException(), writing = true)
        assertFalse(halfway.ok)
        assertTrue(halfway.tagLost)
        assertTrue(halfway.logText.contains("may now hold part"))
        val before = PhoneNfcOperations.ndefWriteFailed(scan("00"), IOException("nope"), writing = false)
        assertTrue(before.headline.startsWith("Nothing written"))
        assertFalse(before.tagLost)
    }

    @Test fun aTagThatLeftBeforeAnythingRanIsSaidPlainly() {
        assertTrue(PhoneNfcOperations.failed(CardGone()).headline.startsWith("Card moved"))
        val other = PhoneNfcOperations.failed(IllegalStateException("x"))
        assertEquals("The phone could not talk to the tag", other.headline)
        assertTrue(other.nextStep.orEmpty().contains("NFC off and on"))
    }

    @Test fun aProbeCutShortIsNotReportedAsComplete() {
        var sent = 0
        val result = PhoneNfcOperations.probeDesfireEmv(scan("20"), {}) {
            sent++
            throw TagLostException()
        }
        assertFalse(result.ok)
        assertTrue(result.tagLost)
        assertTrue(result.logText.contains("incomplete"))
        assertEquals("Nothing more is sent to a card that left", 1, sent)
    }

    @Test fun aCardThatRefusesTheProbeIsStillACard() {
        val result = PhoneNfcOperations.probeDesfireEmv(scan("20"), {}) { byteArrayOf(0x6D, 0x00) }
        assertTrue(result.ok)
        assertFalse(result.tagLost)
    }

    @Test fun draftsThatCannotWorkAreNamed() {
        fun problem(kind: NdefDraftKind, a: String, b: String = "") = PhoneNfcProtocol.draftProblem(kind, a, b)
        assertNotNull(problem(NdefDraftKind.URL, "https://"))
        assertNotNull(problem(NdefDraftKind.URL, "https://www."))
        assertNull(problem(NdefDraftKind.URL, "https://example.org"))
        assertNull(problem(NdefDraftKind.URL, "tel:123"))
        assertNull(problem(NdefDraftKind.URL, "example.org"))
        assertNotNull(problem(NdefDraftKind.WIFI, "x".repeat(33)))
        assertNotNull(problem(NdefDraftKind.WIFI, "net", "short"))
        assertNull(problem(NdefDraftKind.WIFI, "net", ""))
        assertNull(problem(NdefDraftKind.WIFI, "net", "12345678"))
    }

    @Test fun theEmulatedTagTakesNoMoreThanItSaysItHolds() {
        assertNotNull(PhoneNfcProtocol.emulationProblem(NdefDraftKind.TEXT, "x".repeat(1100)))
        val longest = (1100 downTo 1).first {
            PhoneNfcProtocol.emulationProblem(NdefDraftKind.TEXT, "x".repeat(it)) == null
        }
        assertEquals(
            PhoneNfcProtocol.HCE_MAX_MESSAGE,
            PhoneNfcProtocol.buildNdefMessageBytes(NdefDraftKind.TEXT, "x".repeat(longest)).size
        )
        PocketHceEngine.stop()
        PocketHceEngine.configureAndStart(NdefDraftKind.TEXT, "x".repeat(1100))
        assertFalse(PocketHceEngine.active)
    }

    @Test fun theEmulatedTagSurvivesOddCommands() {
        PocketHceEngine.configureAndStart(NdefDraftKind.URL, "https://example.org")
        try {
            val select = "00A4040007D2760000850101"
            val commands = listOf(
                "", "00", "00A404", "00A40400", "00A4040007D276", "00A40400FF", "00B0FFFF00", "00B08000FF",
                "00D6000001AA", "FFFFFFFFFF", select, "00B0000000", "00A4000C02E104", "00B0000000",
                "00B003FF00", "00B0040000"
            )
            for (command in commands) {
                val bytes = if (command.isEmpty()) ByteArray(0) else PhoneNfcProtocol.hexToBytes(command)!!
                assertTrue(command, PocketHceEngine.processCommandApdu(bytes).size >= 2)
            }
        } finally {
            PocketHceEngine.stop()
        }
    }
}
