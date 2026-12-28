# SPDX-License-Identifier: GPL-3.0-or-later
"""The protocols `hf search` probes that no simulated card speaks ("no tag" at once),
and a few device commands the other families need acknowledged."""
from .core import Card, card, on


class Thinfilm(Card):
    """An NFC Barcode tag, which only talks: manufacturer, format (4: https://), URL, 0xFE, CRC."""

    def __init__(self):
        body = bytes([0xB7, 0x04]) + b"proxmark.com" + b"\xfe\x00"
        crc = 0x6363                                    # CRC_A, high byte first on this tag
        for byte in body[:14]:
            byte ^= crc & 0xFF
            byte = (byte ^ (byte << 4)) & 0xFF
            crc = (crc >> 8) ^ (byte << 8) ^ (byte << 3) ^ (byte >> 4)
        self.data = body[:14] + crc.to_bytes(2, "big")


card("thinfilm")(Thinfilm)


@on("CMD_HF_THINFILM_READ")
def thinfilm(dev, pkt):
    if isinstance(dev.hf, Thinfilm):
        dev.reply(pkt.cmd, dev.hf.data)
    else:
        dev.reply(pkt.cmd, status="PM3_ENODATA")


@on("CMD_HF_LEGIC_INFO")
def legic(dev, pkt):
    dev.reply(pkt.cmd, status="PM3_ESOFT")


@on("CMD_HF_ISO14443B_COMMAND", "CMD_HF_FELICA_COMMAND")
def timeout(dev, pkt):
    dev.reply(pkt.cmd, status="PM3_ETIMEOUT")


@on("CMD_HF_ACQ_RAW_ADC")
def silence(dev, pkt):
    dev.bigbuf[:] = bytes(len(dev.bigbuf))      # an unmodulated field: no TEXKOM tag in it
    dev.reply(pkt.cmd)


@on("CMD_SET_FPGAMODE")
def fpga_mode(dev, pkt):
    dev.reply(pkt.cmd)


@on("CMD_HF_ISO14443A_SIMULATE")
def simulate_14a(dev, pkt):
    pass    # the field stays up until the client sends CMD_BREAK_LOOP; no reader shows up
