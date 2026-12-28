# SPDX-License-Identifier: GPL-3.0-or-later
"""RDV4 extras: SPI flash with SPIFFS, and the ISO 7816 smart card module with a card in it."""
import struct

from .base import debug_print
from .core import on

FLASH_SIZE = 256 * 1024
# (uniqueness of the chip, signed by RRG on real boards; the simulator's signature is not genuine)
FLASH_ID = bytes.fromhex("D16B5C3E2F1A0B99")


def flash(dev):
    if "flash" not in dev.store:
        memory = bytearray(b"\xff" * FLASH_SIZE)
        memory[:16] = b"PM3 RDV4 flash\0\0"
        dev.store["flash"] = memory
        dev.store["spiffs"] = {"t55xx_pwds.dic": b"51243648\n000D8787\n", "hf_mf_4A2B8C1D.bin": bytes(1024)}
    return dev.store["flash"]


@on("CMD_FLASHMEM_PAGES64K")
def pages(dev, pkt):
    dev.reply(pkt.cmd, bytes([4]))


@on("CMD_FLASHMEM_GET_INFO")
def info(dev, pkt):
    # spi_flash_t: Winbond W25Q20
    dev.reply(pkt.cmd, struct.pack("<BBHB", 0xEF, 0x11, 0x4012, 4))


@on("CMD_FLASHMEM_GET_SIGNATURE")
def signature(dev, pkt):
    dev.reply(pkt.cmd, b"RDV4" + FLASH_ID + bytes([0x5A]) * 128)


@on("CMD_FLASHMEM_DOWNLOAD")
def flash_download(dev, pkt):
    dev.download(pkt, pkt.cmd, "CMD_FLASHMEM_DOWNLOADED", flash(dev))


@on("CMD_FLASHMEM_SET_SPIBAUDRATE", "CMD_SPIFFS_MOUNT", "CMD_SPIFFS_UNMOUNT")
def quiet(dev, pkt):
    pass


@on("CMD_SPIFFS_PRINT_FSINFO")
def fsinfo(dev, pkt):
    flash(dev)
    used = sum(len(data) for data in dev.store["spiffs"].values())
    total = 192 * 1024
    for line in ["Logical block size... 4096 bytes", "Logical page size.... 256 bytes",
                 "", f"Filesystem size...... {total} bytes", f"Used................. {used} bytes",
                 f"Free................. {total - used} bytes",
                 f"Allocated............ {used * 100 // total} %"]:
        debug_print(dev, line)


@on("CMD_SPIFFS_PRINT_TREE")
def tree(dev, pkt):
    flash(dev)
    debug_print(dev, "")
    for index, (name, data) in enumerate(dev.store["spiffs"].items()):
        debug_print(dev, f"[{index:04x}] {len(data):>7} B |-- {name}")


@on("CMD_SPIFFS_STAT")
def stat(dev, pkt):
    flash(dev)
    name = pkt.data.split(b"\0")[0].decode(errors="replace")
    data = dev.store["spiffs"].get(name)
    if data is None:
        dev.reply(pkt.cmd, status="PM3_EFILE")
    else:
        dev.reply(pkt.cmd, struct.pack("<I", len(data)))


# -- smart card ---------------------------------------------------------------

ATR = bytes.fromhex("3B8F8001804F0CA000000306030001000000006A")   # a PC/SC contact card ATR
PSE_AID = b"1PAY.SYS.DDF01"
FCI = bytes.fromhex("6F15840E") + PSE_AID + bytes.fromhex("A503880101")


@on("CMD_SMART_ATR")
def atr(dev, pkt):
    # smart_card_atr_t
    dev.reply(pkt.cmd, struct.pack("<B50s", len(ATR), ATR))


@on("CMD_SMART_RAW")
def raw(dev, pkt):
    flags, _delay, length = pkt.unpack("<HIH")
    apdu = pkt.data[8:8 + length]
    select, raw_frame, log, clear = flags & (1 << 3), flags & (1 << 2 | 1 << 4 | 1 << 8), flags & (1 << 6), flags & (1 << 5)
    if clear:
        dev.clear_trace()
    if select and not raw_frame:
        dev.reply(pkt.cmd, struct.pack("<B50s", len(ATR), ATR))
        return
    if apdu[:4] == bytes.fromhex("00A40400") and apdu[5:5 + len(PSE_AID)] == PSE_AID:
        answer = bytes([0x61, len(FCI)])
        dev.store["pending"] = FCI + b"\x90\x00"
    elif apdu[1:2] == b"\xC0":
        answer = dev.store.pop("pending", b"\x6D\x00")
    else:
        answer = b"\x6D\x00"
    if log:
        for is_tag, frame in ((False, apdu), (True, answer)):
            dev.log_trace(frame, is_tag, parity=bytes((len(frame) + 7) // 8))
        dev.bigbuf[:len(dev.trace)] = dev.trace
    dev.reply(pkt.cmd, answer)
