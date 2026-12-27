package dev.proxmark.pocket.diagnostics;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Three Proxmark3 NG hardware checks. The caller owns the socket and enforces
 * deadlines by closing it. Packet layouts follow RRG's pm3_cmd.h and appmain.c.
 */
public final class Diagnostics {
    private enum Check {
        PING(0x0109), VERSION(0x0107), ANTENNA(0x0400);

        final int id;
        Check(int id) { this.id = id; }
    }

    private static final int REQUEST = 0x61334d50;  // PM3a, little endian
    private static final int RESPONSE = 0x62334d50; // PM3b
    private static final int NG = 0x8000;
    private static final int MAX_PAYLOAD = 624; // Includes older 512-byte firmware.
    private static final byte[] EMPTY = new byte[0];
    private final DataInputStream input;
    private final OutputStream output;
    private final SecureRandom random = new SecureRandom();

    public Diagnostics(InputStream input, OutputStream output) {
        this.input = new DataInputStream(input);
        this.output = output;
    }

    public synchronized int ping() throws IOException {
        byte[] challenge = new byte[32];
        random.nextBytes(challenge);
        long start = System.nanoTime();
        byte[] echo = exchange(Check.PING, challenge);
        if (!Arrays.equals(challenge, echo)) throw new IOException("Proxmark3 ping did not match");
        return (int) ((System.nanoTime() - start + 999_999) / 1_000_000);
    }

    public synchronized Firmware firmware() throws IOException {
        return new Firmware(exchange(Check.VERSION, EMPTY));
    }

    /** Temporarily drives the LF and HF coils. Run with tags removed. */
    public synchronized Antenna antenna() throws IOException {
        return new Antenna(exchange(Check.ANTENNA, EMPTY));
    }

    public static final class Firmware {
        public final String version;
        public final long chipId, usedBytes, totalBytes;

        private Firmware(byte[] data) throws IOException {
            if (data.length < 12) throw new IOException("Incomplete firmware header");
            ByteBuffer fields = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            chipId = fields.getInt() & 0xffffffffL;
            usedBytes = fields.getInt() & 0xffffffffL;
            int length = fields.getInt(); // Includes the terminating NUL.
            if (length < 2 || length > fields.remaining() || data[12 + length - 1] != 0) {
                throw new IOException("Invalid firmware text length");
            }
            version = new String(data, 12, length - 1, StandardCharsets.UTF_8)
                    .replaceAll("\\x1B\\[[0-?]*[ -/]*[@-~]", "") // terminal colors
                    .replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "").trim();
            if (version.isEmpty()) throw new IOException("Missing firmware version");
            fields.position(12 + length);
            // Recent firmware appends the flash size after the version text.
            totalBytes = fields.remaining() >= 4 ? fields.getInt() & 0xffffffffL : -1;
        }
    }

    public static final class Antenna {
        public final int lf125Mv, lf134Mv, hfMv, peakMv, peakDivider;
        /** Unsigned LF samples indexed by divider. Each step represents 512 mV. */
        public final int[] curve = new int[256];

        private Antenna(byte[] data) throws IOException {
            if (data.length != 284) throw new IOException("Unexpected antenna report length");
            ByteBuffer fields = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            lf134Mv = fields.getInt(0);
            lf125Mv = fields.getInt(4);
            hfMv = fields.getInt(12);
            int highest = 0;
            for (int i = 0; i < curve.length; i++) {
                curve[i] = data[28 + i] & 0xff;
                highest = Math.max(highest, curve[i]);
            }
            // Firmware up to at least v4.9237 leaves both peak fields uninitialized
            // when the sweep reads zero, as with a missing LF antenna.
            peakMv = highest == 0 ? 0 : fields.getInt(16);
            peakDivider = highest == 0 ? 0 : fields.getInt(20);
            if (lf134Mv < 0 || lf125Mv < 0 || hfMv < 0 || peakMv < 0 ||
                    (peakDivider != 0 && (peakDivider < 19 || peakDivider > 255))) {
                throw new IOException("Invalid antenna measurements");
            }
        }
    }

    private byte[] exchange(Check check, byte[] payload) throws IOException {
        ByteBuffer tx = ByteBuffer.allocate(8 + payload.length + 2).order(ByteOrder.LITTLE_ENDIAN);
        tx.putInt(REQUEST).putShort((short) (NG | payload.length)).putShort((short) check.id);
        tx.put(payload);
        // RRG sends CRC-A high byte first, unlike the little-endian header.
        tx.order(ByteOrder.BIG_ENDIAN).putShort((short) crcA(tx.array(), tx.position()));
        output.write(tx.array());
        output.flush();

        byte[] frame = new byte[10 + MAX_PAYLOAD];
        ByteBuffer header = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(0, RESPONSE);
        while (true) {
            // Serial bridges can send connection text before the first reply.
            int magic = 0;
            while (magic != RESPONSE) magic = (magic >>> 8) | (input.readUnsignedByte() << 24);
            input.readFully(frame, 4, 6);
            int size = header.getShort(4) & 0xffff;
            int length = size & 0x7fff;
            if (length > MAX_PAYLOAD) throw new IOException("Oversized Proxmark3 reply");
            input.readFully(frame, 10, length);
            int trailer = input.readUnsignedShort();
            // RRG also permits the literal bytes 'b3' on links without CRC.
            if (trailer != 0x6233 && trailer != crcA(frame, 10 + length)) {
                throw new IOException("Proxmark3 checksum failed");
            }
            if (header.getShort(8) != check.id) continue; // Asynchronous debug messages.
            if ((size & NG) == 0) throw new IOException("Expected a Proxmark3 NG reply");
            if (frame[6] != 0) throw new IOException("Proxmark3 returned status " + frame[6]);
            return Arrays.copyOfRange(frame, 10, 10 + length);
        }
    }

    private static int crcA(byte[] bytes, int length) {
        int crc = 0x6363;
        for (int i = 0; i < length; i++) {
            crc ^= bytes[i] & 0xff;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc >>> 1) ^ ((crc & 1) == 0 ? 0 : 0x8408);
            }
        }
        return crc;
    }
}
