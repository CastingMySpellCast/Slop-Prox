#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Lengths that come from a card or a file, fed to the patched client.

A simulated passport chip, crafted passport dumps, crafted JPEG2000 images, a
DESFire card that answers more than a real one and crafted NDEF records; and
checks of other fixes the client carries (Thinfilm, MQTT, T55xx, scripts, `!`).

    python3 native/host.py
    python3 native/test/test_card_data.py [--build app/build/pm3-host]
"""

import argparse
import hashlib
import itertools
import json
import os
import random
import re
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import unittest.mock
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.dont_write_bytecode = True

from pm3sim import core  # noqa: E402
import pm3sim.mifare  # noqa: E402,F401  the ISO 14443-A select
from pm3sim import iclass, ultralight  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
BUILD = ROOT / "app/build/pm3-host"
MAX_FILE = 70000     # EMRTD_MAX_FILE_SIZE

CARD_ACCESS, COM, SOD = 0x011C, 0x011E, 0x011D
DG1, DG2, DG5, DG13 = 0x0101, 0x0102, 0x0105, 0x010D
NAMES = {CARD_ACCESS: "EF_CardAccess", COM: "EF_COM", SOD: "EF_SOD", DG1: "EF_DG1", DG2: "EF_DG2",
         DG5: "EF_DG5", 0x0107: "EF_DG7", 0x010B: "EF_DG11", 0x010C: "EF_DG12", DG13: "EF_DG13"}


def tlv(tag, value, length=None):
    """length overrides the real one, to make the header lie."""
    head = tag.to_bytes(2 if tag > 0xFF else 1, "big")
    length = len(value) if length is None else length
    if length < 0x80:
        head += bytes([length])
    else:
        size = (length.bit_length() + 7) // 8
        head += bytes([0x80 | size]) + length.to_bytes(size, "big")
    return head + value


def ef_com(tags=(0x61,)):
    return tlv(0x60, tlv(0x5F01, b"0107") + tlv(0x5F36, b"040000") + tlv(0x5C, bytes(tags)))


MRZ = (b"P<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<<<<<"
       b"L898902C36UTO7408122F1204159ZE184226B<<<<<10")
EF_DG1 = tlv(0x61, tlv(0x5F1F, MRZ))

SHA256 = bytes.fromhex("0609608648016503040201") + b"\x05\x00"


def ef_sod(entries=((1, bytes(32)),), algo=SHA256, listed=None):
    """listed replaces the encoded hash list."""
    hashes = listed if listed is not None else b"".join(tlv(0x30, tlv(0x02, number.to_bytes(1, "big") if isinstance(number, int) else number)
                          + tlv(0x04, digest)) for number, digest in entries)
    security_object = tlv(0x30, tlv(0x02, b"\x00") + tlv(0x30, algo) + tlv(0x30, hashes))
    content = tlv(0x30, tlv(0x06, b"\x67\x81\x08\x01\x01\x01") + tlv(0xA0, tlv(0x04, security_object)))
    signed = tlv(0x30, tlv(0x02, b"\x03") + tlv(0x31, b"") + content)
    return tlv(0x77, tlv(0x30, tlv(0x06, b"\x2a\x86\x48\x86\xf7\x0d\x01\x07\x02") + tlv(0xA0, signed)))


class Chip(core.Card):
    """An ISO 14443-4 passport without access control. It answers what it is
    asked, so a file whose header claims more than it holds just ends early."""
    uid = bytes.fromhex("08123456")
    atqa = (0x04, 0x00)
    sak = 0x20
    odd_read = True

    def __init__(self, files):
        self.files = files
        self.selected = b""

    def apdu(self, command):
        ins, p1, p2 = command[1], command[2], command[3]
        if ins == 0xA4:
            if p1 == 0x04:  # the applet, by name
                return b"\x90\x00"
            file_id = int.from_bytes(command[5:7], "big")
            if file_id not in self.files:
                return b"\x6a\x82"
            self.selected = self.files[file_id]
            return b"\x90\x00"
        if ins == 0xB0:
            if p1 & 0x80:  # a short file identifier, not a high offset
                return b"\x6a\x82"
            offset = p1 << 8 | p2
            return self.selected[offset:offset + (command[-1] or 256)] + b"\x90\x00"
        if ins == 0xB1 and self.odd_read:
            offset = int.from_bytes(command[7:5 + command[4]], "big")  # DO'54'
            data = self.selected[offset:offset + command[-1] - 2]
            return bytes([0x53, len(data)]) + data + b"\x90\x00"
        return b"\x6d\x00"


class DesfireChip(core.Card):
    """A DESFire that answers each command with the frames it was given, asking to
    be asked for more (0xAF) while there are any."""
    uid = bytes.fromhex("04112233445566")
    atqa = (0x44, 0x03)
    sak = 0x20

    def __init__(self, replies):
        self.replies = {0x5A: [b""], **replies}  # SelectApplication
        self.queue, self.held = iter(()), None

    def frame(self, command):
        """(status, payload) for a native command byte."""
        if command != 0xAF:
            self.queue = iter(self.replies.get(command, ()))
            self.held = next(self.queue, None)
        if self.held is None:
            return 0x1C, b""  # illegal command
        payload, self.held = self.held, next(self.queue, None)
        return (0x00 if self.held is None else 0xAF), payload

    def apdu(self, command):
        """Native command wrapped in an ISO 7816 APDU."""
        status, payload = self.frame(command[1])
        return payload + bytes([0x91, status])

    def block(self, data):
        """Native command in an ISO 14443-4 block: PCB, CID, command."""
        status, payload = self.frame(data[2])
        return data[:2] + bytes([status]) + payload


def serve_chip(chip):
    """The simulator with the chip on its antenna, on a free port."""
    number = core.C["CMD_HF_ISO14443A_READER"]
    reader = core.HANDLERS[number]

    def apdu_or_reader(dev, packet):
        flags, _, _, length, _ = packet.unpack("<IIIHH")
        data = packet.data[16:16 + length]
        answer = None
        if isinstance(dev.hf, (Chip, DesfireChip)) and flags & 4:  # ISO14A_APDU
            answer = dev.hf.apdu(data)
        elif isinstance(dev.hf, DesfireChip) and flags & 8 and not flags & 1:  # a block, ISO14A_RAW
            answer = dev.hf.block(data)
        if answer is None:
            reader(dev, packet)
        else:
            answer += b"\x00\x00"  # CRC
            dev.reply(number, struct.pack("<HBB", len(answer), 0, 0) + answer)

    core.HANDLERS[number] = apdu_or_reader
    server = socket.socket()
    server.bind(("127.0.0.1", 0))
    server.listen(1)

    def run():
        try:
            conn, _ = server.accept()
        except OSError:
            return
        core.serve(core.Device(hf=chip, log=False), conn)
        core.HANDLERS[number] = reader

    threading.Thread(target=run, daemon=True).start()
    return server


def serve(test, handlers):
    """The simulator on a free port, answering these commands its own way."""
    numbers = {core.C[name]: handler for name, handler in handlers.items()}
    previous = {number: core.HANDLERS.get(number) for number in numbers}
    core.HANDLERS.update(numbers)
    server = socket.socket()
    server.bind(("127.0.0.1", 0))
    server.listen(1)

    def run():
        try:
            conn, _ = server.accept()
        except OSError:
            return
        core.serve(core.Device(log=False), conn)

    def restore():
        server.close()
        for number, handler in previous.items():
            if handler is None:
                core.HANDLERS.pop(number, None)
            else:
                core.HANDLERS[number] = handler

    test.addCleanup(restore)
    threading.Thread(target=run, daemon=True).start()
    return f"tcp:127.0.0.1:{server.getsockname()[1]}"


class Fudan(core.Card):
    """An FM11RF008M: 64 blocks of 4 bytes, read without authentication."""
    uid = bytes.fromhex("A1B2C3D4")
    atqa = (0x08, 0x00)
    sak = 0x0A
    memory = bytes((i * 7) & 0xFF for i in range(256))

    def raw(self, command):
        if command[:1] != b"\x30":
            return b""
        return self.memory[command[1] * 4:command[1] * 4 + 4]


def serve_card(test, card):
    """The simulator on a free port with this card on the antenna."""
    server = socket.socket()
    server.bind(("127.0.0.1", 0))
    server.listen(1)
    test.addCleanup(server.close)

    def run():
        try:
            conn, _ = server.accept()
        except OSError:
            return
        core.serve(core.Device(hf=card, log=os.environ.get("SIM_LOG") == "1"), conn)

    threading.Thread(target=run, daemon=True).start()
    return f"tcp:127.0.0.1:{server.getsockname()[1]}"


class Base(unittest.TestCase):
    def setUp(self):
        home = tempfile.TemporaryDirectory()
        self.addCleanup(home.cleanup)
        self.home = Path(home.name)

    def client(self, *arguments, environment=None):
        """Returns (exit code, output, peak resident memory in MiB)."""
        env = {**os.environ, "HOME": str(self.home), "PM3_SHARE_DIR": str(BUILD / "share"), **(environment or {})}
        env.pop("PM3_APP_MARKERS", None)
        log = self.home / "output.txt"
        with open(log, "wb") as out:
            process = subprocess.Popen([str(BUILD / "proxmark3"), *arguments], stdin=subprocess.DEVNULL,
                                       stdout=out, stderr=subprocess.STDOUT, env=env, cwd=self.home)
            timer = threading.Timer(120, process.kill)
            timer.start()
            _, status, usage = os.wait4(process.pid, 0)
            timer.cancel()
        process.returncode = os.waitstatus_to_exitcode(status)
        peak = usage.ru_maxrss / (1024 if sys.platform.startswith("linux") else 1024 * 1024)
        return process.returncode, log.read_text(errors="replace"), peak

    def assertSurvived(self, code, output):
        self.assertGreaterEqual(code, 0, f"client killed by signal {-code}\n{output[-2000:]}")


class FudanDump(Base):
    """`hf fudan`: a whole card to a file and back."""

    def run_on_card(self, command):
        code, output, _ = self.client("-p", serve_card(self, Fudan()), "-c", command)
        self.assertSurvived(code, output)
        return output

    def test_dump_saves_the_blocks_in_both_files(self):
        output = self.run_on_card("hf fudan dump -f card")
        self.assertEqual((self.home / "card.bin").read_bytes(), Fudan.memory, output)
        saved = json.loads((self.home / "card.json").read_text())
        self.assertEqual(saved["Card"]["UID"], "A1B2C3D4")
        self.assertEqual(saved["Card"]["SAK"], "0A")
        self.assertEqual(len(saved["blocks"]), 64)
        self.assertEqual("".join(saved["blocks"][str(i)] for i in range(64)), Fudan.memory.hex().upper())

    def test_a_full_json_dump_opens_and_shows_every_block(self):
        blocks = {str(i): Fudan.memory[i * 4:i * 4 + 4].hex() for i in range(64)}
        (self.home / "full.json").write_text(json.dumps({"FileType": "fudan", "blocks": blocks}))
        code, output, _ = self.client("-c", "hf fudan view -f full.json")
        self.assertSurvived(code, output)
        self.assertNotIn("exceeded", output)
        self.assertRegex(output, r" 63 \| " + " ".join(f"{b:02X}" for b in Fudan.memory[252:]))

    def test_a_json_dump_with_too_many_blocks_is_refused(self):
        blocks = {str(i): "00112233" for i in range(65)}
        (self.home / "long.json").write_text(json.dumps({"FileType": "fudan", "blocks": blocks}))
        code, output, _ = self.client("-c", "hf fudan view -f long.json")
        self.assertSurvived(code, output)
        self.assertIn("exceeded", output)


class IclassView(Base):
    def test_a_dump_of_256_blocks_shows_all_of_them(self):
        data = bytearray((i // 8) & 0xFF for i in range(2048))
        data[13] = 0x80  # 255 blocks of application memory
        (self.home / "ic.bin").write_bytes(data)
        code, output, _ = self.client("-c", "hf iclass view -f ic.bin")
        self.assertSurvived(code, output)
        self.assertRegex(output, r"254/0xFE \| FE FE")


class UltralightWrites(Base):
    """What `hf mfu restore` and `wipe` write, upstream's fixes after the pin."""

    def tag(self, pages=45, version="0004040201000f03"):
        tag = ultralight.Ultralight(pages, version, "e1101200")
        tag.written, tag.attempts = [], []
        write = tag.write

        def record(page, data):
            tag.written.append(page)
            return write(page, data)

        tag.write = record
        return tag

    def dump(self, tag):
        header = tag.version + bytes(3) + bytes([len(tag.pages) - 1]) + bytes(32) + bytes(12)
        (self.home / "dump.bin").write_bytes(header + b"".join(bytes([0x5A] * 4) if 4 <= i else bytes(page)
                                                              for i, page in enumerate(tag.pages)))

    def run_on(self, tag, command):
        def no_back_door(dev, packet):  # wipe asks for a magic tag's first
            dev.reply(packet.cmd, status="PM3_ECARDEXCHANGE")

        number = core.C["CMD_HF_MIFARE_READBL_EX"]
        self.assertNotIn(number, core.HANDLERS)
        core.HANDLERS[number] = no_back_door
        try:
            code, output, _ = self.client("-p", serve_card(self, tag), "-c", command)
        finally:
            del core.HANDLERS[number]
        self.assertSurvived(code, output)
        return output

    def test_restore_writes_the_user_memory_only(self):
        tag = self.tag()
        self.dump(tag)
        output = self.run_on(tag, "hf mfu restore -f dump.bin")
        self.assertEqual(tag.written, list(range(4, 40)), output)

    def test_restore_of_a_plain_ultralight_writes_every_user_page(self):
        tag = self.tag(16, None)
        header = bytes(11) + bytes([15]) + bytes(44)
        (self.home / "dump.bin").write_bytes(header + b"".join(map(bytes, tag.pages[:4])) + bytes([0x5A] * 48))
        output = self.run_on(tag, "hf mfu restore -f dump.bin")
        self.assertEqual(tag.written, list(range(4, 16)), output)

    def test_restore_with_a_wrong_password_writes_nothing(self):
        tag = self.tag()
        self.dump(tag)
        output = self.run_on(tag, "hf mfu restore -f dump.bin -k 01020304")
        self.assertEqual(tag.attempts, [], output)  # each try counts against a limited tag

    def test_restore_stops_at_the_end_of_a_short_dump(self):
        for pages in (4, 8):
            with self.subTest(pages=pages):
                tag = self.tag()
                self.dump(tag)
                whole = (self.home / "dump.bin").read_bytes()
                short = bytearray(whole[:56 + pages * 4])
                short[11] = pages - 1
                (self.home / "dump.bin").write_bytes(short)
                output = self.run_on(tag, "hf mfu restore -f dump.bin")
                self.assertEqual(list(range(4, pages)), tag.written, output[-1500:])

    def test_wipe_leaves_the_tag_writable(self):
        tag = self.tag()
        output = self.run_on(tag, "hf mfu wipe -k FFFFFFFF")
        self.assertIn(4, tag.written, output)
        self.assertEqual(tag.pages[41][3], 0xFF, output)  # AUTH0: no page is protected


class Windows(Base):
    """What the plot and picture windows of the app are fed."""

    def test_apply_after_autocorrelation_found_nothing_keeps_the_trace(self):
        noise = random.Random(1)
        trace = "".join(f"{noise.randrange(-100, 100)}\n" for _ in range(2000))
        (self.home / "noise.pm3").write_text(trace)
        code, output, _ = self.client("-c", "data load -f noise.pm3; data gui autocorr 500; data gui apply; "
                                            "data save -f out")
        self.assertSurvived(code, output)
        self.assertIn("No repeating pattern", output)
        self.assertEqual((self.home / "out.pm3").read_text().split(), trace.split(), output)

    def test_clearing_the_picture_window_deletes_its_pictures(self):
        (self.home / "gui").mkdir()
        face = tlv(0x65, tlv(0x5F40, b"\xff\xd8\xff\xe0" + bytes(100)))
        for name, files in (("first", {"EF_COM": ef_com([0x65]), "EF_DG5": face}),
                            ("second", {"EF_COM": ef_com([0x61]), "EF_DG1": EF_DG1})):
            (self.home / name).mkdir()
            for file, content in {**files, "EF_SOD": ef_sod()}.items():
                (self.home / name / f"{file}.bin").write_bytes(content)
        code, output, _ = self.client("-c", "hf emrtd info --dir first", environment={"PM3_GUI_DIR": str(self.home / "gui")})
        self.assertSurvived(code, output)
        self.assertEqual(len(list((self.home / "gui").glob("picture-*.jpg"))), 1, output)
        (self.home / "gui" / "picture-1.jpg").unlink()
        code, output, _ = self.client("-c", "hf emrtd info --dir first; hf emrtd info --dir second",
                                      environment={"PM3_GUI_DIR": str(self.home / "gui")})
        self.assertSurvived(code, output)
        self.assertEqual(list((self.home / "gui").glob("picture-*")), [], output)


MRZ_KEY = ("L898902C3", "690806", "940623")    # document number, birth, expiry: ICAO 9303-11 appendix D


class BacChip(Chip):
    """A passport behind Basic Access Control: ICAO 9303-11 4.3 and 9.8, with 3DES. Commands
    whose MAC or layout is wrong are refused. For an odd INS the encrypted data is DO'85'
    without the padding indicator, the form JMRTD uses too."""

    def __init__(self, files):
        super().__init__(files)
        from cryptography.hazmat.primitives.ciphers import Cipher, modes
        try:
            from cryptography.hazmat.decrepit.ciphers.algorithms import TripleDES
        except ImportError:
            from cryptography.hazmat.primitives.ciphers.algorithms import TripleDES
        # 8, 16 and 24 byte keys, spelt as the 24 bytes of DES, 2 key and 3 key 3DES
        self.cipher = lambda key, mode: Cipher(TripleDES(key * 3 if len(key) == 8 else key + key[:8]), mode)
        self.modes = modes
        check = lambda text: str(sum((int(c) if c.isdigit() else 0 if c == "<" else ord(c) - 55)
                                     * (7, 3, 1)[i % 3] for i, c in enumerate(text)) % 10)
        seed = hashlib.sha1("".join(part + check(part) for part in MRZ_KEY).encode()).digest()[:16]
        self.kenc, self.kmac = self.derive(seed, 1), self.derive(seed, 2)
        self.session = None
        self.odd_limit = 127       # the most one B1 answer holds
        self.reads = []            # (INS, offset) of every protected read

    @staticmethod
    def derive(seed, counter):
        return hashlib.sha1(seed + counter.to_bytes(4, "big")).digest()[:16]

    def crypt(self, key, data, encrypt):
        cipher = self.cipher(key, self.modes.CBC(bytes(8)))
        worker = cipher.encryptor() if encrypt else cipher.decryptor()
        return worker.update(data) + worker.finalize()

    @staticmethod
    def pad(data):
        return data + b"\x80" + bytes(7 - len(data) % 8)

    def mac(self, key, data):
        """ISO 9797-1 algorithm 3: DES CBC-MAC, the last block through 3DES."""
        data = self.pad(data)
        single = self.cipher(key[:8], self.modes.ECB()).encryptor()
        block = bytes(8)
        for i in range(0, len(data), 8):
            block = single.update(bytes(a ^ b for a, b in zip(block, data[i:i + 8])))
        block = self.cipher(key[8:], self.modes.ECB()).decryptor().update(block)
        return single.update(block)

    def apdu(self, command):
        cla, ins = command[0], command[1]
        if cla == 0x0C:
            return self.protected(command) if self.session else b"\x69\x88"
        if ins == 0x84:
            self.challenge = os.urandom(8)
            return self.challenge + b"\x90\x00"
        if ins == 0x82:
            data = command[5:45]
            if self.mac(self.kmac, data[:32]) != data[32:]:
                return b"\x63\x00"
            plain = self.crypt(self.kenc, data[:32], False)
            if plain[8:16] != self.challenge:
                return b"\x63\x00"
            ifd, key_ifd, key_icc = plain[:8], plain[16:], os.urandom(16)
            answer = self.crypt(self.kenc, self.challenge + ifd + key_icc, True)
            seed = bytes(a ^ b for a, b in zip(key_ifd, key_icc))
            self.session = self.derive(seed, 1), self.derive(seed, 2)
            self.ssc = int.from_bytes(self.challenge[4:] + ifd[4:], "big")
            return answer + self.mac(self.kmac, answer) + b"\x90\x00"
        if ins == 0xA4 and command[2] == 0x04:
            return b"\x90\x00"
        return b"\x69\x82"            # everything else needs the session

    def protected(self, command):
        kenc, kmac = self.session
        ins, body = command[1], command[5:5 + command[4]]
        objects, at = {}, 0
        while at < len(body):
            tag, length = body[at], body[at + 1]
            objects[tag] = body[at + 2:at + 2 + length]
            at += 2 + length
        self.ssc += 1
        signed = self.ssc.to_bytes(8, "big") + self.pad(command[:4]) + body[:-10]
        if self.mac(kmac, signed) != objects.get(0x8E):
            return b"\x69\x88"
        plain = b""
        if ins & 1 and 0x85 in objects:
            plain = self.crypt(kenc, objects[0x85], False)
        elif not ins & 1 and objects.get(0x87, b"")[:1] == b"\x01":
            plain = self.crypt(kenc, objects[0x87][1:], False)
        elif 0x85 in objects or 0x87 in objects:
            return b"\x69\x88"
        plain = plain[:plain.rindex(b"\x80")] if plain else b""
        length = objects.get(0x97, b"\x00")[0]

        answer = b""
        if ins == 0xA4:
            if command[2] != 0x04:
                if int.from_bytes(plain, "big") not in self.files:
                    return b"\x6a\x82"
                self.selected = self.files[int.from_bytes(plain, "big")]
        elif ins == 0xB0 and not command[2] & 0x80:
            offset = command[2] << 8 | command[3]
            self.reads.append((ins, offset))
            answer = self.selected[offset:offset + (length or 256)]
        elif ins == 0xB1 and self.odd_read and plain[:1] == b"\x54":
            offset = int.from_bytes(plain[2:2 + plain[1]], "big")
            self.reads.append((ins, offset))
            data = self.selected[offset:offset + min(length - 2, self.odd_limit)]
            answer = bytes([0x53, len(data)]) + data
        else:
            return b"\x6d\x00"

        reply = b""
        if answer:
            cipher = self.crypt(kenc, self.pad(answer), True)
            cipher = cipher if ins & 1 else b"\x01" + cipher
            size = bytes([len(cipher)]) if len(cipher) < 0x80 else bytes([0x81, len(cipher)])
            reply = bytes([0x85 if ins & 1 else 0x87]) + size + cipher
        reply += b"\x99\x02\x90\x00"
        self.ssc += 1
        return reply + b"\x8e\x08" + self.mac(kmac, self.ssc.to_bytes(8, "big") + reply) + b"\x90\x00"


class LiveChip(Base):
    """`hf emrtd dump` and `info` against the chip."""

    def bac(self, content, odd_limit=127):
        try:
            chip = BacChip({COM: ef_com([0x6D]), DG13: content, SOD: ef_sod()})
        except ImportError:
            self.skipTest("cryptography is needed for the passport's side of secure messaging")
        chip.odd_limit = odd_limit
        server = serve_chip(chip)
        self.addCleanup(server.close)
        (self.home / "dump").mkdir()
        number, birth, expiry = MRZ_KEY
        code, output, _ = self.client(
            "-p", f"tcp:127.0.0.1:{server.getsockname()[1]}", "-c",
            f"hf emrtd dump -n {number} -d {birth} -e {expiry} --dir dump")
        self.assertSurvived(code, output)
        return chip, output

    def test_a_large_file_behind_access_control_is_read_byte_for_byte(self):
        content = tlv(0x6D, bytes(i * 7 % 251 for i in range(40000)))
        chip, output = self.bac(content)
        self.assertEqual(self.saved("EF_DG13.bin"), content, output[-2000:])
        # short offsets as before, the long form only where they end
        self.assertTrue(all((ins == 0xB1) == (offset > 0x7FFF) for ins, offset in chip.reads))
        self.assertIn(0xB1, [ins for ins, _ in chip.reads])

    def test_short_long_offset_answers_leave_no_hole(self):
        content = tlv(0x6D, bytes(i * 11 % 239 for i in range(34000)))
        _, output = self.bac(content, odd_limit=50)
        self.assertEqual(self.saved("EF_DG13.bin"), content, output[-2000:])

    def test_a_large_file_that_ends_early_past_the_short_offsets_is_not_saved(self):
        _, output = self.bac(tlv(0x6D, bytes(34000), length=36000))
        self.assertIn("ends", output)
        self.assertIsNone(self.saved("EF_DG13.bin"))

    def test_access_control_without_the_long_offset_read_saves_no_broken_file(self):
        with unittest.mock.patch.object(BacChip, "odd_read", False):
            _, output = self.bac(tlv(0x6D, bytes(40000)))
        self.assertIn("Failed to read", output)
        self.assertIsNone(self.saved("EF_DG13.bin"))
        self.assertIsNotNone(self.saved("EF_COM.bin"), output[-2000:])

    def emrtd(self, verb, files):
        server = serve_chip(Chip(files))
        self.addCleanup(server.close)
        (self.home / "dump").mkdir(exist_ok=True)
        directory = ["--dir", "dump"] if verb == "dump" else []  # info --dir reads files
        code, output, _ = self.client("-p", f"tcp:127.0.0.1:{server.getsockname()[1]}",
                                      "-c", " ".join(["hf emrtd", verb, *directory]))
        self.assertSurvived(code, output)
        return output

    def saved(self, name):
        path = self.home / "dump" / name
        return path.read_bytes() if path.is_file() else None

    def test_card_access_larger_than_the_buffer(self):
        # read before any authentication
        output = self.emrtd("dump", {CARD_ACCESS: tlv(0x31, bytes(75000)), COM: ef_com(), DG1: EF_DG1,
                                     SOD: ef_sod()})
        self.assertIn("too large", output)
        self.assertIsNone(self.saved("EF_CardAccess.bin"))
        self.assertEqual(self.saved("EF_DG1.bin"), EF_DG1)

    def test_data_group_larger_than_the_buffer(self):
        output = self.emrtd("dump", {COM: ef_com([0x61, 0x6D]), DG1: EF_DG1, DG13: tlv(0x6D, bytes(75000)),
                                     SOD: ef_sod()})
        self.assertIn("too large", output)
        self.assertIsNone(self.saved("EF_DG13.bin"))
        self.assertIsNotNone(self.saved("EF_SOD.bin"), "the files after it are still read")

    def test_dg1_larger_than_the_buffer_in_info(self):
        self.emrtd("info", {COM: ef_com(), DG1: tlv(0x61, bytes(75000)), SOD: ef_sod()})

    def test_file_filling_the_buffer_is_read_whole(self):
        content = tlv(0x6D, bytes(range(256)) * 273 + bytes(MAX_FILE - 5 - 256 * 273))
        self.assertEqual(len(content), MAX_FILE)
        self.emrtd("dump", {COM: ef_com([0x6D]), DG13: content, SOD: ef_sod()})
        # the last part of it lies past what READ BINARY B0 can address
        self.assertEqual(self.saved("EF_DG13.bin"), content)

    def test_a_chip_without_the_long_offset_read_saves_no_broken_file(self):
        content = tlv(0x6D, bytes(range(256)) * 160)
        with unittest.mock.patch.object(Chip, "odd_read", False):
            output = self.emrtd("dump", {COM: ef_com([0x6D]), DG13: content, SOD: ef_sod()})
        self.assertIn("Failed to read", output)
        self.assertIsNone(self.saved("EF_DG13.bin"))

    def test_sod_declaring_more_than_it_holds(self):
        sod = tlv(0x77, b"\x30\x03abc", length=0x20000)
        self.emrtd("dump", {COM: ef_com(), DG1: EF_DG1, SOD: sod})
        read = self.saved("EF_SOD.bin")
        self.assertEqual(self.saved("EF_SOD.p7b"), read[5:])

    def test_sod_signature_is_still_saved(self):
        sod = ef_sod()
        self.emrtd("dump", {COM: ef_com(), DG1: EF_DG1, SOD: sod})
        self.assertEqual(self.saved("EF_SOD.p7b"), sod[2 + (sod[1] & 0x7F if sod[1] & 0x80 else 0):])

    def test_sod_of_a_header_only(self):
        self.emrtd("dump", {COM: ef_com(), DG1: EF_DG1, SOD: b"\x77\x82\x40\x00"})
        self.assertIsNone(self.saved("EF_SOD.p7b"))

    def test_dg2_shorter_than_an_image_header(self):
        for content in (b"\x75\x00", b"\x75\x01\x00", b"\x75\x03abc"):
            with self.subTest(content=content):
                self.emrtd("dump", {COM: ef_com([0x75]), DG2: content, SOD: ef_sod()})
                self.assertIsNotNone(self.saved("EF_SOD.bin"))

    def test_com_with_a_long_file_list(self):
        for verb in ("dump", "info"):
            with self.subTest(verb=verb):
                output = self.emrtd(verb, {COM: ef_com([0x61] * 4000), DG1: EF_DG1, SOD: ef_sod()})
                self.assertIn("too long", output)


class Stop(Base):
    """Stop and Cancel in the app press Enter on the client's console."""

    def test_enter_stops_a_passport_read(self):
        class SlowChip(Chip):
            def apdu(self, command):
                if command[1] == 0xB0:
                    time.sleep(0.02)
                return super().apdu(command)

        files = {COM: ef_com([0x6D]), DG13: tlv(0x6D, bytes(65000)), SOD: ef_sod()}
        server = serve_chip(SlowChip(files))
        self.addCleanup(server.close)
        (self.home / "dump").mkdir()
        env = {**os.environ, "HOME": str(self.home), "PM3_SHARE_DIR": str(BUILD / "share")}
        env.pop("PM3_APP_MARKERS", None)
        process = subprocess.Popen([str(BUILD / "proxmark3"), "-p", f"tcp:127.0.0.1:{server.getsockname()[1]}",
                                    "-c", "hf emrtd dump --dir dump"], stdin=subprocess.PIPE,
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT, env=env, cwd=self.home)
        self.addCleanup(process.kill)
        time.sleep(1.5)  # inside DG13, whose 550 reads take 11 seconds or more
        started = time.monotonic()
        output = process.communicate(b"\n", timeout=60)[0].decode(errors="replace")
        self.assertLess(time.monotonic() - started, 5, output[-2000:])
        self.assertIn("aborted via keyboard", output)
        self.assertFalse((self.home / "dump" / "EF_DG13.bin").exists(), "half a file is not saved")
        self.assertNotIn("EF_SOD", output.split("aborted via keyboard")[1], "no further file is started")


    def test_offline_info_after_a_stopped_read(self):
        class SlowChip(Chip):
            def apdu(self, command):
                if command[1] == 0xB0:
                    time.sleep(0.02)
                return super().apdu(command)

        files = {COM: ef_com([0x6D]), DG13: tlv(0x6D, bytes(65000)), SOD: ef_sod()}
        server = serve_chip(SlowChip(files))
        self.addCleanup(server.close)
        (self.home / "dump").mkdir()
        passport = self.home / "passport"
        passport.mkdir()
        for name, content in (("EF_COM", ef_com()), ("EF_DG1", EF_DG1), ("EF_SOD", ef_sod())):
            (passport / f"{name}.bin").write_bytes(content)
        env = {**os.environ, "HOME": str(self.home), "PM3_SHARE_DIR": str(BUILD / "share")}
        env.pop("PM3_APP_MARKERS", None)
        process = subprocess.Popen([str(BUILD / "proxmark3"), "-p", f"tcp:127.0.0.1:{server.getsockname()[1]}",
                                    "-c", "hf emrtd dump --dir dump; hf emrtd info --dir passport"],
                                   stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                   env=env, cwd=self.home)
        self.addCleanup(process.kill)
        time.sleep(1.5)
        output = process.communicate(b"\n", timeout=60)[0].decode(errors="replace")
        self.assertIn("aborted via keyboard", output)
        self.assertIn("ERIKSSON", output.split("aborted via keyboard")[1], output[-3000:])


class Dump(Base):
    """`hf emrtd info --dir`, the same parsers on files."""

    def info(self, files):
        directory = self.home / "passport"
        directory.mkdir(exist_ok=True)
        for file_id, content in files.items():
            (directory / f"{NAMES[file_id]}.bin").write_bytes(content)
        code, output, _ = self.client("-c", "hf emrtd info --dir passport")
        self.assertSurvived(code, output)
        return output

    def passport(self, tags, **files):
        ids = {"com": COM, "sod": SOD, "dg1": DG1, "dg5": DG5, "dg11": 0x010B, "dg12": 0x010C}
        base = {COM: ef_com(tags), SOD: ef_sod()}
        return self.info({**base, **{ids[name]: content for name, content in files.items()}})

    def test_a_good_passport_still_reads(self):
        output = self.passport([0x61], dg1=EF_DG1)
        for wanted in ("ERIKSSON", "L898902C3", "SHA-256"):
            self.assertIn(wanted, output)

    def test_long_mrz(self):
        output = self.passport([0x61], dg1=tlv(0x61, tlv(0x5F1F, b"P" * 30000)))
        self.assertIn("Failed to read MRZ", output)

    def test_element_longer_than_the_file(self):
        self.passport([0x61], dg1=tlv(0x61, tlv(0x5F1F, b"P<", length=60000)))
        self.passport([0x61, 0x65], dg1=EF_DG1, dg5=tlv(0x65, tlv(0x5F40, b"\xff\xd8", length=0xFFFFFF)))

    def test_truncated_headers(self):
        for content in (b"\x61", b"\x61\x83", b"\x61\x10\x5f", b"\x61\x10\x5f\x1f\x83"):
            with self.subTest(content=content):
                self.passport([0x61], dg1=content)

    def test_picture_with_thousands_of_components(self):
        # too big for `nfc decode`, a passport's face can hold it
        (self.home / "gui").mkdir()
        directory = self.home / "passport"
        directory.mkdir()
        for name, content in (("EF_COM", ef_com([0x75])), ("EF_SOD", ef_sod()),
                              ("EF_DG2", tlv(0x75, siz(64, 64, components=16384)))):
            (directory / f"{name}.bin").write_bytes(content)
        code, output, peak = self.client("-c", "hf emrtd info --dir passport",
                                         environment={"PM3_GUI_DIR": str(self.home / "gui")})
        self.assertSurvived(code, output)
        self.assertIn("Could not show the picture", output)
        self.assertEqual(sorted((self.home / "gui").glob("picture-*.bmp")), [])
        self.assertLess(peak, 300)

    def test_long_tag_lists(self):
        for tag, name in ((0x6B, "dg11"), (0x6C, "dg12")):
            with self.subTest(file=name):
                self.passport([tag], **{name: tlv(tag, tlv(0x5C, b"\x5f\x10" * 3000))})

    def test_long_name_and_field(self):
        dg11 = tlv(0x6B, tlv(0x5C, b"\x5f\x0e\x5f\x0f\x5f\x10") + tlv(0x5F0E, b"A" * 5000 + b"<<" + b"B" * 5000)
                   + tlv(0x5F0F, b"C" * 300) + tlv(0x5F10, b"N" * 5000))
        output = self.passport([0x6B], dg11=dg11)
        self.assertIn("Personal Number", output)

    def test_large_scans_are_saved_whole(self):
        front = b"\xff\xd8" + bytes(20000)
        self.passport([0x6C], dg12=tlv(0x6C, tlv(0x5C, b"\x5f\x1d") + tlv(0x5F1D, front)))
        self.assertEqual((self.home / "FrontOfDocument.jpg").read_bytes(), front)

    def test_hostile_hash_lists(self):
        for name, sod in {
            "data group number": ef_sod([(255, b"\x11" * 64)]),
            "long hash": ef_sod([(1, b"\x22" * 5000)]),
            "long number": ef_sod([(b"\x01" * 5000, b"\x22" * 32)]),
            "long algorithm": ef_sod(algo=b"\x06" * 5000),
            "empty algorithm": ef_sod(algo=b""),
            "element past the list": ef_sod(listed=b"\x30\x82\xff\xff"),
            "larger than the buffer": tlv(0x77, tlv(0x30, bytes(200000))),
        }.items():
            with self.subTest(name):
                self.info({COM: ef_com(), SOD: sod, DG1: EF_DG1})


def siz(width, height, components=1, tile=None, depth=8, step=1, offset=0, tile_offset=0):
    """SOC, SIZ, COD and QCD of a JPEG2000 codestream, then an empty tile."""
    tile_width, tile_height = tile or (width, height)
    body = struct.pack(">HIIIIIIIIH", 0, width, height, offset, offset, tile_width, tile_height,
                       tile_offset, tile_offset, components)
    body += bytes([depth - 1, step, step]) * components
    return (b"\xff\x4f\xff\x51" + struct.pack(">H", len(body) + 2) + body
            + b"\xff\x52\x00\x0c\x00\x00\x00\x01\x00\x05\x04\x04\x00\x01"
            + b"\xff\x5c\x00\x13\x40" + b"\x40" * 16
            + b"\xff\x90\x00\x0a\x00\x00\x00\x00\x00\x00\x00\x01\xff\x93\xff\xd9")


def box(kind, content):
    return struct.pack(">I4s", len(content) + 8, kind) + content


def jp2(codestream, width, height, extra=b"", after=b""):
    header = box(b"ihdr", struct.pack(">IIHBBBB", height, width, 1, 7, 7, 0, 0))
    header += box(b"colr", b"\x01\x00\x00" + struct.pack(">I", 17))
    return (box(b"jP  ", b"\r\n\x87\n") + box(b"ftyp", b"jp2 \0\0\0\0jp2 ")
            + box(b"jp2h", header + extra) + after + box(b"jp2c", codestream))


def palette(columns):
    pclr = box(b"pclr", struct.pack(">HB", 2, columns) + b"\x07" * columns + bytes(2 * columns))
    cmap = box(b"cmap", b"".join(struct.pack(">HBB", 0, 1, i) for i in range(columns)))
    return pclr + cmap


class Jpeg2000(Base):
    """Images as `nfc decode` shows them, which the app build decodes to BMP."""

    def decode(self, image):
        record = b"\xc2\x09" + struct.pack(">I", len(image)) + b"image/jp2" + image
        gui = self.home / "gui"
        gui.mkdir(exist_ok=True)
        # from a file, as the command line takes 2048 hex digits at most
        (self.home / "record.bin").write_bytes(record)
        code, output, peak = self.client("-c", "nfc decode -f record.bin",
                                         environment={"PM3_GUI_DIR": str(gui)})
        self.assertSurvived(code, output)
        self.assertIn("IMAGE details", output)
        return output, peak, sorted(gui.glob("picture-*.bmp"))

    def encoded(self, size, mode="RGB", **options):
        try:
            from PIL import Image
        except ImportError:
            self.skipTest("Pillow is needed to make a real image")
        path = self.home / ("image.j2k" if options.pop("raw", False) else "image.jp2")
        Image.new(mode, size, "white").save(path, **options)
        return path.read_bytes()

    def test_real_images_are_still_shown(self):
        for name, options in {"jp2": {}, "codestream": {"raw": True}, "tiled": {"tile_size": (64, 64)},
                              "grey": {"mode": "L"}, "alpha": {"mode": "RGBA"}}.items():
            with self.subTest(name):
                for old in (self.home / "gui").glob("picture-*"):
                    old.unlink()
                output, _, pictures = self.decode(self.encoded((240, 320), **options))
                self.assertEqual(len(pictures), 1, output)
                self.assertEqual(struct.unpack_from("<ii", pictures[0].read_bytes(), 18), (240, -320)
                                 if struct.unpack_from("<i", pictures[0].read_bytes(), 22)[0] < 0 else (240, 320))

    def test_the_picture_is_the_right_way_round_and_in_its_colours(self):
        try:
            from PIL import Image
        except ImportError:
            self.skipTest("Pillow is needed to make a real image")
        image = Image.new("RGB", (64, 64), (255, 255, 255))
        corners = {(0, 0): (255, 0, 0), (32, 0): (0, 255, 0), (0, 32): (0, 0, 255)}
        for (x, y), colour in corners.items():
            image.paste(colour, (x, y, x + 32, y + 32))
        image.save(self.home / "corners.jp2")
        output, _, pictures = self.decode((self.home / "corners.jp2").read_bytes())
        self.assertEqual(len(pictures), 1, output)
        with Image.open(pictures[0]) as shown:
            shown = shown.convert("RGB")
            for (x, y), colour in {**corners, (32, 32): (255, 255, 255)}.items():
                got = shown.getpixel((x + 16, y + 16))
                self.assertTrue(all(abs(a - b) < 8 for a, b in zip(got, colour)), f"at {x},{y}: {got}")

    def test_bombs_are_refused_before_decoding(self):
        small = siz(16, 16)
        for name, image in {
            "30000x30000": siz(30000, 30000),
            "30000x30000 in jp2": jp2(siz(30000, 30000), 30000, 30000),
            "64 components": siz(255, 255, components=64, tile=(1, 1)),
            "65025 tiles": siz(255, 255, components=4, tile=(1, 1)),
            "wide": siz(0x7FFFFFFF, 1),
            "offset image": siz(30016, 30016, offset=30000),
            "palette of 255 columns": jp2(siz(4000, 4000), 4000, 4000, extra=palette(255)),
            "palette outside jp2h": jp2(siz(4000, 4000), 4000, 4000, after=palette(255)),
            "no size marker first": b"\xff\x4f\xff\x51\x00\x02" + small,
            "cut off": small[:20],
            "no codestream": jp2(b"", 16, 16),
            "empty component": siz(2, 2, step=255, offset=1),
            "deep samples": siz(16, 16, depth=38),
        }.items():
            with self.subTest(name):
                output, peak, pictures = self.decode(image)
                self.assertEqual(pictures, [], output)
                self.assertIn("Could not show the picture", output)
                self.assertLess(peak, 300, f"{len(image)} bytes made the client use {peak:.0f} MiB")


class Desfire(Base):
    """`hf mfdes` against a card whose replies are too long for the buffers."""

    def mfdes(self, command, replies):
        server = serve_chip(DesfireChip(replies))
        self.addCleanup(server.close)
        code, output, _ = self.client("-p", f"tcp:127.0.0.1:{server.getsockname()[1]}",
                                      "-c", f"hf mfdes {command} --no-auth")
        self.assertSurvived(code, output)
        return output

    @staticmethod
    def aids(count):
        ids = b"".join((0x100000 + i).to_bytes(3, "little") for i in range(count))
        return [ids[i:i + 57] for i in range(0, len(ids), 57)]

    @staticmethod
    def names(count):
        return [(0x100000 + i).to_bytes(3, "little") + bytes([i, 0x3F]) + f"app.{i:02}".encode()
                for i in range(count)]

    def test_a_small_card_is_listed(self):
        for command_set in ("niso", "native"):
            with self.subTest(command_set=command_set):
                output = self.mfdes(f"getaids --ccset {command_set}", {0x6A: self.aids(3)})
                self.assertIn("3 found", output)
                self.assertIn("100002", output)

    def test_a_reply_that_never_ends(self):
        for command_set in ("niso", "native"):
            with self.subTest(command_set=command_set):
                endless = itertools.repeat(self.aids(19)[0])
                output = self.mfdes(f"getaids --ccset {command_set}", {0x6A: endless})
                self.assertIn("longer than a real one", output)

    def test_more_applications_than_the_list_holds(self):
        output = self.mfdes("getaids", {0x6A: self.aids(300)})
        self.assertIn("more than the 768 expected", output)

    def test_applications_beyond_what_the_overview_keeps(self):
        output = self.mfdes("lsapp", {0x6A: self.aids(80), 0x6D: self.names(1)})
        self.assertIn("showing the first 64", output)

    def test_more_df_names_than_the_old_buffer_held(self):
        output = self.mfdes("getappnames", {0x6D: self.names(20)})
        self.assertIn("app.19", output)

    def test_a_df_name_frame_longer_than_its_slot(self):
        output = self.mfdes("getappnames", {0x6D: [self.names(1)[0], bytes(48)]})
        self.assertIn("longer than a real one", output)


def record(kind, payload, tnf=1, flags=0xD0):
    """An NDEF record, by default a whole message with a short payload length."""
    return bytes([flags | tnf, len(kind), len(payload)]) + kind + payload


class Ndef(Base):
    """`nfc decode` of records whose lengths claim more than they hold."""

    def decode(self, message):
        code, output, _ = self.client("-c", f"nfc decode -d {message.hex()}")
        self.assertSurvived(code, output)
        return output

    def test_a_version_2_signature_is_shown(self):
        signature = bytes([0x20, 0x0B, 0x02, 0x00, 0x40]) + bytes(range(64)) + b"\x00"
        output = self.decode(record(b"Sig", signature))
        self.assertIn("ECDSA-256", output)
        self.assertNotIn("cut short", output)

    def test_signature_records_that_are_cut_short(self):
        for payload in (b"\x01", b"\x01\x0b", b"\x01\x0b\xff\xff", b"\x01\x0b\x00\x00",
                        b"\x01\x8b\x00\x00\xff\xff", b"\x01\x0b\x00\x00\x01\xff\xff",
                        b"\x01\x0b\x00\x00\x80\xff\xff", b"\x20", b"\x20\x0b\x02",
                        b"\x20\x0b\x02\xff\xff", b"\x20\x8b\x02\xff\xff",
                        b"\x20\x0b\x02\x00\x00", b"\x20\x0b\x02\x00\x00\x01\x00\xff\xff",
                        b"\x20\x0b\x02\x00\x00\x80\xff\xff"):
            with self.subTest(payload=payload.hex()):
                self.assertIn("cut short", self.decode(record(b"Sig", payload)))

    def test_payload_lengths_that_wrap(self):
        for length in (0xFFFFFFFF, 0x80000000, 0xFFFFFFF9):
            with self.subTest(length=length):
                # not the last record, so nothing checks that the lengths add up
                message = b"\x81\x01" + length.to_bytes(4, "big") + b"Xabc"
                self.assertNotIn("Record", self.decode(message))

    def test_text_shorter_than_its_language_code(self):
        self.decode(record(b"T", b"\x3fe"))

    def test_device_information_cut_short(self):
        for payload in (b"\x00", b"\x00\xc8acme", b"\x00\x01a\x01\x01b\x02\x01c\x03\x10tiny"):
            with self.subTest(payload=payload.hex()):
                self.assertIn("cut short", self.decode(record(b"Di", payload)))

    def test_device_information_without_the_optional_fields(self):
        output = self.decode(record(b"Di", b"\x00\x04acme\x01\x02m1"))
        self.assertNotIn("cut short", output)
        self.assertIn("m1", output)
        output = self.decode(record(b"Di", b"\x00\x04acme\x01\x02m1\x04\x031.5"))
        self.assertNotIn("cut short", output)
        self.assertRegex(output, r"Version\.+ \S*1\.5")

    def test_device_information_whole(self):
        payload = b"\x00\x04acme\x01\x02m1\x02\x01u\x03\x10" + bytes(range(16)) + b"\x04\x011"
        output = self.decode(record(b"Di", payload))
        for part in ("acme", "m1", "00010203-0405-0607-0809-0A0B0C0D0E0F"):
            self.assertIn(part, output)

    def test_smart_poster_without_a_last_record(self):
        output = self.decode(record(b"Sp", record(b"U", b"\x00a", flags=0x90)))
        self.assertIn("uri", output)

    def test_vcard_with_a_photo_at_the_end(self):
        card = b"BEGIN:VCARD\nPHOTO;TYPE=JPEG;ENCODING=b:QUJD"
        output = self.decode(record(b"text/vcard", card, tnf=2))
        self.assertIn("BEGIN:VCARD", output)


class Files(Base):
    """Dumps that are cut short or written wrong."""

    def view(self, command, name, content):
        (self.home / name).write_bytes(content)
        code, output, _ = self.client("-c", f"{command} -f {name}")
        self.assertSurvived(code, output)
        return output

    def test_views_of_a_file_too_short_to_decode(self):
        for command in ["lf em 4x05 view", "hf 14b view"]:
            for size in (1, 3):
                self.assertIn("too small", self.view(command, "d.bin", bytes(size)), (command, size))
        for size in (48, 63):
            self.view("hf mfu view", "d.bin", bytes(size))
        self.view("hf iclass view", "d.bin", b"\xff" * 48)

    def test_nfc_file_lines_that_are_cut_short_or_out_of_range(self):
        head = b"Filetype: Flipper NFC device\nVersion: 4\n"
        for kind, word in [(b"Mifare Classic", b"Block"), (b"NTAG/Ultralight", b"Page")]:
            lines = [word + b" 0", word + b" -100000: " + b"11 " * 16, word + b" 2000000000: 11"]
            self.view("hf mf view" if word == b"Block" else "hf mfu view", "d.nfc",
                      head + b"Device type: " + kind + b"\n" + b"\n".join(lines) + b"\n")

    def test_a_dictionary_larger_than_the_flash_memory(self):
        (self.home / "big.dic").write_text("".join(f"{key:012X}\n" for key in range(200000)))  # 1.2 MB
        port = serve(self, {})
        code, output, _ = self.client("-p", port, "-c", "mem load -f big.dic --mfc")
        self.assertSurvived(code, output)
        self.assertIn("larger than available memory", output)

    def test_a_dump_that_holds_more_than_the_command_takes(self):
        big = b'{"FileType":"15693","raw":"' + b"AB" * 2000 + b'"}'
        for command in ["lf hitag view", "lf paxton view", "hf xerox view"]:
            self.assertIn("expected at most", self.view(command, "d.json", big), command)
        iso15 = (b"Filetype: Flipper NFC device\nVersion: 4\nDevice type: ISO15693-3\nBlock Count: 64\nBlock Size: 04\n"
                 b"Data Content: " + b"AA " * 256 + b"\n")
        self.assertIn("expected at most", self.view("hf fudan view", "d.nfc", iso15))
        pages = b"Filetype: Flipper NFC device\nVersion: 4\nDevice type: NTAG/Ultralight\nSignature: "
        pages += b"11 " * 32 + b"\nMifare version: " + b"04 " * 8 + b"\nPage 0: 11 22 33 44\n"
        for command in ["lf paxton view", "lf t55xx view", "lf hitag view"]:
            self.view(command, "d.nfc", pages)

    def test_a_file_of_another_kind_is_no_desfire_image(self):
        raw = b'{"FileType":"raw","raw":"' + b"41" * 4096 + b'"}'
        self.assertNotIn("Applications", self.view("hf mfdes view", "d.json", raw))

    def test_ndef_from_a_short_dump_that_is_no_ultralight(self):
        self.view("nfc decode", "d.bin", bytes(range(1, 61)))

    def test_a_cut_loclass_file(self):
        for size in (1, 25):
            self.view("hf iclass loclass", "d.bin", bytes(range(size)))

    def test_demodulating_very_few_or_very_many_samples(self):
        for samples in (0, 1, 5, 19):
            (self.home / "few.pm3").write_bytes(b"".join(b"%d\n" % (60 if i % 2 else -60) for i in range(samples)))
            code, output, _ = self.client("-c", "data load -f few.pm3; lf indala altdemod; data rawdemod --fs; "
                                                "data rawdemod --am -s; data rawdemod --nr; data detectclock --fsk")
            self.assertSurvived(code, output)
        # more raw bits than lf indala altdemod has room for
        (self.home / "long.pm3").write_text("127\n-127\n" + "0\n" * 150000 + "-127\n127\n" + "0\n" * 100)
        code, output, _ = self.client("-c", "data load -f long.pm3; lf indala altdemod")
        self.assertSurvived(code, output)


class Smartcard(Base):
    def test_an_atr_that_announces_more_than_it_holds(self):
        def atr(dev, pkt):
            # every interface byte says that another group follows
            dev.reply("CMD_SMART_ATR", bytes([50, 0x3B]) + b"\xff" * 49)

        port = serve(self, {"CMD_SMART_ATR": atr})
        code, output, _ = self.client("-p", port, "-c", "smart info")
        self.assertSurvived(code, output)
        self.assertIn("Historical bytes", output)


class LostFrames(Base):
    """A download that lost a frame on the way must not be saved as if it were whole."""

    def lossy(self, command, chunk, request, faults):
        """Answers the download, passing each chunk through faults(index, data) -> frames to send."""
        def handler(dev, packet):
            send, index = dev.reply, itertools.count()

            def reply(cmd, data=b"", *args, **kwargs):
                if cmd != chunk:
                    return send(cmd, data, *args, **kwargs)
                for frame in faults(next(index), data):
                    send(cmd, frame, *args, **kwargs)

            dev.reply = reply
            try:
                dev.download(packet, packet.cmd, chunk, getattr(dev, request))
            finally:
                del dev.reply

        return serve(self, {command: handler})

    def samples(self, faults):
        port = self.lossy("CMD_DOWNLOAD_BIGBUF", "CMD_DOWNLOADED_BIGBUF", "bigbuf", faults)
        code, output, _ = self.client("-p", port, "-c", "data samples -n 4000; data save -f out")
        self.assertSurvived(code, output)
        return output

    def test_a_whole_download_is_accepted(self):
        self.assertNotIn("Download incomplete", self.samples(lambda index, data: [data]))
        self.assertTrue(list(self.home.glob("out*.pm3")))

    def test_a_lost_frame_in_the_middle(self):
        output = self.samples(lambda index, data: [] if index == 2 else [data])
        self.assertIn("Download incomplete", output)
        self.assertFalse(list(self.home.glob("out*.pm3")), output[-2000:])

    def test_the_last_frame_lost(self):
        def faults(index, data):
            end = struct.unpack_from("<I", data)[0] + len(data) - 4
            return [] if end == 4000 else [data]

        output = self.samples(faults)
        self.assertIn("Download incomplete", output)

    def test_a_repeated_frame_does_not_stand_in_for_a_lost_one(self):
        output = self.samples(lambda index, data: [data, data] if index == 1 else [] if index == 2 else [data])
        self.assertIn("Download incomplete", output)

    def test_a_card_dump_from_emulator_memory(self):
        port = self.lossy("CMD_DOWNLOAD_EML_BIGBUF", "CMD_DOWNLOADED_EML_BIGBUF", "eml",
                          lambda index, data: [] if index == 0 else [data])
        code, output, _ = self.client("-p", port, "-c", "hf mf esave --1k -f card")
        self.assertSurvived(code, output)
        self.assertIn("Download incomplete", output)
        self.assertFalse(list(self.home.glob("card*")), output[-2000:])


class CardWipeTool(Base):
    """tools/mfc/pm3_mf7b_wipe.py, as the app has it: `pm3` on the PATH and no ./pm3."""

    def test_it_runs_pm3_and_understands_its_answer(self):
        trailer = "A0A1A2A3A4A5FF078069B0B1B2B3B4B5"
        eml = "\n".join(["046E46AAA53480084400120111003113", "00" * 16, "00" * 16, trailer])
        script = (BUILD / "src/tools/mfc/pm3_mf7b_wipe.py").read_text()
        placeholder = "PLACE RAW hf-mf-CARD_UID-dump.eml FILE CONTENT OF CURRENTLY LOADED CARD HERE"
        self.assertIn(placeholder, script)
        (self.home / "wipe.py").write_text(script.replace(placeholder, eml))
        # stands in for the client, answering as `hf mf wrbl` does on a terminal
        pm3 = self.home / "pm3"
        pm3.write_text("#!/bin/sh\necho \"$2\" >> commands\n"
                       "printf '[+] Write ( \\033[32mok\\033[0m )\\n[?] Hint: Try `hf mf rdbl` to verify\\n'\n")
        pm3.chmod(0o755)
        result = subprocess.run([sys.executable, "-I", "wipe.py"], cwd=self.home, capture_output=True, text=True,
                                env={**os.environ, "PATH": f"{self.home}{os.pathsep}{os.environ['PATH']}"})
        self.assertIn("Block 0: Success", result.stdout, result.stderr)
        self.assertIn("Block 3: Success", result.stdout, result.stderr)
        self.assertEqual(2, len((self.home / "commands").read_text().splitlines()))


class TearOff(Base):
    def test_the_em4x05_script_writes_without_a_password_and_disarms(self):
        seen = []

        def tearoff(dev, packet):
            _, _, on, off = struct.unpack_from("<Hb??", packet.data)
            seen.append("on" if on else "off" if off else "delay")
            dev.reply(packet.cmd)

        def write(dev, packet):
            seen.append("write")
            dev.reply(packet.cmd)

        def read(dev, packet):
            # no tag: the script gives up here, with the hook it armed
            dev.reply(packet.cmd, status="PM3_ENODATA")

        port = serve(self, {"CMD_SET_TEAROFF": tearoff, "CMD_LF_EM4X_WRITEWORD": write,
                            "CMD_LF_EM4X_READWORD": read})
        code, output, _ = self.client("-p", port, "-c", "script run lf_em_tearoff -s 200 -e 300")
        self.assertSurvived(code, output)
        self.assertIn("write", seen, output[-2000:])
        self.assertIn("on", seen, output[-2000:])
        self.assertEqual("off", seen[-1], f"{seen}")


class Scripts(Base):
    def test_ntag_3d_writes_its_template(self):
        class AnyPassword:
            """The script derives it from the UID; the tag here takes it."""

            def __eq__(self, other):
                return True

        class Tag(ultralight.Ultralight):
            password = property(lambda self: AnyPassword(), lambda self, value: None)

        tag = Tag(45, "0004040201000f03", "e1101200")
        written, write = [], tag.write
        tag.write = lambda page, data: written.append(page) or write(page, data)
        code, output, _ = self.client(
            "-p", serve_card(self, tag), "-c",
            "script run hf_ntag_3d -u 04112233445566 -c 46 -m 50 -p 5448 -s 4555 -l 200")
        self.assertSurvived(code, output)
        self.assertNotIn("invalid option", output, output[-2000:])
        self.assertEqual([*range(8, 24), 42, 41, 40], written, output[-3000:])

    def test_ntag_3d_stops_at_a_tag_without_its_password(self):
        tag = ultralight.Ultralight(45, "0004040201000f03", "e1101200")     # factory password
        tag.attempts = []
        code, output, _ = self.client(
            "-p", serve_card(self, tag), "-c",
            "script run hf_ntag_3d -u 04112233445566 -c 46 -m 50 -p 5448 -s 4555 -l 200")
        self.assertSurvived(code, output)
        self.assertEqual([8], tag.attempts, output[-3000:])
        self.assertIn("writing page 8 failed", output)
        self.assertNotIn("Done", output)

    def legic(self, status):
        offsets = []

        def info(dev, packet):
            # a MIM256 is on the antenna
            dev.reply(packet.cmd, struct.pack("<4sIBBH", b"\x9a\x0b\x0c\x0d", 1, 6, 8, 256))

        def write(dev, packet):
            offsets.append(struct.unpack_from("<H", packet.data)[0])
            dev.reply(packet.cmd, status=status)

        port = serve(self, {"CMD_HF_LEGIC_INFO": info, "CMD_HF_LEGIC_WRITER": write})
        code, output, _ = self.client("-p", port, "-c", "script run hf_legic_buffer2card")
        self.assertSurvived(code, output)
        return offsets, output

    def test_legic_buffer2card_writes_the_offsets_it_means(self):
        offsets, output = self.legic("PM3_SUCCESS")
        self.assertEqual(list(range(7, 256)), offsets, output[-2000:])

    def test_legic_buffer2card_stops_when_a_write_fails(self):
        offsets, output = self.legic("PM3_EFAILED")
        self.assertEqual([7], offsets, output[-2000:])
        self.assertIn("stopping", output)


class IclassDump(Base):
    def test_a_reply_that_claims_more_blocks_than_a_card_has(self):
        def dump(dev, packet):
            dev.bigbuf[4096:4096 + 2048] = bytes(2048)
            dev.reply(packet.cmd, struct.pack("<?HI", True, 0xFFFF, 4096))

        number = core.C["CMD_HF_ICLASS_DUMP"]
        real = core.HANDLERS[number]
        core.HANDLERS[number] = dump
        self.addCleanup(core.HANDLERS.__setitem__, number, real)
        code, output, _ = self.client("-p", serve_card(self, iclass.IClass()), "-c",
                                      "hf iclass dump --ki 0 -f out")
        self.assertSurvived(code, output)
        self.assertIn("data exceeded buffer size", output, output[-2000:])


class ShadowedLibraries(Base):
    """A file in the current directory named like a script library is not loaded in its place."""

    def test_lua(self):
        for name in ("getopt.lua", "ansicolors.lua", "utils.lua"):
            (self.home / name).write_text("print('SHADOWED')\n")
        code, output, _ = self.client("-c", "script run hf_legic_buffer2card -h")
        self.assertSurvived(code, output)
        self.assertNotIn("SHADOWED", output)
        self.assertIn("This is a script which writes value", output)


class OnlineCases(unittest.TestCase):
    def test_the_cases_of_online_py_load(self):
        here = str(ROOT / "native/test")
        result = subprocess.run([sys.executable, "-B", "-c", "import online_cases"], cwd=here,
                                capture_output=True, text=True, timeout=60)
        self.assertEqual(0, result.returncode, result.stderr[-1500:])


class Fixes(Base):
    """Card bytes and option values the client used to mishandle."""

    def run_commands(self, *commands, port=None):
        arguments = ["-p", port] if port else []
        code, output, _ = self.client(*arguments, "-c", "; ".join(commands))
        self.assertSurvived(code, output)
        return output

    def test_a_debug_message_shorter_than_its_header(self):
        def thinfilm(dev, packet):
            dev.reply("CMD_DEBUG_PRINT_STRING", b"x")
            dev.reply(packet.cmd, status="PM3_ENODATA")

        port = serve(self, {"CMD_HF_THINFILM_READ": thinfilm})
        self.assertIn("still here", self.run_commands("hf thinfilm info", "rem still here", port=port))

    def test_a_thinfilm_url_is_not_a_format_string(self):
        tag = bytes([0xB7, 0x04]) + b"a.io/%s%s%x\xfe\x00\x00"
        port = serve(self, {"CMD_HF_THINFILM_READ": lambda dev, packet: dev.reply(packet.cmd, tag)})
        self.assertIn("https://a.io/%s%s%x", self.run_commands("hf thinfilm info", port=port))

    def test_t55xx_timings_left_out_are_sent_as_zero(self):
        sent = []

        def config(dev, packet):
            sent.append(packet.data)
            dev.reply(packet.cmd)

        port = serve(self, {"CMD_LF_T55XX_SET_CONFIG": config})
        self.run_commands("lf t55xx deviceconfig -a 10", port=port)
        # four downlink modes of seven timings, in units of 1/8 field clock
        self.assertEqual(struct.unpack_from("<28H", sent[0]), (80,) + (0,) * 27)

    def test_mqtt_send_of_a_file_too_large_for_its_buffer(self):
        broker = socket.socket()
        self.addCleanup(broker.close)
        broker.bind(("127.0.0.1", 0))
        broker.listen(1)

        def swallow():
            try:
                conn, _ = broker.accept()
                while conn.recv(65536):
                    pass
            except OSError:
                pass

        threading.Thread(target=swallow, daemon=True).start()
        (self.home / "big.txt").write_text("x" * 70000)
        output = self.run_commands(f"mqtt send --addr 127.0.0.1 -p {broker.getsockname()[1]} -f big.txt",
                                   "rem still-there")
        self.assertIn("BUFFER_IS_FULL", output)
        self.assertIn("remark: still-there", output)

    def test_the_checksum_mask_is_read_before_it_is_freed(self):
        output = self.run_commands("analyse chksum -d 137AF00A0A0D -m FF")
        self.assertIn("0x61", output)

    def test_bin_pack_wraps_negative_numbers(self):
        script = self.home / "pack.lua"
        script.write_text("""local bin = require('bin')
local packed = bin.pack('>CcSsIiLl', -1, -2, -3, -4, -5, -6, -7, -8)
print('packed ' .. packed:gsub('.', function(c) return string.format('%02x', c:byte()) end))
""")
        self.assertIn("packed fffefffdfffcfffffffbfffffffafffffffffffffff9fffffffffffffff8",
                      self.run_commands(f"script run {script}"))

    def test_the_amiibo_restore_finds_its_key_without_errors(self):
        source = (BUILD / "share/luascripts/hf_mfu_amiibo_restore.lua").read_text()
        search = re.search(r"tmp, tmp2, (core\.search_file.*)\)\)$", source, re.M).group(1)
        script = self.home / "key.lua"
        script.write_text(f"print('key at', {search})\n")
        output = self.run_commands(f"script run {script}")
        self.assertRegex(output, r"key at\s+\S*key_retail\.bin")
        self.assertNotIn("can't find", output)

    @unittest.skipUnless(os.path.exists("/proc/self/status"), "needs /proc")
    def test_programs_started_with_a_shell_escape_get_sigpipe(self):
        output = self.run_commands("!grep SigIgn /proc/self/status")
        ignored = int(re.search(r"SigIgn:\s*([0-9a-f]+)", output).group(1), 16)
        self.assertFalse(ignored & (1 << (13 - 1)), "SIGPIPE is ignored in the child")

    @unittest.skipUnless(os.path.exists("/proc/self/status"), "needs /proc")
    def test_the_terminal_launcher_unblocks_signals(self):
        def block():
            signal.pthread_sigmask(signal.SIG_BLOCK, [signal.SIGPIPE, signal.SIGQUIT, signal.SIGUSR1])

        done = subprocess.run([str(BUILD / "pm3pty"), "-n", "--", "/bin/grep", "SigBlk", "/proc/self/status"],
                              capture_output=True, text=True, timeout=30, preexec_fn=block, stdin=subprocess.DEVNULL)
        self.assertEqual(int(re.search(r"SigBlk:\s*([0-9a-f]+)", done.stdout).group(1), 16), 0, done.stdout)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--build", type=Path, default=BUILD)
    args, rest = parser.parse_known_args()
    BUILD = args.build.resolve()
    unittest.main(argv=[sys.argv[0], *rest])
