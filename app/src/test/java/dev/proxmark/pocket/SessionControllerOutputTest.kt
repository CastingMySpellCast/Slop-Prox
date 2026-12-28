package dev.proxmark.pocket

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [SessionController.output] is a plain string capped at TERMINAL_MAX_CHARS, truncated from the
 * front once a run produces enough output (ht2crack4's per-round debug lines, mf_nonce_brute's
 * threaded progress spam, …). A consumer that snapshots `output.length` before a run and later
 * slices `output.substring(thatLength)` goes stale the moment that truncation happens mid-run.
 * [SessionController.outputTotalChars]/[SessionController.outputSliceFrom] exist to stay correct
 * through that truncation; this locks in the behavior directly, independent of any screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionControllerOutputTest {
    private lateinit var controller: SessionController

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        controller = SessionController(context)
    }

    @Test fun outputTotalCharsTracksEveryAppendedCharacterEvenPastTruncation() {
        val start = controller.outputTotalChars
        controller.appendOutput("hello ")
        controller.appendOutput("world")
        assertEquals(start + 11, controller.outputTotalChars)
        assertEquals("hello world", controller.outputSliceFrom(start))
    }

    @Test fun outputSliceFromStaysCorrectAfterFrontTruncation() {
        val startTotal = controller.outputTotalChars
        controller.appendOutput("before this run; ")
        val runStart = controller.outputTotalChars
        // Push well past TERMINAL_MAX_CHARS (65,536) so the buffer's front gets dropped, the way
        // a very chatty host tool's live stdout would.
        val bigChunk = "x".repeat(20_000)
        repeat(5) { controller.appendOutput(bigChunk) }
        controller.appendOutput("<<END>>")

        assertTrue("expected truncation to have occurred", controller.output.length <= 65_536)
        // Everything from this run is still the tail of output, so slicing from runStart must
        // return a suffix of output that still ends with the marker — not stale/empty/garbage.
        val sinceRunStart = controller.outputSliceFrom(runStart)
        assertTrue(sinceRunStart.endsWith("<<END>>"))
        assertTrue(controller.output.endsWith(sinceRunStart))
        // A snapshot from further back (before the chatty run even started) must never throw and
        // must return no more than the current buffer holds.
        val sinceStart = controller.outputSliceFrom(startTotal)
        assertTrue(sinceStart.length <= controller.output.length)
    }

    @Test fun outputSliceFromOfASnapshotTakenBeforeClearIsEmptyNotStale() {
        controller.appendOutput("will be cleared")
        val snapshot = controller.outputTotalChars
        controller.clearOutput()
        assertEquals("", controller.outputSliceFrom(snapshot))
    }
}
