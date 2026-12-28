#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Lengths that come from a card or a file, fed to the patched client.

A simulated passport chip, crafted passport dumps and crafted JPEG2000 images.

    python3 native/host.py
    python3 native/test/test_card_data.py [--build app/build/pm3-host]
"""

import argparse
import os
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.dont_write_bytecode = True

from pm3sim import core  # noqa: E402
import pm3sim.mifare  # noqa: E402,F401  the ISO 14443-A select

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
            offset = p1 << 8 | p2
            return self.selected[offset:offset + (command[-1] or 256)] + b"\x90\x00"
        return b"\x6d\x00"


def serve_chip(chip):
    """The simulator with the chip on its antenna, on a free port."""
    number = core.C["CMD_HF_ISO14443A_READER"]
    reader = core.HANDLERS[number]

    def apdu_or_reader(dev, packet):
        flags, _, _, length, _ = packet.unpack("<IIIHH")
        if isinstance(dev.hf, Chip) and flags & 4:  # ISO14A_APDU
            answer = dev.hf.apdu(packet.data[16:16 + length]) + b"\x00\x00"  # CRC
            dev.reply(number, struct.pack("<HBB", len(answer), 0, 0) + answer)
        else:
            reader(dev, packet)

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


class LiveChip(Base):
    """`hf emrtd dump` and `info` against the chip."""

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
        # the chip is read with 16 bit offsets, past them it repeats the start
        self.assertEqual(len(self.saved("EF_DG13.bin")), MAX_FILE)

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


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--build", type=Path, default=BUILD)
    args, rest = parser.parse_known_args()
    BUILD = args.build.resolve()
    unittest.main(argv=[sys.argv[0], *rest])
