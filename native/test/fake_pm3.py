#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""A minimal simulated Proxmark3 for tests: NG frames over a local socket or TCP.

    python3 native/test/fake_pm3.py --socket pm3-test     # client: -p socket:pm3-test
    python3 native/test/fake_pm3.py --tcp 18888           # client: -p tcp:127.0.0.1:18888
    python3 native/test/fake_pm3.py --udp 18888           # client: -p udp:127.0.0.1:18888

Answers ping, capabilities, version and antenna tuning; other commands get no
reply.  Every request is logged to stderr.  --silent answers nothing and
--caps-version N claims another firmware generation, to fail the handshake.
"""

import argparse
import socket
import struct
import sys
import threading

REQUEST_MAGIC = 0x61334D50   # PM3a
RESPONSE_MAGIC = 0x62334D50  # PM3b
POSTAMBLE = 0x3362           # b3, "no CRC"

CMD_HARDWARE_RESET = 0x0004
CMD_VERSION = 0x0107
CMD_STATUS = 0x0108
CMD_PING = 0x0109
CMD_CAPABILITIES = 0x0112
CMD_QUIT_SESSION = 0x0113
CMD_MEASURE_ANTENNA_TUNING = 0x0400

CAPABILITIES_VERSION = 14


def capabilities(baudrate=115200, max_data=624, is_rdv4=True, version=CAPABILITIES_VERSION):
    # packed struct capabilities_t of include/pm3_cmd.h
    bits = 0
    names = ["via_fpc", "via_usb", "flash", "smartcard", "fpc_usart", "fpc_dev", "fpc_host", "lf", "hitag",
             "em4x50", "em4x70", "zx8211", "hfsniff", "hfplot", "14a", "14b", "15693", "felica", "legic",
             "iclass", "seos", "nfcbarcode", "lcd", "hw_flash", "hw_smartcard", "is_rdv4", "fpga_flash",
             "i2c_eeprom", "is_pm5", "pm5_std_ant"]
    on = {"via_usb", "lf", "hitag", "em4x50", "em4x70", "zx8211", "hfsniff", "hfplot", "14a", "14b", "15693",
          "felica", "legic", "iclass", "nfcbarcode"}
    if is_rdv4:
        on |= {"flash", "smartcard", "hw_flash", "hw_smartcard", "is_rdv4"}
    for index, name in enumerate(names):
        if name in on:
            bits |= 1 << index
    return struct.pack("<BIIIHHB12s", version, baudrate, 40000, bits, max_data, 4096, 0, b"2s30vq100")


def response(cmd, data=b"", status=0, reason=0):
    header = struct.pack("<IHbbH", RESPONSE_MAGIC, len(data) | 0x8000, status, reason, cmd)
    return header + data + struct.pack("<H", POSTAMBLE)


def read_exact(conn, count):
    data = b""
    while len(data) < count:
        chunk = conn.recv(count - len(data))
        if not chunk:
            raise ConnectionError("closed")
        data += chunk
    return data


def serve(conn, log=True, silent=False, caps_version=CAPABILITIES_VERSION):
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
            if log:
                print(f"fake pm3: cmd 0x{cmd:04x} len {len(payload)}", file=sys.stderr, flush=True)
            if silent:
                continue
            if cmd == CMD_PING:
                conn.sendall(response(cmd, payload))
            elif cmd == CMD_CAPABILITIES:
                conn.sendall(response(cmd, capabilities(version=caps_version)))
            elif cmd == CMD_VERSION:
                text = b" [ ARM ]\n  Bootrom: Iceman/fake\n  OS:      Iceman/fake v4.0\n\0"
                body = struct.pack("<III", 0x270B0A40, 327680, len(text)) + text
                conn.sendall(response(cmd, body))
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


def serve_udp(port, **options):
    server = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    server.bind(("127.0.0.1", port))
    print("fake pm3: listening", file=sys.stderr, flush=True)
    peers = {}
    while True:
        data, address = server.recvfrom(65536)
        peer = peers.get(address)
        if peer is None:
            peer = peers[address] = UdpPeer(server, address)
            threading.Thread(target=serve, args=(peer,), kwargs=options, daemon=True).start()
        peer.feed(data)


def listen(args):
    if args.tcp:
        server = socket.socket()
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(("127.0.0.1", args.tcp))
    else:
        server = socket.socket(socket.AF_UNIX)
        server.bind("\0" + args.socket)
    server.listen(4)
    return server


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--socket", help="abstract namespace unix socket name")
    group.add_argument("--tcp", type=int, help="TCP port on 127.0.0.1")
    group.add_argument("--udp", type=int, help="UDP port on 127.0.0.1")
    parser.add_argument("--silent", action="store_true", help="read requests but never answer")
    parser.add_argument("--caps-version", type=int, default=CAPABILITIES_VERSION)
    args = parser.parse_args()
    options = {"silent": args.silent, "caps_version": args.caps_version}
    if args.udp:
        serve_udp(args.udp, **options)
    server = listen(args)
    print("fake pm3: listening", file=sys.stderr, flush=True)
    while True:
        conn, _ = server.accept()
        threading.Thread(target=serve, args=(conn,), kwargs=options, daemon=True).start()


if __name__ == "__main__":
    main()
