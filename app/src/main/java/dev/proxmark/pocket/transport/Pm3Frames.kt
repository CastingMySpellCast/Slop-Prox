package dev.proxmark.pocket.transport

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Client to device framing (include/pm3_cmd.h). */
internal object Pm3Frames {
    private const val NG_MAGIC = 0x61334d50 // "PM3a"
    private const val NG_HEADER = 8
    private const val NG_CRC = 2
    // u64 command, three u64 arguments, 512 bytes of data
    private const val OLD_FRAME = 8 + 3 * 8 + 512

    /**
     * Copies commands from [source] to [destination], each with its own write,
     * until the stream ends or [running] turns false. Bytes that are not yet a
     * whole command are held back.
     */
    @Throws(IOException::class)
    fun relay(source: InputStream, destination: OutputStream, running: () -> Boolean) {
        val buffer = ByteArray(8192)
        var filled = 0
        while (running()) {
            val n = source.read(buffer, filled, buffer.size - filled)
            if (n <= 0) return
            filled += n
            var start = 0
            while (true) {
                val size = frameSize(buffer, start, filled - start)
                if (size == 0 || filled - start < size) break
                destination.write(buffer, start, size)
                destination.flush()
                start += size
            }
            if (start > 0) {
                buffer.copyInto(buffer, 0, start, filled)
                filled -= start
            }
        }
    }

    /** Size of the command starting at [offset], or 0 when more bytes are needed to know. */
    fun frameSize(data: ByteArray, offset: Int, available: Int): Int {
        if (available < 4) return 0
        val magic = (0 until 4).fold(0) { value, i -> value or ((data[offset + i].toInt() and 0xff) shl (8 * i)) }
        if (available < NG_HEADER) return 0
        if (magic != NG_MAGIC) {
            // old style commands are numbers below 0x10000; anything else passes as it came
            val old = (2 until 8).all { data[offset + it] == 0.toByte() }
            return if (old) OLD_FRAME else available
        }
        val length = (data[offset + 4].toInt() and 0xff) or ((data[offset + 5].toInt() and 0x7f) shl 8)
        // longer than anything the client sends: not a frame after all
        return if (NG_HEADER + length + NG_CRC > 8192) available else NG_HEADER + length + NG_CRC
    }
}
