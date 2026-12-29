# SPDX-License-Identifier: GPL-3.0-or-later
"""ISO 15693: a TI Tag-it HF-I Plus style tag, answering the raw frames of CMD_HF_ISO15693_COMMAND."""
from .core import Card, card, crc16_x25, on

CONNECT, NO_DISCONNECT, READ_RESPONSE = 0x01, 0x02, 0x20


class Iso15693(Card):
    def __init__(self):
        self.uid = bytes.fromhex("E007000012345678")   # as printed; sent LSB first
        self.dsfid = 0
        self.afi = 0
        self.ic_ref = 0x8B
        self.blocks = [bytearray(4) for _ in range(64)]
        # an NDEF message for https://example.com/15693
        ndef = bytes.fromhex("e1402001" "0316d1011255046578616d706c652e636f6d2f3135363933fe")
        for i in range(0, len(ndef), 4):
            self.blocks[i // 4][:len(ndef[i:i + 4])] = ndef[i:i + 4]

    def answer(self, frame):
        """frame without CRC; returns the answer without CRC, or None for silence."""
        flags, command = frame[0], frame[1]
        rest = frame[2:]
        if flags & 0x04:                            # inventory
            return bytes([0, self.dsfid]) + self.uid[::-1] if command == 0x01 else None
        if flags & 0x20:                            # addressed
            if rest[:8] != self.uid[::-1]:
                return None
            rest = rest[8:]
        option = bool(flags & 0x40)
        if command == 0x2B:                         # get system information
            return (bytes([0, 0x0F]) + self.uid[::-1]
                    + bytes([self.dsfid, self.afi, len(self.blocks) - 1, 3, self.ic_ref]))
        if command in (0x20, 0x23):                 # read single / multiple blocks
            first = rest[0]
            count = rest[1] + 1 if command == 0x23 else 1
            if first + count > len(self.blocks):
                return bytes([0x01, 0x10])          # block not available
            out = bytearray([0])
            for block in self.blocks[first:first + count]:
                out += (b"\0" if option else b"") + block
            return bytes(out)
        if command == 0x2C:                         # get multiple block security status
            return bytes(1 + rest[1] + 1)
        if command == 0x21:                         # write single block
            block, data = rest[0], rest[1:5]
            if block >= len(self.blocks):
                return bytes([0x01, 0x10])
            self.blocks[block][:] = data
            return b"\0"
        return bytes([0x01, 0x01])                  # command not supported


@card("iso15693")
def iso15693():
    return Iso15693()


@on("CMD_HF_ISO15693_COMMAND")
def command(dev, pkt):
    flags, rawlen = pkt.unpack("<BH")
    frame = pkt.data[3:3 + rawlen]
    answer = None
    if isinstance(dev.hf, Iso15693) and len(frame) >= 4 and crc16_x25(frame[:-2]) == frame[-2:]:
        answer = dev.hf.answer(frame[:-2])
    if answer is None:
        dev.reply(pkt.cmd, status="PM3_ETIMEOUT")
    else:
        dev.reply(pkt.cmd, answer + crc16_x25(answer) if flags & READ_RESPONSE else b"")


@on("CMD_HF_ISO15693_EML_SETMEM")
def eml_set(dev, pkt):
    """`hf 15 eload`: the upload before a simulation, taken and answered."""
    dev.reply(pkt.cmd)
