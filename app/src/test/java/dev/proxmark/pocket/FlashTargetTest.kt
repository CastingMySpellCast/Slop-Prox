package dev.proxmark.pocket

import org.junit.Assert.assertEquals
import org.junit.Test

class FlashTargetTest {
    // device ids: the reader being flashed is 1, a second Proxmark beside it is 2
    private val others = setOf(2)

    private fun candidates(vararg present: Pair<Int, Boolean>, others: Set<Int> = this.others, lingering: Int? = null) =
        flashCandidates(mapOf(*present), others, lingering)

    @Test
    fun theSecondReaderIsNeverTakenWhileTheFirstRestarts() {
        assertEquals(emptySet<Int>(), candidates(2 to true))
        assertEquals(emptySet<Int>(), candidates(1 to true, 2 to true, lingering = 1))
        // the bootloader enumerates as a new device
        assertEquals(setOf(3), candidates(2 to true, 3 to true, lingering = 1))
    }

    @Test
    fun aReaderThatDidNotRestartIsKept() {
        assertEquals(setOf(1), candidates(1 to true, 2 to true))
    }

    @Test
    fun aReaderPluggedInDuringTheFlashIsNotGuessedAt() {
        assertEquals(setOf(3, 4), candidates(3 to true, 4 to true))
    }

    @Test
    fun aDeviceOfUnknownKindOnlyCountsWhenAlone() {
        assertEquals(setOf(3), candidates(3 to false, others = emptySet()))
        assertEquals(emptySet<Int>(), candidates(2 to true, 3 to false))
        assertEquals(emptySet<Int>(), candidates(3 to false, 4 to false, others = emptySet()))
        assertEquals(setOf(4), candidates(3 to false, 4 to true, others = emptySet()))
    }
}
