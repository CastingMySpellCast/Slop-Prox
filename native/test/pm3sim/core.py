# SPDX-License-Identifier: GPL-3.0-or-later
"""Wire protocol and device state of the simulated reader.

Command and error numbers are read from the pinned include/pm3_cmd.h, so they
cannot drift from the client under test.

A handler is registered with @on("CMD_NAME") and called as handler(dev, pkt).
It answers with dev.reply(...); a handler that sends nothing leaves the client
waiting, like firmware that ignores a command. A card model is registered with
@card("name") on a factory returning a Card; the antennas hold at most one HF
and one LF card (dev.hf, dev.lf), or None.
"""
import re
import socket
import struct
import sys
import time
from pathlib import Path

REQUEST_MAGIC = 0x61334D50    # PM3a
RESPONSE_MAGIC = 0x62334D50   # PM3b
REQUEST_POSTAMBLE = 0x3361
RESPONSE_POSTAMBLE = 0x3362   # "no CRC"
MAX_DATA = 624
OLD_FRAME = 544               # u64 cmd, u64 arg[3], 512 bytes
BIGBUF_SIZE = 40000
EML_SIZE = 4096

HEADER = Path(__file__).resolve().parents[3] / "third_party/proxmark3/include/pm3_cmd.h"


def _constants():
    text = HEADER.read_text()
    found = {}
    for name, value in re.findall(r"^#define\s+((?:CMD|PM3|FLAG)_\w+)\s+(-?(?:0x[0-9A-Fa-f]+|\d+)|CMD_\w+)\b", text, re.M):
        found[name] = found[value] if value.startswith("CMD_") else int(value, 0)
    return found


C = _constants()
CMD_NAMES = {v: k for k, v in C.items() if k.startswith("CMD_")}
SUCCESS = C["PM3_SUCCESS"]

HANDLERS = {}
CARDS = {}


def on(*names):
    def register(function):
        for name in names:
            number = C[name]
            if number in HANDLERS:
                raise ValueError(f"two handlers for {name}")
            HANDLERS[number] = function
        return function
    return register


def card(name):
    def register(factory):
        CARDS[name] = factory
        return factory
    return register


class Card:
    """Base of card models. band is "hf" or "lf"."""
    band = "hf"


class Packet:
    def __init__(self, cmd, data, ng, args=(0, 0, 0)):
        self.cmd = cmd
        self.data = data        # payload; for mix and old frames without the three args
        self.ng = ng
        self.args = args        # arg0..arg2 of mix and old frames
        self.recorded = False

    def unpack(self, fmt):
        """struct.unpack_from on the payload, zero filled like the firmware's buffer."""
        size = struct.calcsize(fmt)
        return struct.unpack_from(fmt, self.data + bytes(max(0, size - len(self.data))))


class Device:
    """One reader. Lives as long as the server, so writes persist across connections."""

    def __init__(self, hf=None, lf=None, log=True):
        self.hf = hf
        self.lf = lf
        self.log = log
        self.bigbuf = bytearray(BIGBUF_SIZE)
        self.eml = bytearray(EML_SIZE)
        self.trace = bytearray()
        self.clock = 0             # trace timestamp, in carrier cycles
        self.store = {}            # per module state, keyed by module name
        self.conn = None
        self.inbox = []            # packets received while a handler was waiting
        self.half_close = False    # on a reset keep the link and stop reading it

    # -- replies --------------------------------------------------------------
    def reply(self, cmd, data=b"", status=SUCCESS, reason=-1, ng=True):
        cmd = C[cmd] if isinstance(cmd, str) else cmd
        status = C[status] if isinstance(status, str) else status
        data = bytes(data)
        if len(data) > MAX_DATA:
            raise ValueError(f"reply of {len(data)} bytes to 0x{cmd:04x}")
        length = len(data) | (0x8000 if ng else 0)
        header = struct.pack("<IHbbH", RESPONSE_MAGIC, length, status, reason, cmd)
        self.conn.sendall(header + data + struct.pack("<H", RESPONSE_POSTAMBLE))

    def reply_mix(self, cmd, arg0=0, arg1=0, arg2=0, data=b"", status=SUCCESS):
        """An NG frame without the ng bit: three u64 arguments, then the data."""
        self.reply(cmd, struct.pack("<QQQ", arg0, arg1, arg2) + bytes(data), status=status, ng=False)

    def reply_old(self, cmd, arg0=0, arg1=0, arg2=0, data=b""):
        cmd = C[cmd] if isinstance(cmd, str) else cmd
        self.conn.sendall(struct.pack("<QQQQ512s", cmd, arg0, arg1, arg2, bytes(data)))

    def download(self, request, done, chunk, memory, extra=0, status=SUCCESS):
        """Bulk download: download_req_t in, download_chunk_t frames and download_done_t out."""
        start, count = request.unpack("<II")
        part = bytes(memory[start:start + count])
        part += bytes(count - len(part))
        for offset in range(0, count, MAX_DATA - 4):
            self.reply(chunk, struct.pack("<I", offset) + part[offset:offset + MAX_DATA - 4])
        self.reply(done, struct.pack("<II", count, extra), status=status)

    # -- waiting --------------------------------------------------------------
    def break_requested(self, seconds=0.0):
        """Waits, returning True if the client sent CMD_BREAK_LOOP meanwhile.

        Long running commands (sniff, sim, tune) use this as the device's button."""
        deadline = time.monotonic() + seconds
        while True:
            packet = receive(self.conn, max(0.0, deadline - time.monotonic()))
            if packet is None:
                if time.monotonic() >= deadline:
                    return False
                continue
            self.record(packet)
            if packet.cmd == C["CMD_BREAK_LOOP"]:
                return True
            self.inbox.append(packet)

    # -- trace ----------------------------------------------------------------
    def clear_trace(self):
        self.trace = bytearray()
        self.clock = 0

    def log_trace(self, data, is_tag, parity=None, duration=None, gap=1200):
        """Appends a tracelog_hdr_t entry. parity defaults to ISO 14443-A odd parity."""
        data = bytes(data)
        if not data:
            return
        if parity is None:
            parity = odd_parity(data)
        duration = duration or len(data) * 9 * 128
        self.clock += gap
        self.trace += struct.pack("<IHH", self.clock, min(duration, 0xFFFF),
                                  len(data) | (0x8000 if is_tag else 0))
        self.trace += data + bytes(parity)
        self.clock += duration

    def record(self, packet):
        packet.recorded = True
        if self.log:
            print(f"fake pm3: cmd 0x{packet.cmd:04x} len {len(packet.data)} "
                  f"{CMD_NAMES.get(packet.cmd, '?')}", file=sys.stderr, flush=True)


def odd_parity(data):
    """Parity bytes, MSB first, one bit per data byte, as the firmware packs them."""
    out = bytearray((len(data) + 7) // 8)
    for i, byte in enumerate(data):
        if bin(byte).count("1") % 2 == 0:
            out[i // 8] |= 0x80 >> (i % 8)
    return bytes(out)


def crc16_a(data, init=0x6363):
    crc = init
    for byte in data:
        byte ^= crc & 0xFF
        byte = (byte ^ (byte << 4)) & 0xFF
        crc = ((crc >> 8) ^ (byte << 8) ^ (byte << 3) ^ (byte >> 4)) & 0xFFFF
    return struct.pack("<H", crc)


def crc16_x25(data):
    """CRC of ISO 14443-B, ISO 15693 and iCLASS answers (15693 flavour)."""
    crc = 0xFFFF
    for byte in data:
        crc ^= byte
        for _ in range(8):
            crc = (crc >> 1) ^ 0x8408 if crc & 1 else crc >> 1
    return struct.pack("<H", crc ^ 0xFFFF)


def _read_exact(conn, count):
    data = b""
    while len(data) < count:
        chunk = conn.recv(count - len(data))
        if not chunk:
            raise ConnectionError("closed")
        data += chunk
    return data


def receive(conn, timeout=None):
    """The next command, or None if nothing arrives within timeout seconds."""
    conn.settimeout(timeout if timeout is None else max(timeout, 0.001))
    try:
        first = conn.recv(1)
    except (TimeoutError, BlockingIOError):
        return None
    finally:
        conn.settimeout(None)
    if not first:
        raise ConnectionError("closed")
    head = first + _read_exact(conn, 3)
    if struct.unpack("<I", head)[0] != REQUEST_MAGIC:
        frame = head + _read_exact(conn, OLD_FRAME - 4)
        cmd, a0, a1, a2 = struct.unpack_from("<QQQQ", frame)
        return Packet(cmd & 0xFFFF, frame[32:], False, (a0, a1, a2))
    length, cmd = struct.unpack("<HH", _read_exact(conn, 4))
    ng = bool(length & 0x8000)
    payload = _read_exact(conn, length & 0x7FFF)
    if _read_exact(conn, 2) != struct.pack("<H", REQUEST_POSTAMBLE):
        # like the firmware, drop a frame without the "no CRC" mark the client sends on these links
        print(f"fake pm3: dropped 0x{cmd:04x}, bad postamble", file=sys.stderr, flush=True)
        return None
    if not ng and len(payload) >= 24:
        return Packet(cmd, payload[24:], False, struct.unpack_from("<QQQ", payload))
    return Packet(cmd, payload, ng)


def serve(dev, conn):
    dev.conn = conn
    dev.inbox = []
    try:
        while True:
            packet = dev.inbox.pop(0) if dev.inbox else receive(conn)
            if packet is None:
                continue
            if not packet.recorded:
                dev.record(packet)
            if packet.cmd == C["CMD_HARDWARE_RESET"]:
                if dev.half_close:
                    # a link that takes nothing more: the client's next write fails
                    conn.shutdown(socket.SHUT_RD)
                    time.sleep(3600)
                return
            handler = HANDLERS.get(packet.cmd)
            if handler is None:
                print(f"fake pm3: unhandled {CMD_NAMES.get(packet.cmd, hex(packet.cmd))}",
                      file=sys.stderr, flush=True)
                continue
            handler(dev, packet)
    except (ConnectionError, OSError):
        pass
    finally:
        conn.close()
