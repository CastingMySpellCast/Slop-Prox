package dev.proxmark.pocket.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class UsbBulkInputStreamTest {
    /**
     * Android's bulkTransfer over usbfs: one request collects packets until its buffer is full or a
     * short packet ends it. When it times out first, what it had received is thrown away.
     */
    private class Usbfs(private val packet: Int, private val arrivals: ArrayDeque<Pair<Long, ByteArray>>) {
        var nowMs = 0L

        fun bulkTransfer(buf: ByteArray, len: Int, timeoutMs: Int): Int {
            val deadline = nowMs + timeoutMs
            var got = 0
            while (true) {
                val next = arrivals.firstOrNull()
                if (next == null || next.first > deadline) {
                    nowMs = deadline
                    return -1
                }
                arrivals.removeFirst()
                nowMs = maxOf(nowMs, next.first)
                next.second.copyInto(buf, got)
                got += next.second.size
                if (next.second.size < packet || got + packet > len) return got
            }
        }
    }

    /** A reply split into full packets, with a pause longer than the read timeout in the middle. */
    @Test
    fun aPauseInsideAReplyLosesNothing() {
        val reply = ByteArray(64 * 6 + 10) { (it * 3).toByte() }
        val arrivals = ArrayDeque(reply.toList().chunked(64).mapIndexed { i, p ->
            (if (i < 3) i.toLong() else 500L + i) to p.toByteArray()
        })
        val usb = Usbfs(64, arrivals)
        val closed = AtomicBoolean(false)
        val stream = UsbBulkInputStream(
            packetBufferSize = 64,
            closed = closed,
            readBulk = { buf, len, timeout ->
                if (arrivals.isEmpty()) closed.set(true)
                usb.bulkTransfer(buf, len, timeout)
            },
            nanoClock = { usb.nowMs * 1_000_000 },
            sleepMs = {}
        )
        assertArrayEquals(reply, stream.readBytes())
    }
}
