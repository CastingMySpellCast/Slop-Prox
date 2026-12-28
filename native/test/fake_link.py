#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""A reader for connection tests: the transports and failures the app must handle.

    python3 native/test/fake_link.py --tcp 18888           # client: -p tcp:127.0.0.1:18888
    python3 native/test/fake_link.py --udp 18888           # client: -p udp:127.0.0.1:18888
    python3 native/test/fake_link.py --ws 18888            # client: -p ws://127.0.0.1:18888

It answers ping, capabilities, version and antenna tuning, nothing else.
--silent answers nothing, --caps-version N claims another firmware generation so
the client refuses it, and --arm-source HASH reports firmware built from those
sources.  A line "silent" on its input makes it stop answering, as a reader does
that left the network.  Simulated cards are fake_pm3.py's business.
"""

import argparse
import base64
import hashlib
import socket
import struct
import sys
import threading

REQUEST_MAGIC = 0x61334D50   # PM3a
RESPONSE_MAGIC = 0x62334D50  # PM3b
POSTAMBLE = 0x3362           # b3, "no CRC"

CMD_HARDWARE_RESET = 0x0004
CMD_VERSION = 0x0107
CMD_PING = 0x0109
CMD_CAPABILITIES = 0x0112
CMD_MEASURE_ANTENNA_TUNING = 0x0400

CAPABILITIES_VERSION = 14
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


def capabilities(version):
    # packed struct capabilities_t of include/pm3_cmd.h
    names = ["via_fpc", "via_usb", "flash", "smartcard", "fpc_usart", "fpc_dev", "fpc_host", "lf", "hitag",
             "em4x50", "em4x70", "zx8211", "hfsniff", "hfplot", "14a", "14b", "15693", "felica", "legic",
             "iclass", "seos", "nfcbarcode", "lcd", "hw_flash", "hw_smartcard", "is_rdv4", "fpga_flash",
             "i2c_eeprom", "is_pm5", "pm5_std_ant"]
    on = {"via_usb", "lf", "hitag", "em4x50", "em4x70", "zx8211", "hfsniff", "hfplot", "14a", "14b", "15693",
          "felica", "legic", "iclass", "nfcbarcode"}
    bits = sum(1 << index for index, name in enumerate(names) if name in on)
    return struct.pack("<BIIIHHB12s", version, 115200, 40000, bits, 624, 4096, 0, b"2s30vq100")


def version_text(arm_source):
    if arm_source is None:
        os_line = "  OS:      Iceman/fake v4.0"
    else:
        # the client compares the nine characters before the end of this line
        os_line = f"  OS......... Iceman/fake v4.0 {arm_source}"
    return f" [ ARM ]\n  Bootrom: Iceman/fake\n{os_line}\n\0".encode()


def response(cmd, data=b""):
    header = struct.pack("<IHbbH", RESPONSE_MAGIC, len(data) | 0x8000, 0, 0, cmd)
    return header + data + struct.pack("<H", POSTAMBLE)


def read_exact(conn, count):
    data = b""
    while len(data) < count:
        chunk = conn.recv(count - len(data))
        if not chunk:
            raise ConnectionError("closed")
        data += chunk
    return data


def serve(conn, options):
    try:
        while True:
            magic = read_exact(conn, 4)
            if struct.unpack("<I", magic)[0] != REQUEST_MAGIC:
                # old style 544 byte frame: swallow the rest of it
                read_exact(conn, 544 - 4)
                continue
            length, cmd = struct.unpack("<HH", read_exact(conn, 4))
            payload = read_exact(conn, length & 0x7FFF)
            read_exact(conn, 2)
            print(f"fake link: cmd 0x{cmd:04x} len {len(payload)}", file=sys.stderr, flush=True)
            if options.silent:
                continue
            if cmd == CMD_PING:
                conn.sendall(response(cmd, payload))
            elif cmd == CMD_CAPABILITIES:
                conn.sendall(response(cmd, capabilities(options.caps_version)))
            elif cmd == CMD_VERSION:
                text = version_text(options.arm_source)
                conn.sendall(response(cmd, struct.pack("<III", 0x270B0A40, 327680, len(text)) + text))
            elif cmd == CMD_MEASURE_ANTENNA_TUNING:
                # v_lf125, v_lf134, v_lfconf, v_hf, peak_v, peak_f, results[256]
                body = struct.pack("<IIIIII", 24100, 21970, 0, 24580, 18420, 94) + bytes(256)
                conn.sendall(response(cmd, body))
            elif cmd == CMD_HARDWARE_RESET:
                return
    except (ConnectionError, OSError):
        pass
    finally:
        conn.close()


class UdpPeer:
    """One client of the UDP server, read as the byte stream serve() expects."""

    def __init__(self, server, address):
        self.server = server
        self.address = address
        self.pending = bytearray()
        self.arrived = threading.Condition()

    def feed(self, data):
        with self.arrived:
            self.pending += data
            self.arrived.notify()

    def recv(self, count):
        with self.arrived:
            while not self.pending:
                self.arrived.wait()
            data = bytes(self.pending[:count])
            del self.pending[:count]
            return data

    def sendall(self, data):
        self.server.sendto(data, self.address)

    def close(self):
        pass


class WebSocket:
    """The server side of RFC 6455, read as a byte stream. Client frames are masked."""

    def __init__(self, conn):
        self.conn = conn
        self.pending = bytearray()
        request = b""
        while b"\r\n\r\n" not in request:
            chunk = conn.recv(4096)
            if not chunk:
                raise ConnectionError("closed")
            request += chunk
        headers = dict(line.split(": ", 1) for line in request.decode().split("\r\n")[1:] if ": " in line)
        accept = base64.b64encode(hashlib.sha1((headers["Sec-WebSocket-Key"] + WS_GUID).encode()).digest())
        conn.sendall(b"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                     b"Connection: Upgrade\r\nSec-WebSocket-Accept: " + accept + b"\r\n\r\n")
        print("fake link: websocket " + request.split(b"\r\n")[0].decode(), file=sys.stderr, flush=True)

    def recv(self, count):
        while not self.pending:
            first, second = read_exact(self.conn, 2)
            length = second & 0x7F
            if length == 126:
                length = struct.unpack(">H", read_exact(self.conn, 2))[0]
            elif length == 127:
                length = struct.unpack(">Q", read_exact(self.conn, 8))[0]
            mask = read_exact(self.conn, 4) if second & 0x80 else bytes(4)
            data = bytes(byte ^ mask[i & 3] for i, byte in enumerate(read_exact(self.conn, length)))
            if first & 0x0F == 0x8:
                raise ConnectionError("closed")
            if first & 0x0F <= 0x2:
                self.pending += data
        data = bytes(self.pending[:count])
        del self.pending[:count]
        return data

    def sendall(self, data):
        size = len(data)
        length = bytes([size]) if size < 126 else bytes([126]) + struct.pack(">H", size)
        self.conn.sendall(bytes([0x82]) + length + data)

    def close(self):
        self.conn.close()


def watch_input(options):
    for line in sys.stdin:
        if line.strip() == "silent":
            options.silent = True
            print("fake link: silent now", file=sys.stderr, flush=True)


def serve_udp(port, options):
    server = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    server.bind(("127.0.0.1", port))
    print("fake pm3: listening", file=sys.stderr, flush=True)
    peers = {}
    while True:
        data, address = server.recvfrom(65536)
        peer = peers.get(address)
        if peer is None:
            peer = peers[address] = UdpPeer(server, address)
            threading.Thread(target=serve, args=(peer, options), daemon=True).start()
        peer.feed(data)


def serve_websocket(conn, options):
    try:
        link = WebSocket(conn)
    except (ConnectionError, KeyError, OSError, UnicodeDecodeError):
        conn.close()
        return
    serve(link, options)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--tcp", type=int, help="TCP port on 127.0.0.1")
    group.add_argument("--udp", type=int, help="UDP port on 127.0.0.1")
    group.add_argument("--ws", type=int, help="WebSocket port on 127.0.0.1")
    parser.add_argument("--silent", action="store_true", help="read requests but never answer")
    parser.add_argument("--caps-version", type=int, default=CAPABILITIES_VERSION)
    parser.add_argument("--arm-source", help="nine characters naming the firmware's sources")
    options = parser.parse_args()
    threading.Thread(target=watch_input, args=(options,), daemon=True).start()
    if options.udp:
        serve_udp(options.udp, options)
    server = socket.socket()
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("127.0.0.1", options.tcp or options.ws))
    server.listen(4)
    # the same line as fake_pm3.py, tests wait for it
    print("fake pm3: listening", file=sys.stderr, flush=True)
    target = serve_websocket if options.ws else serve
    while True:
        conn, _ = server.accept()
        threading.Thread(target=target, args=(conn, options), daemon=True).start()


if __name__ == "__main__":
    main()
