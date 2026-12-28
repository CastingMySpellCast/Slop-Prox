# SPDX-License-Identifier: GPL-3.0-or-later
"""Sniffing: fills the trace with a reader talking to an NTAG213, and hf sniff with a waveform."""
import math
import struct

from .core import crc16_a, on


def ntag_exchange(uid=bytes.fromhex("04A1B2C3D4E5F6")):
    """(is_tag, frame) pairs of a reader that selects an NTAG213, authenticates and reads."""
    cl1 = bytes([0x88]) + uid[:3]
    cl2 = uid[3:7]

    def bcc(part):
        return part + bytes([part[0] ^ part[1] ^ part[2] ^ part[3]])

    def crc(frame):
        return frame + crc16_a(frame)

    ndef = bytes.fromhex("0103a00c340300fe000000000000000000")[:16]
    return [
        (False, bytes([0x52])), (True, bytes([0x44, 0x00])),
        (False, bytes([0x93, 0x20])), (True, bcc(cl1)),
        (False, crc(bytes([0x93, 0x70]) + bcc(cl1))), (True, crc(bytes([0x04]))),
        (False, bytes([0x95, 0x20])), (True, bcc(cl2)),
        (False, crc(bytes([0x95, 0x70]) + bcc(cl2))), (True, crc(bytes([0x00]))),
        (False, crc(bytes([0x60]))), (True, crc(bytes.fromhex("0004040201000f03"))),
        (False, crc(bytes([0x1B]) + bytes.fromhex("FFFFFFFF"))), (True, crc(bytes([0x00, 0x00]))),
        (False, crc(bytes([0x30, 0x04]))), (True, crc(ndef)),
        (False, crc(bytes([0x50, 0x00]))),
    ]


@on("CMD_HF_ISO14443A_SNIFF")
def sniff_14a(dev, pkt):
    dev.clear_trace()
    uid = getattr(dev.hf, "uid", None)
    exchange = ntag_exchange(bytes(uid)) if uid and len(uid) == 7 else ntag_exchange()
    for is_tag, frame in exchange:
        dev.log_trace(frame, is_tag)
    dev.bigbuf[:len(dev.trace)] = dev.trace
    # the reader walks away from the antenna, then the button is pressed
    dev.break_requested(0.3)
    dev.reply(pkt.cmd)


@on("CMD_HF_SNIFF")
def sniff_raw(dev, pkt):
    length = 8000
    dev.bigbuf[:length] = bytes(
        round(128 + (90 if (i // 400) % 2 == 0 else 30) * math.sin(i * math.pi / 4)) for i in range(length))
    dev.reply(pkt.cmd, struct.pack("<I", length))
