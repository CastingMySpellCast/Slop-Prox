package dev.proxmark.pocket.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class UsbBulkOutputStreamTest {
    private val sizes = mutableListOf<Int>()
    private val sent = ByteArrayOutputStream()
    private val stream = UsbBulkOutputStream(AtomicBoolean(false)) { buf, len ->
        sizes += len
        sent.write(buf, 0, len)
        len
    }

    /** A bootloader command is 544 bytes: more than eight packets, still one transfer. */
    @Test
    fun aBootloaderCommandGoesOutInOneTransfer() {
        val command = ByteArray(544) { it.toByte() }
        stream.write(command)
        assertEquals(listOf(544), sizes)
        assertArrayEquals(command, sent.toByteArray())
    }

    @Test
    fun aLargeWriteIsCutAtWhatAndroidAccepts() {
        val data = ByteArray(40_000) { (it * 7).toByte() }
        stream.write(data, 0, data.size)
        assertEquals(listOf(16_384, 16_384, 7_232), sizes)
        assertArrayEquals(data, sent.toByteArray())
    }
}
