package dev.proxmark.pocket.diagnostics;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.Arrays;

import static org.junit.Assert.*;

public class DiagnosticsTest {
    // Synthetic, independently checksummed NG packets. Header numbers are
    // little endian. The final two checksum bytes are in network order.
    private static final String VERSION = "504d33622b800000070101efcdab000005001b000000"
            + "205b1b5b33326d41524d1b5b306d5d0d0a2076342e323333343600000008002f92";
    private static final String OLD_VERSION = "504d336210800000070101efcdab0000050004000000504d33006233";
    private final ByteArrayOutputStream sent = new ByteArrayOutputStream();

    @Test public void pingRequiresFreshMatchingEcho() throws IOException {
        // Echo the first challenge twice to simulate a stale second response.
        ByteArrayInputStream echo = new ByteArrayInputStream(new byte[44]) {
            @Override public synchronized int read() {
                if (pos == 0 && buf[0] == 0) {
                    byte[] header = hex("504d3362208000000901");
                    System.arraycopy(header, 0, buf, 0, header.length);
                    System.arraycopy(sent.toByteArray(), 8, buf, 10, 32);
                    buf[42] = 'b';
                    buf[43] = '3';
                }
                return super.read();
            }
        };
        Diagnostics diagnostics = new Diagnostics(echo, sent);
        assertTrue(diagnostics.ping() >= 0);
        assertEquals(42, sent.size());
        assertArrayEquals(hex("504d336120800901"), Arrays.copyOf(sent.toByteArray(), 8));
        echo.reset();
        assertThrows(IOException.class, diagnostics::ping);
        assertEquals(84, sent.size());
    }

    @Test public void firmwareHandlesNoiseAndFragmentedReplies() throws IOException {
        // The bridge starts with noise, then a different reply, then our version.
        byte[] stream = hex("004f4b0a50504d33620080000009016233" + VERSION);
        ByteArrayInputStream fragments = new ByteArrayInputStream(stream) {
            @Override public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, 2));
            }
        };
        Diagnostics.Firmware info = new Diagnostics(fragments, sent).firmware();
        assertArrayEquals(hex("504d336100800701b3cd"), sent.toByteArray());
        assertEquals(0xabcdef01L, info.chipId);
        assertEquals(0x50000L, info.usedBytes);
        assertEquals(0x80000L, info.totalBytes);
        assertEquals("[ARM]\n v4.23346", info.version);
    }

    @Test public void olderFirmwareCanOmitFlashSizeAndCrc() throws IOException {
        Diagnostics.Firmware info = device(OLD_VERSION).firmware();
        assertEquals("PM3", info.version);
        assertEquals(-1, info.totalBytes);
    }

    @Test public void antennaParsesUnsignedCurveAndDistinctVoltages() throws IOException {
        byte[] report = Arrays.copyOf(hex("504d33621c8100000004f82a0000e02e00004c1d0000"
                + "ac0d0000009001005f00000058000000"), 296);
        report[38 + 19] = 1;
        report[38 + 95] = (byte) 200;
        report[38 + 255] = 2;
        report[294] = (byte) 0xa5;
        report[295] = 0x1f;
        Diagnostics.Antenna reading = new Diagnostics(new ByteArrayInputStream(report), sent).antenna();
        assertArrayEquals(hex("504d336100800004a968"), sent.toByteArray());
        assertEquals(12000, reading.lf125Mv);
        assertEquals(11000, reading.lf134Mv);
        assertEquals(3500, reading.hfMv);
        assertEquals(102400, reading.peakMv);
        assertEquals(95, reading.peakDivider);
        assertEquals(256, reading.curve.length);
        assertEquals(1, reading.curve[19]);
        assertEquals(200, reading.curve[95]);
        assertEquals(2, reading.curve[255]);
    }

    @Test public void deadLfAntennaIgnoresUninitializedPeak() throws IOException {
        // Older firmware sends stack garbage in the peak fields if every sample is zero.
        byte[] report = Arrays.copyOf(hex("504d33621c8100000004" + "00000000" + "00000000" + "00000000"
                + "ac0d0000" + "efbeadde" + "efbeadde" + "58000000"), 296);
        report[294] = 'b';
        report[295] = '3';
        Diagnostics.Antenna reading = new Diagnostics(new ByteArrayInputStream(report), sent).antenna();
        assertEquals(0, reading.peakMv);
        assertEquals(0, reading.peakDivider);
        assertEquals(3500, reading.hfMv);
        // The same fields are still validated when the sweep saw a signal.
        report[38 + 95] = 1;
        assertThrows(IOException.class,
                new Diagnostics(new ByteArrayInputStream(report), sent)::antenna);
    }

    @Test public void rejectsCorruptionAndTruncation() {
        assertThrows(IOException.class, device(VERSION.replace("2f92", "922f"))::firmware);
        assertThrows(EOFException.class, device(VERSION.substring(0, 52))::firmware);
        assertThrows(EOFException.class, device(VERSION.substring(0, VERSION.length() - 2))::firmware);
    }

    @Test public void rejectsBadStatusAndMalformedPayloads() {
        assertThrows(IOException.class, device(OLD_VERSION.replace("10800000", "1080feff"))::firmware);
        assertThrows(IOException.class, device(OLD_VERSION.replace("10800000", "10000000"))::firmware);
        assertThrows(IOException.class, device(OLD_VERSION.replace("04000000", "ffffff7f"))::firmware);
        assertThrows(IOException.class, device(OLD_VERSION.replace("33006233", "33346233"))::firmware);
        assertThrows(IOException.class, device("504d33620080000000046233")::antenna);
        IOException tooLarge = assertThrows(IOException.class, device("504d3362718200000701")::firmware);
        assertFalse(tooLarge instanceof EOFException); // Reject before reading 625 payload bytes.
    }

    private Diagnostics device(String input) {
        return new Diagnostics(new ByteArrayInputStream(hex(input)), sent);
    }

    private static byte[] hex(String input) {
        byte[] result = new byte[input.length() / 2];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) Integer.parseInt(input.substring(2 * i, 2 * i + 2), 16);
        }
        return result;
    }
}
