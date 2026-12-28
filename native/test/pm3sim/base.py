# SPDX-License-Identifier: GPL-3.0-or-later
"""The reader itself: ping, capabilities, version, status, antenna tuning, idle commands."""
import struct

from .core import BIGBUF_SIZE, C, EML_SIZE, MAX_DATA, on

CAPABILITIES_VERSION = 14
FLAGS = ["via_fpc", "via_usb", "flash", "smartcard", "fpc_usart", "fpc_dev", "fpc_host", "lf", "hitag",
         "em4x50", "em4x70", "zx8211", "hfsniff", "hfplot", "14a", "14b", "15693", "felica", "legic",
         "iclass", "seos", "nfcbarcode", "lcd", "hw_flash", "hw_smartcard", "is_rdv4", "fpga_flash",
         "i2c_eeprom", "is_pm5", "pm5_std_ant"]


def capabilities(rdv4=True):
    """packed struct capabilities_t of include/pm3_cmd.h"""
    on_flags = {"via_usb", "lf", "hitag", "em4x50", "em4x70", "zx8211", "hfsniff", "hfplot", "14a", "14b",
                "15693", "felica", "legic", "iclass", "nfcbarcode"}
    if rdv4:
        on_flags |= {"flash", "smartcard", "hw_flash", "hw_smartcard", "is_rdv4"}
    bits = sum(1 << index for index, name in enumerate(FLAGS) if name in on_flags)
    return struct.pack("<BIIIHHB12s", CAPABILITIES_VERSION, 115200, BIGBUF_SIZE, bits, MAX_DATA,
                       EML_SIZE, 0, b"2s30vq100")


@on("CMD_PING")
def ping(dev, pkt):
    dev.reply(pkt.cmd, pkt.data)


@on("CMD_CAPABILITIES")
def caps(dev, pkt):
    dev.reply(pkt.cmd, capabilities())


@on("CMD_VERSION")
def version(dev, pkt):
    text = (b" [ ARM ]\n  Bootrom.... Iceman/fake\n  OS......... Iceman/fake v4.0\n\n"
            b" [ FPGA ]\n  fpga_pm3_hf.ncd image 2s30vq100\n\0")
    # chip id of an AT91SAM7S512 rev B, size of the code section
    dev.reply(pkt.cmd, struct.pack("<III", 0x270B0A40, 327680, len(text)) + text)


@on("CMD_STATUS")
def status(dev, pkt):
    lines = ["#db# Memory", "#db#   BigBuf_size............. 40000", "#db# Flash memory",
             "#db#   Baudrate................ 24 MHz", "#db# Smart card module (ISO 7816)",
             "#db#   version................. v3.11"]
    for line in lines:
        debug_print(dev, line.removeprefix("#db# "))
    dev.reply(pkt.cmd)


def debug_print(dev, text):
    """Dbprintf: CMD_DEBUG_PRINT_STRING with a u16 flag before the string."""
    dev.reply("CMD_DEBUG_PRINT_STRING", struct.pack("<H", C["FLAG_LOG"]) + text.encode())


@on("CMD_MEASURE_ANTENNA_TUNING")
def tune(dev, pkt):
    # antenna_tuning_t: a resonance curve around divisor 95 (125 kHz), in units of 512 mV
    curve = bytes(max(0, round(66 - ((i - 95) ** 2) / 20)) if i >= 19 else 0 for i in range(256))
    dev.reply(pkt.cmd, struct.pack("<IIIIIIi", 28970, 34100, 34100, 24580, 34100, 95, 95) + curve)


@on("CMD_QUIT_SESSION", "CMD_BREAK_LOOP", "CMD_FPGA_MAJOR_MODE_OFF", "CMD_HF_DROPFIELD")
def quiet(dev, pkt):
    pass    # the firmware acts on these without replying


@on("CMD_BUFF_CLEAR")
def buff_clear(dev, pkt):
    dev.bigbuf[:] = bytes(len(dev.bigbuf))


@on("CMD_SET_DBGMODE")
def set_dbgmode(dev, pkt):
    dev.store["dbgmode"] = pkt.data[0] if pkt.data else 0
    dev.reply(pkt.cmd)      # the client gives up on dumps without this


@on("CMD_GET_DBGMODE")
def get_dbgmode(dev, pkt):
    dev.reply(pkt.cmd, bytes([dev.store.get("dbgmode", 1)]))


@on("CMD_MAIN_CHIP_UNIQUEID")
def chip_uid(dev, pkt):
    dev.reply(pkt.cmd, bytes.fromhex("1122334455667788"))


@on("CMD_DOWNLOAD_BIGBUF")
def download_bigbuf(dev, pkt):
    # used by every family (samples, traces, dumps): put the data in dev.bigbuf / dev.trace length
    dev.download(pkt, pkt.cmd, "CMD_DOWNLOADED_BIGBUF", dev.bigbuf, extra=len(dev.trace))
