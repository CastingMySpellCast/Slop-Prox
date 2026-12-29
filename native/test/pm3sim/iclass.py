# SPDX-License-Identifier: GPL-3.0-or-later
"""iCLASS / PicoPass legacy 2KS card: select, read block, dump.

The simulator does not run the authentication cipher: a key is right when it
is the card's key, as the client sends it to the firmware.
"""
import struct

from .core import Card, card, on

STANDARD_DEBIT_KEY = bytes.fromhex("AEA684A6DAB23278")   # iClass_Key_Table[0]
CREDIT_KEY = bytes.fromhex("FDCB5A52EA8F3090")


class IClass(Card):
    def __init__(self):
        self.kd = STANDARD_DEBIT_KEY
        self.kc = CREDIT_KEY
        blocks = [bytearray(b"\xff" * 8) for _ in range(0x20)]
        blocks[0][:] = bytes.fromhex("4A678E15FEFF12E0")     # CSN
        blocks[1][:] = bytes.fromhex("12FFFFFF7F1FFF3C")     # configuration: 2KS, app areas
        blocks[2][:] = bytes.fromhex("FEFFFFFFFFFFFFFF")     # e-purse
        blocks[3][:] = self.kd
        blocks[4][:] = self.kc
        blocks[5][:] = b"\xff" * 8                           # application issuer area
        # HID access control application, not encrypted: H10301 FC 31 CN 1337
        blocks[6][:] = bytes.fromhex("030303030003E014")
        blocks[7][:] = (((1 << 26) | (31 << 17) | (1337 << 1) | 1)).to_bytes(8, "big")
        blocks[8][:] = bytes(8)
        blocks[9][:] = bytes(8)
        self.blocks = blocks

    def header(self):
        """picopass_hdr_t as the reader returns it: the keys cannot be read."""
        out = bytearray(b"".join(self.blocks[0:6]))
        out[24:40] = b"\xff" * 16
        return bytes(out)


@card("iclass")
def iclass():
    return IClass()


def _card(dev):
    return dev.hf if isinstance(dev.hf, IClass) else None


@on("CMD_HF_ICLASS_READER")
def reader(dev, pkt):
    tag = _card(dev)
    if tag is None:
        dev.reply(pkt.cmd, status="PM3_ERFTRANS")
        return
    status = 0x01 | 0x02 | 0x04 | 0x08               # CSN, CC, CONF, AIA
    dev.reply(pkt.cmd, bytes([status]) + tag.header())


AUTH = "<8s7?B"                                      # iclass_auth_req_t


def _authentic(tag, key, use_credit, do_auth):
    return not do_auth or key == (tag.kc if use_credit else tag.kd)


@on("CMD_HF_ICLASS_READBL")
def read_block(dev, pkt):
    key, _raw, _elite, credit, _replay, send, auth, _shallow, blockno = pkt.unpack(AUTH)
    tag = _card(dev)
    if tag is None or blockno >= len(tag.blocks) or not _authentic(tag, key, credit, auth):
        response, status = struct.pack("<?8s4s8s", False, bytes(8), bytes(4), bytes(8)), "PM3_ETIMEOUT"
    else:
        data = b"\xff" * 8 if blockno in (3, 4) else bytes(tag.blocks[blockno])
        response, status = struct.pack("<?8s4s8s", True, bytes(8), bytes(4), data), "PM3_SUCCESS"
    if send:
        dev.reply(pkt.cmd, response, status=status)


@on("CMD_HF_ICLASS_DUMP")
def dump(dev, pkt):
    key, _raw, _elite, credit, _replay, send, auth, _shallow, _blockno, _page, start, end = pkt.unpack(AUTH + "BBB")
    tag = _card(dev)
    if tag is None or not _authentic(tag, key, credit, auth):
        if send:
            dev.reply(pkt.cmd, status="PM3_ETIMEOUT")
        return
    offset = 4096
    out = bytearray(b"\xff" * 2048)
    for i in range(start, min(end, len(tag.blocks) - 1) + 1):
        out[8 * i:8 * i + 8] = b"\xff" * 8 if i in (3, 4) else tag.blocks[i]
    if auth:
        out[8 * (4 if credit else 3):][:8] = key
    dev.bigbuf[offset:offset + len(out)] = out
    if send:
        dev.reply(pkt.cmd, struct.pack("<?HI", True, end + 1 - start, offset))


@on("CMD_HF_ICLASS_EML_MEMSET")
def eml_set(dev, pkt):
    """`hf iclass eload`: the upload before a simulation, taken and answered."""
    dev.reply(pkt.cmd)


@on("CMD_HF_ICLASS_RESTORE")
def restore(dev, pkt):
    """iclass_restore_req_t: the key, then a count and that many (block number, eight bytes)."""
    key, _raw, _elite, credit, _replay, _send, auth, _shallow, _blockno, count = pkt.unpack(AUTH + "B")
    tag = _card(dev)
    if tag is None or not _authentic(tag, key, credit, auth):
        dev.reply(pkt.cmd, status="PM3_ETIMEOUT")
        return
    first = struct.calcsize(AUTH + "B")
    for offset in range(first, first + 9 * count, 9):
        blockno, data = struct.unpack_from("<B8s", pkt.data, offset)
        tag.blocks[blockno][:] = data
    dev.reply(pkt.cmd)
