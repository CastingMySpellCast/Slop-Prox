# SPDX-License-Identifier: GPL-3.0-or-later
"""MIFARE Ultralight / NTAG21x cards.

They share the ISO 14443-A reader of mifare.py for the select; raw frames and
the CMD_HF_MIFAREU_* commands are answered here.
"""
import struct

from . import mifare  # noqa: F401  registers the reader command wrapped below
from .core import C, HANDLERS, Card, card, crc16_a, on

ACK, NAK = b"\x0a", b"\x00"
NDEF = bytes.fromhex("0103a00c34" "0310d101 0c55046578616d706c652e636f6d fe".replace(" ", ""))


class Ultralight(Card):
    sak = 0x00
    atqa = (0x44, 0x00)
    gen1a = False
    static_nonce = False

    def __init__(self, pages, version, cc, uid="04A1B2C3D4E5F6"):
        self.uid = bytes.fromhex(uid)
        self.version = bytes.fromhex(version) if version else None
        self.pages = [bytearray(4) for _ in range(pages)]
        self.password = b"\xff" * 4
        self.pack = bytes(2)
        u = self.uid
        self.pages[0][:] = u[:3] + bytes([0x88 ^ u[0] ^ u[1] ^ u[2]])
        self.pages[1][:] = u[3:7]
        self.pages[2][:] = bytes([u[3] ^ u[4] ^ u[5] ^ u[6], 0x48, 0, 0])
        self.pages[3][:] = bytes.fromhex(cc)
        data = NDEF + bytes(-len(NDEF) % 4)
        for i in range(0, len(data), 4):
            self.pages[4 + i // 4][:] = data[i:i + 4]
        self.cfg = None
        if version and pages >= 20:                  # EV1 and NTAG21x: CFG0, CFG1, PWD, PACK at the end
            self.cfg = pages - 4
            self.pages[self.cfg][:] = bytes.fromhex("040000ff")    # AUTH0 = FF, no protection
            self.pages[self.cfg + 1][:] = bytes.fromhex("00050000")

    def read(self, page):
        """One page as a reader sees it: password and PACK read as zeros."""
        if self.cfg is not None and page >= self.cfg + 2:
            return bytes(4)
        return bytes(self.pages[page])

    def write(self, page, data):
        if page < 2 or page >= len(self.pages):
            return False
        if self.cfg is not None and page == self.cfg + 2:
            self.password = bytes(data)
        elif self.cfg is not None and page == self.cfg + 3:
            self.pack = bytes(data[:2])
        elif page in (2, 3):                         # lock bytes and CC only ever set bits
            start = 2 if page == 2 else 0
            for i in range(start, 4):
                self.pages[page][i] |= data[i]
            return True
        self.pages[page][:] = data
        return True

    def exchange(self, frame):
        """The answer to a raw frame (without CRC): bytes as on air, b"" for silence."""
        def with_crc(data):
            return data + crc16_a(data)

        command = frame[0]
        if command == 0x30 and len(frame) >= 2:
            if frame[1] >= len(self.pages):
                return NAK
            return with_crc(b"".join(self.read((frame[1] + i) % len(self.pages)) for i in range(4)))
        if command == 0x1A:                          # UL-C authentication, not an UL-C
            return NAK
        if command == 0xA2 and len(frame) >= 6:
            return ACK if self.write(frame[1], frame[2:6]) else NAK
        if self.version is None:
            return b""
        if command == 0x60:
            return with_crc(self.version)
        if command == 0x3A and len(frame) >= 3:
            if not frame[1] <= frame[2] < len(self.pages):
                return NAK
            return with_crc(b"".join(self.read(i) for i in range(frame[1], frame[2] + 1)))
        if command == 0x3C:                          # originality signature (not a genuine one)
            return with_crc(bytes(range(1, 33)))
        if command == 0x39:
            return with_crc(bytes(3))
        if command == 0x3E:
            return with_crc(b"\xbd")
        if command == 0x1B and len(frame) >= 5:
            return with_crc(self.pack) if frame[1:5] == self.password else NAK
        return b""


@card("mfu")
def mfu():
    return Ultralight(16, None, "00000000")


@card("mfu-ev1")
def ev1():
    return Ultralight(20, "0004030101000b03", "00000000")


@card("ntag213")
def ntag213():
    return Ultralight(45, "0004040201000f03", "e1101200")


@card("ntag215")
def ntag215():
    return Ultralight(135, "0004040201001103", "e1103e00")


@card("ntag216")
def ntag216():
    return Ultralight(231, "0004040201001303", "e1106d00")


_reader = HANDLERS[C["CMD_HF_ISO14443A_READER"]]
CONNECT, RAW, APPEND_CRC, NO_SELECT = 0x01, 0x08, 0x20, 0x80


def _reader_with_ultralight(dev, pkt):
    flags, _timeout, _wait, length, lenbits = pkt.unpack("<IIIHH")
    if dev.hf is not None and not hasattr(dev.hf, "sak"):
        # not an ISO 14443-A card (15693, iCLASS): nothing answers the 14443-A reader
        card_, dev.hf = dev.hf, None
        try:
            _reader(dev, pkt)
        finally:
            dev.hf = card_
        return
    if not (isinstance(dev.hf, Ultralight) and flags & RAW):
        _reader(dev, pkt)
        return
    if flags & CONNECT and not flags & NO_SELECT:
        # select first, exactly as for a connect without a frame
        _reader(dev, type(pkt)(pkt.cmd, struct.pack("<IIIHH", flags & ~RAW, 0, 0, 0, 0), True))
    frame = pkt.data[16:16 + length]
    answer = dev.hf.exchange(frame) if frame and not lenbits else b""   # short frames are magic probes
    if frame[:1] == b"\x30" and len(frame) == 4 and not flags & APPEND_CRC and crc16_a(frame[:2]) != frame[2:]:
        answer = b"\x01"            # NAK: CRC error, how a genuine NXP chip answers the Fudan probe
    dev.reply(pkt.cmd, struct.pack("<HBB", len(answer), 0, 0) + answer)


HANDLERS[C["CMD_HF_ISO14443A_READER"]] = _reader_with_ultralight


def _authorised(dev, keytype, key):
    return isinstance(dev.hf, Ultralight) and (keytype == 0 or (keytype == 2 and key[:4] == dev.hf.password))


@on("CMD_HF_MIFAREU_READBL")
def read_block(dev, pkt):
    _schann, page, _count, keytype, _keylen, key = pkt.unpack("<?BBBB16s")
    if not _authorised(dev, keytype, key) or page >= len(dev.hf.pages):
        dev.reply(pkt.cmd, status="PM3_ECARDEXCHANGE")
        return
    dev.reply(pkt.cmd, b"".join(dev.hf.read((page + i) % len(dev.hf.pages)) for i in range(4)))


@on("CMD_HF_MIFAREU_READCARD")
def read_card(dev, pkt):
    _schann, page, count, keytype, _keylen, key = pkt.unpack("<?BBBB16s")
    if not _authorised(dev, keytype, key) or page >= len(dev.hf.pages):
        dev.reply(pkt.cmd, status="PM3_ECARDEXCHANGE")
        return
    data = b"".join(dev.hf.read(i) for i in range(page, min(page + count, len(dev.hf.pages))))
    dev.bigbuf[:len(data)] = data
    dev.reply(pkt.cmd, struct.pack("<HI", len(data), 0))


@on("CMD_HF_MIFAREU_WRITEBL", "CMD_HF_MIFAREU_WRITEBL_COMPAT")
def write_block(dev, pkt):
    _schann, page, keytype, _keylen, key, data = pkt.unpack("<?BBB16s16s")
    if hasattr(dev.hf, "attempts"):  # for tests: every write tried, refused ones too
        dev.hf.attempts.append(page)
    ok = _authorised(dev, keytype, key) and dev.hf.write(page, data[:4])
    dev.reply(pkt.cmd, status="PM3_SUCCESS" if ok else "PM3_ECARDEXCHANGE")


@on("CMD_HF_MIFARE_READBL_EX")
def read_block_ex(dev, pkt):
    dev.reply(pkt.cmd, status="PM3_ECARDEXCHANGE")  # no magic tag's back door
