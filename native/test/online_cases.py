# SPDX-License-Identifier: GPL-3.0-or-later
# DRAFT from an audit that was stopped early: not reviewed. Check its results before relying on them.
"""What online.py runs: commands and scripts that talk to a reader, and the cards they talk to.

A case is (card on the HF antenna, card on the LF antenna, [commands]), run in one client
that is connected to a simulated Proxmark3 of its own.  "<enter S>" presses <Enter> S seconds
after the command before it was typed (to stop it), "<type TEXT>" answers a question the
running command asks.  {t} is the traces directory, {share} the desktop's share directory.

The cards are pm3sim's, plus those below.  pm3sim answers no nested attack and no reader attack,
so this adds those, with real Crypto1: the client recovers the keys itself.
"""
import struct

from pm3sim import core, rdv4
from pm3sim.iso15693 import Iso15693
from pm3sim.mifare import Mifare1a

MAD_KEY = bytes.fromhex("A0A1A2A3A4A5")
NDEF_KEY = bytes.fromhex("D3F7D3F7D3F7")
# from mfc_default_keys.dic, so a dictionary attack finds them
DICTIONARY_KEYS = [bytes.fromhex(k) for k in ("FFFFFFFFFFFF", "A0A1A2A3A4A5", "D3F7D3F7D3F7", "000000000000",
                                              "B0B1B2B3B4B5", "4D3A99C351DD", "1A982C7E459A", "714C5C886E97",
                                              "587EE5F9350F", "AABBCCDDEEFF")]


def crc8_mad(data):
    crc = 0xC7
    for byte in data:
        crc ^= byte
        for _ in range(8):
            crc = ((crc << 1) ^ 0x1D if crc & 0x80 else crc << 1) & 0xFF
    return crc


@core.card("mfc1k-keys")
def mixed_keys():
    """Every sector has other keys, all in the default dictionary, and some data."""
    n = len(DICTIONARY_KEYS)
    card = Mifare1a("0BADF00D", keys={s: (DICTIONARY_KEYS[(s + 1) % n], DICTIONARY_KEYS[(s * 3 + 2) % n])
                                      for s in range(16)})
    for block in range(1, 64):
        if block % 4 != 3:
            card.write_block(block, bytes((block * 7 + i * 13) & 0xFF for i in range(16)))
    return card


@core.card("mfc1k-ndef")
def ndef_formatted():
    """A MIFARE Classic 1K formatted for NDEF, holding https://example.com/pocket."""
    card = Mifare1a("C0FFEE11", keys={0: (MAD_KEY, b"\xff" * 6), **{s: (NDEF_KEY, b"\xff" * 6) for s in range(1, 16)}})
    info = bytes([0x01]) + bytes.fromhex("03E1") * 15          # sector 1..15 hold NDEF (AID 0xE103)
    card.write_block(1, bytes([crc8_mad(info)]) + info[:15])
    card.write_block(2, info[15:31])
    card.mem[3 * 16 + 6:3 * 16 + 10] = bytes.fromhex("787788C1")
    for sector in range(1, 16):
        card.mem[(sector * 4 + 3) * 16 + 6:(sector * 4 + 3) * 16 + 10] = bytes.fromhex("7F078840")
    uri = b"\x04example.com/pocket/\xc3\xa9"                    # with a character outside ASCII
    record = bytes([0xD1, 0x01, len(uri)]) + b"U" + uri
    text = b"\x02enGr\xc3\xbc\xc3\x9fe \xe2\x82\xac"
    record = bytes([0x91, 0x01, len(uri)]) + b"U" + uri + bytes([0x51, 0x01, len(text)]) + b"T" + text
    message = bytes([0x03, len(record)]) + record + b"\xfe"
    message += bytes(-len(message) % 16)
    blocks = [b for s in range(1, 16) for b in range(s * 4, s * 4 + 3)]
    for block, start in zip(blocks, range(0, len(message), 16)):
        card.write_block(block, message[start:start + 16])
    return card


# -- nested and static nested ---------------------------------------------------------
# keys no dictionary has: dictionary checks miss them, the nested attacks have to find them
HIDDEN_KEYS = {5: (bytes.fromhex("8A19F3C5D2E7"), b"\xff" * 6), 9: (b"\xff" * 6, bytes.fromhex("5C3B91A07E24"))}


@core.card("mfc1k-nested")
def nested_card():
    return Mifare1a("5CAB1E42", keys=HIDDEN_KEYS)


@core.card("mfc1k-static-nested")
def static_nested_card():
    return Mifare1a("31337A0F", keys=HIDDEN_KEYS, weak_prng=False, static_nonce=True)


def parity(value):
    return bin(value).count("1") & 1


def prng_successor(value, count):
    """The card's nonce generator, as crapto1's prng_successor."""
    value = int.from_bytes(value.to_bytes(4, "big"), "little")
    for _ in range(count):
        value = value >> 1 | parity(value >> 16 & 0x2D) << 31      # taps 16, 18, 19 and 21
    return int.from_bytes(value.to_bytes(4, "little"), "big")


class Crypto1:
    """The MIFARE Classic stream cipher, as crapto1 computes it (checked against mfkey64)."""

    def __init__(self, key):
        key = int.from_bytes(key, "big")
        self.odd = self.even = 0
        for i in range(47, 0, -2):
            self.odd = self.odd << 1 | key >> ((i - 1) ^ 7) & 1
            self.even = self.even << 1 | key >> (i ^ 7) & 1

    def bit(self, fed):
        x = self.odd
        f = (0xf22c0 >> (x & 0xf) & 16 | 0x6c9c0 >> (x >> 4 & 0xf) & 8 | 0x3c8b0 >> (x >> 8 & 0xf) & 4
             | 0x1e458 >> (x >> 12 & 0xf) & 2 | 0x0d938 >> (x >> 16 & 0xf) & 1)
        out = 0xEC57E80A >> f & 1
        feed = fed ^ parity(0x29CE5C & self.odd) ^ parity(0x870804 & self.even)
        self.odd, self.even = (self.even << 1 | feed) & 0xFFFFFF, self.odd
        return out

    def word(self, fed):
        out = 0
        for i in range(32):
            out |= self.bit(fed >> (i ^ 24) & 1) << (i ^ 24)
        return out


def nested_answer(dev, block, keytype, key, target, target_type, nonces):
    """(cuid, nt, keystream, nt, keystream) of the target key, or None without the known key."""
    card_ = dev.hf
    if not isinstance(card_, Mifare1a) or not card_.key_matches(block, keytype, key):
        return None
    offset = card_.trailer_of(target) * 16 + (10 if target_type else 0)
    secret = bytes(card_.mem[offset:offset + 6])
    cuid = int.from_bytes(card_.uid[-4:], "big")
    out = [cuid]
    for nt in nonces:
        out += [nt, Crypto1(secret).word(cuid ^ nt)]
    return out


@core.on("CMD_HF_MIFARE_NESTED")
def nested(dev, pkt):
    """mf_nested_t in, mf_nested_resp_t out."""
    block, keytype, target, target_type, _calibrate, key = pkt.unpack("<BBBB?6s")
    nonces = [prng_successor(0x01200145, 160), prng_successor(0x01200145, 320)]
    answer = nested_answer(dev, block, keytype, key, target, target_type, nonces)
    if answer is None:
        dev.reply(pkt.cmd, status="PM3_ETIMEOUT")
    else:
        dev.reply(pkt.cmd, struct.pack("<hBBIIIII", 0, target, target_type, *answer))


@core.on("CMD_HF_MIFARE_STATIC_NESTED")
def static_nested(dev, pkt):
    """mf_static_nested_t in, mf_static_nested_resp_t out: one nonce, seen at two distances."""
    block, keytype, target, target_type, _force, key = pkt.unpack("<BBBB?6s")
    nonces = [prng_successor(0x009080A2, 160), prng_successor(0x009080A2, 320)]
    answer = nested_answer(dev, block, keytype, key, target, target_type, nonces)
    if answer is None:
        dev.reply(pkt.cmd, status="PM3_ETIMEOUT")
    else:
        dev.reply(pkt.cmd, struct.pack("<BBIIIII", target, target_type, *answer))


# -- the reader attack of the simulations -------------------------------------------
READER_KEY = bytes.fromhex("A0B1C2D3E4F5")     # what the reader in front of a simulation uses


def reader_nonces(cuid, sector=3, keytype=0):
    """nonces_t of two authentications of that reader, for mfkey32v2."""
    pairs = []
    for distance, nr in ((64, 0x11223344), (128, 0x55667788)):
        nt = prng_successor(0x01200145, distance)
        cipher = Crypto1(READER_KEY)
        cipher.word(cuid ^ nt)
        nr_enc = nr ^ cipher.word(nr)
        pairs.append((nt, prng_successor(nt, 64) ^ cipher.word(0), nr_enc))
    (nt, ar, nr), (nt2, ar2, nr2) = pairs
    return struct.pack("<8I3B", cuid, nt, ar, nr, 0, nt2, ar2, nr2, sector, keytype, 2)   # SECOND


def mf_simulate(dev, pkt):
    flags, = pkt.unpack("<H")
    if not flags & core.C["FLAG_NR_AR_ATTACK"]:
        dev.reply(pkt.cmd)
        return
    # the client starts the simulation again after each attack it was told about (-e):
    # the reader comes by three times, then stays away until <Enter>
    dev.store["attacks"] = dev.store.get("attacks", 0) + 1
    if dev.store["attacks"] <= 3:
        dev.reply(pkt.cmd, reader_nonces(0x11223344))


def iso14a_simulate(dev, pkt):
    _tagtype, flags = pkt.unpack("<BH")
    if flags & core.C["FLAG_NR_AR_ATTACK"]:
        dev.reply("CMD_HF_MIFARE_SIMULATE", reader_nonces(0x11223344))
    # the field stays up until the client sends CMD_BREAK_LOOP


core.HANDLERS[core.C["CMD_HF_MIFARE_SIMULATE"]] = mf_simulate
core.HANDLERS[core.C["CMD_HF_ISO14443A_SIMULATE"]] = iso14a_simulate


@core.on("CMD_HF_MIFARE_READER")
def darkside(dev, pkt):
    """mf_darkside_resp_t saying the card does not fall to it (isOK 2), rather than no answer."""
    dev.reply(pkt.cmd, struct.pack("<i", 2) + bytes(32), status="PM3_EFAILED")


@core.on("CMD_HF_ISO15693_SNIFF")
def sniff_15693(dev, pkt):
    """A reader taking an inventory and reading a block, left in the trace like a sniff would."""
    dev.clear_trace()
    uid = bytes.fromhex("E007000012345678")[::-1]
    frames = [bytes.fromhex("260100"), b"\0\0" + uid, bytes.fromhex("2220") + uid + b"\0", bytes.fromhex("00e1402001")]
    for number, frame in enumerate(frames):
        frame += core.crc16_x25(frame)
        dev.log_trace(frame, number % 2 == 1, parity=bytes((len(frame) + 7) // 8))
    dev.bigbuf[:len(dev.trace)] = dev.trace
    dev.break_requested(0.3)
    dev.reply(pkt.cmd)


@core.on("CMD_HF_ISO15693_FINDAFI", "CMD_HF_SAM_PICOPASS")
def done(dev, pkt):
    dev.reply(pkt.cmd, status="PM3_EFAILED" if pkt.cmd == core.C["CMD_HF_SAM_PICOPASS"] else "PM3_SUCCESS")


@core.on("CMD_HF_ISO15693_WRITE_AFI")
def write_afi(dev, pkt):
    """iso15_write_afi_t: pwd[4], use_pwd, uid[8], use_uid, afi. Sets the tag's AFI."""
    _pwd, _use_pwd, _uid, _use_uid, afi = pkt.unpack("<4s?8s?B")
    if isinstance(dev.hf, Iso15693):
        dev.hf.afi = afi
    dev.reply(pkt.cmd, status="PM3_SUCCESS" if isinstance(dev.hf, Iso15693) else "PM3_ETIMEOUT")


@core.on("CMD_HF_ICLASS_CHKKEYS")
def iclass_check(dev, pkt):
    """None of the chunk's MACs fits (PM3_ESOFT); what the client computed shows in what it sent."""
    dev.reply(pkt.cmd, status="PM3_ESOFT")


# -- writes pm3sim lacks: value blocks, extended read, iCLASS, flash, tear-off, antifuzz --
@core.on("CMD_HF_MIFARE_VALUE")
def value_block(dev, pkt):
    """mf_value_t: increment, decrement, restore (to a transfer block) or set, then the block back."""
    block, keytype, _transfer_type, action, transfer, _auth, key, _transfer_key, data = pkt.unpack(
        "<BBBBBB6s6s16s")
    card_ = dev.hf
    if not isinstance(card_, Mifare1a) or not card_.key_matches(block, keytype, key):
        dev.reply(pkt.cmd, status="PM3_EUNDEF")
        return
    if action == 3:
        card_.write_block(block, data)
    else:
        value = int.from_bytes(card_.read_block(block)[:4], "little", signed=True)
        amount = int.from_bytes(data[:4], "little", signed=True)
        value += amount if action == 0 else -amount if action == 1 else 0
        target = transfer or block
        word = struct.pack("<i", (value + 2**31) % 2**32 - 2**31)
        inverse = bytes(b ^ 0xFF for b in word)
        address = bytes([target, target ^ 0xFF]) * 2
        card_.write_block(target, word + inverse + word + address)
    dev.reply(pkt.cmd, card_.read_block(transfer or block))


@core.on("CMD_HF_MIFARE_READBL_EX")
def read_block_ex(dev, pkt):
    _wakeup, auth, key, _read, block = pkt.unpack("<BB6sBB")
    card_ = dev.hf
    if isinstance(card_, Mifare1a) and block < card_.blocks and card_.key_matches(block, auth & 1, key):
        dev.reply(pkt.cmd, card_.read_block(block))
    else:
        dev.reply(pkt.cmd, bytes(16), status="PM3_EUNDEF")


# here any write is taken, whatever the simulator's card would say
for _name in ("CMD_HF_ICLASS_RESTORE", "CMD_HF_ICLASS_EML_MEMSET"):
    core.HANDLERS.pop(core.C[_name], None)


@core.on("CMD_HF_ICLASS_WRITEBL", "CMD_HF_ICLASS_CREDIT_EPURSE", "CMD_HF_ICLASS_RESTORE",
         "CMD_HF_ICLASS_EML_MEMSET", "CMD_SET_TEAROFF", "CMD_FLASHMEM_WRITE", "CMD_SPIFFS_REMOVE",
         "CMD_SPIFFS_RENAME", "CMD_SPIFFS_COPY")
def accepted(dev, pkt):
    """Acknowledged; what the client sent is compared.  A written block answers 1."""
    dev.reply(pkt.cmd, b"\1")


@core.on("CMD_SPIFFS_WRITE")
def spiffs_write(dev, pkt):
    rdv4.flash(dev)
    head, length, name = pkt.unpack("<HB32s")
    append, size = head & 1, head >> 1
    name = name[:length].decode(errors="replace")
    data = pkt.data[35:35 + size]
    dev.store["spiffs"][name] = (dev.store["spiffs"].get(name, b"") if append else b"") + data
    dev.reply(pkt.cmd)


@core.on("CMD_HF_ISO14443A_ANTIFUZZ")
def antifuzz(dev, pkt):
    dev.break_requested(20.0)
    dev.reply(pkt.cmd)


# -- downloads pm3sim lacks, which would otherwise wait until the client gives up --------
@core.on("CMD_SPIFFS_DOWNLOAD")
def spiffs_download(dev, pkt):
    rdv4.flash(dev)
    data = dev.store["spiffs"].get(pkt.data[8:].split(b"\0")[0].decode(errors="replace"), b"")
    dev.download(pkt, pkt.cmd, "CMD_SPIFFS_DOWNLOADED", data)


@core.on("CMD_FPGAMEM_DOWNLOAD")
def fpga_trace(dev, pkt):
    """The FPGA's 3072 sample HF trace (`hf plot`, and every poll of `hf 14a reader -@`)."""
    size = 3072
    trace = bytes(128 + ((i % 64) - 32) * 3 for i in range(size))
    for offset in range(0, size, core.MAX_DATA - 4):
        dev.reply("CMD_FPGAMEM_DOWNLOADED", struct.pack("<I", offset) + trace[offset:offset + core.MAX_DATA - 4])
    dev.reply(pkt.cmd, struct.pack("<II", size, 0))


@core.on("CMD_READ_MEM_DOWNLOAD")
def read_memory(dev, pkt):
    start, count, _flags = pkt.args
    for position in range(0, count, 512):
        part = bytes((start + position + i) * 7 & 0xFF for i in range(min(512, count - position)))
        dev.reply_old("CMD_READ_MEM_DOWNLOADED", position, len(part), 0, part)
    dev.reply_old("CMD_ACK", 1)


CASES = []


def cases(hf, lf, *lists):
    for steps in lists:
        CASES.append((hf, lf, [steps] if isinstance(steps, str) else list(steps)))


MF1K = "hf-mf-1A2B3C4D"
MFU_UID = "04A1B2C3D4E5F6"

# -- the reader itself --------------------------------------------------------
cases(None, None,
      "hw ping", "hw ping -l 512", "hw status", "hw version",
      ["hw dbg", "hw dbg -0", "hw dbg", "hw dbg -4", "hw dbg"],
      "hw tune", ["hw tune", "data plot"], "hw break", "hw fpgaoff", "hw tia", "hw standalone",
      "hw setlfdivisor -d 95", "hw setmux --lopkd", "hw sethfthresh -t 7 -i 9", "hw readmem -l 64",
      "hw connect", ["hw disconnect", "hw ping", "hf 14a info", "hw connect", "hw ping"],
      ["hw reset", "<enter 1>", "hw connect", "hw ping", "hw status"],
      ["hf tune", "<enter 3>"], ["hf tune --value", "<enter 3>"], "hf tune -n 5 --mix", "hf tune -n 5 --bar",
      ["lf tune", "<enter 3>"], "lf tune -n 5 --value", "lf tune -n 5 --mix -f 134.2",
      "hf search", "hf 14a info", "hf 14a reader", "lf search",
      ["hw status", "hw version", "hw tune", "hw ping"])

# -- RDV4 flash, spiffs and smart card slot ------------------------------------
cases(None, None,
      "mem info", "mem info -v", ["mem dump -f flash"], "mem dump -v -o 0 -l 64", "mem baudrate --mhz 48",
      "mem spiffs info", "mem spiffs tree", "mem spiffs check", "mem spiffs mount", "mem spiffs unmount",
      "mem spiffs dump -s t55xx_pwds.dic -d pwds", "mem spiffs view -s t55xx_pwds.dic", "mem spiffs test",
      "smart info", "smart reader", "smart reader -v",
      "smart raw -s -0 -d 00a404000e315041592e5359532e4444463031",
      "smart raw -s -0 -t -d 00a404000e315041592e5359532e4444463031",
      ["smart raw -s -0 -d 00a404000e315041592e5359532e4444463031", "smart raw -0 -d 00c0000017 -t"],
      ["smart raw -s -0 -d 00a404000e315041592e5359532e4444463031", "smart list", "trace save -f smart"],
      "smart brute", "smart pps", "smart setclock --4mhz",
      "emv select -s -w -a 315041592E5359532E4444463031", "emv pse -s -w -1", "emv search -s -w",
      "emv reader -w -v", "emv scan -w -a -t", "emv exec -w -s -j",
      "piv select -s -w", "piv select -st -w")

# -- writing to the flash memory, iCLASS blocks and value blocks --------------------
cases(None, None,
      "mem load -f mfc_default_keys --mfc", "mem load -f t55xx_default_pwds --t55", "mem load -f iclass_default_keys --iclass",
      ["!printf 'spiffs test file\\n' > up.txt", "mem spiffs upload -s up.txt -d up.txt", "mem spiffs tree",
       "mem spiffs dump -s up.txt -d back", "mem spiffs view -s up.txt"],
      "mem spiffs upload -s {t}/lf_EM4102-1.pm3 -d long.pm3", "mem spiffs remove -f t55xx_pwds.dic",
      "mem spiffs rename -s t55xx_pwds.dic -d new.dic", "mem spiffs copy -s t55xx_pwds.dic -d copy.dic")

# -- ISO 14443-A, with each card --------------------------------------------
ISO14A_CARDS = ["mfc1k", "mfc4k", "mfc1k-gen1a", "mfc1k-hardened", "mfc1k-static", "mfu", "mfu-ev1",
                "ntag213", "ntag215", "ntag216"]
for card in ISO14A_CARDS:
    cases(card, None, "hf 14a info", "hf 14a info -v", "hf 14a reader", "hf search")
for card in ["iclass", "iso15693"]:
    cases(card, None, "hf 14a info", "hf 14a reader", "hf search")

cases("mfc1k", None,
      ["hf 14a reader -@", "<enter 3>"], "hf 14a cuids -n 3", "hf 14a apdu -s 00A4040000",
      "hf 14a apdu -st -d 00a4040007a0000000041010", "hf 14a config", "hf 14a chaining", ["hf 14a antifuzz -4", "<enter 2>"],
      "hf 14a raw -sc 3000", "hf 14a raw -ak -b 7 26", ["hf 14a raw -ak -b 7 26", "hf 14a raw -k 93 20"],
      "hf 14a raw -a -c 6000", "hf 14a raw -sct 100 6000", "hf 14a raw -r -sc 5000",
      "hf 14a raw -s -c -v e050", ["hf 14a raw -sc 6000", "hf 14a list", "trace save -f raw"],
      ["hf 14a sim -t 1 -u 11223344", "<enter 2>"], ["hf 14a sim -t 1 -u 11223344 -x", "<enter 2>"],
      "hf 14a ndefread")
cases("ntag213", None,
      "hf 14a raw -sc 3004", "hf 14a raw -sc 60", "hf 14a raw -sc 3a0004", "hf 14a raw -sc 3C00",
      "hf 14a raw -sc 1bffffffff", "hf 14a raw -sct 100 3004",
      ["hf 14a sniff", "<enter 2>", "hf 14a list", "hf mfu list", "hf list 14a -x --frame", "trace save -f sniff"],
      ["hf 14a sniff -c -r -i", "<enter 2>", "hf mf list"],
      ["hf 14a sniff", "<enter 2>", "hf 14a list", "trace save -f sniff", "trace load -f sniff.trace",
       "trace list -1 -t mfu"],
      ["hf sniff", "data plot"], "hf plot", ["hf sniff", "data samples -n 1000", "data print -x"])

# -- protocols the cards here do not speak -----------------------------------
for card in [None, "mfc1k"]:
    cases(card, None,
          "hf 14b info", "hf 14b reader", "hf felica reader", "hf felica info", "hf legic info", "hf legic reader",
          "hf thinfilm info", "hf topaz info", "hf topaz reader", "hf fudan reader", "hf st25ta info",
          "hf lto info", "hf texkom reader", "hf tesla info", "hf mfdes info", "hf mfdes getuid", "hf mfdes lsapp",
          "hf seos info", "hf emrtd info", "hf cipurse info", "hf fido info", "hf gp info", "hf gallagher reader",
          "hf aliro info", "hf cepas info", "hf ksx6924 balance", "hf gst info", "hf ict info", "hf ictel info",
          "hf xerox info", "hf xerox reader", "hf 15 info", "hf 15 reader", "hf vas reader", "hf protectimus info",
          "hf mfp info", "hf ntag424 info", "hf iclass info", "hf iclass reader")

# -- the one card here which only talks ---------------------------------------
cases("thinfilm", None, "hf thinfilm info")

# -- MIFARE Classic -----------------------------------------------------------
cases("mfc1k", None,
      "hf mf info", "hf mf info -v", "hf mf info -n -v", "hf mf info --blk 4 -k FFFFFFFFFFFF",
      "hf mf rdbl --blk 0", "hf mf rdbl --blk 0 -b -k FFFFFFFFFFFF", "hf mf rdbl --blk 3 -v",
      "hf mf rdbl --blk 1 -k 112233445566", "hf mf rdbl --blk 70",
      "hf mf rdsc -s 0", "hf mf rdsc -s 15 -b", "hf mf rdsc -s 1 -v", "hf mf rdsc -s 1 -k 112233445566",
      ["hf mf wrbl --blk 4 -d 000102030405060708090a0b0c0d0e0f", "hf mf rdbl --blk 4"],
      ["hf mf wrbl --blk 0 -d 00112233000804000001020304050607", "hf mf rdbl --blk 0"],
      ["hf mf wrbl --blk 0 -d 00112233000804000001020304050607 --force", "hf mf rdbl --blk 0", "hf 14a reader"],
      ["hf mf wrbl --blk 7 -d a0a1a2a3a4a5ff078069b0b1b2b3b4b5", "hf mf rdbl --blk 7", "hf mf rdbl --blk 4 -k a0a1a2a3a4a5"],
      ["hf mf wrbl --blk 7 -d a0a1a2a3a4a500000000b0b1b2b3b4b5"],
      ["hf mf value --blk 4 -k FFFFFFFFFFFF --set 1000", "hf mf value --blk 4 -k FFFFFFFFFFFF --get", "hf mf rdbl --blk 4",
       "hf mf value --blk 4 -k FFFFFFFFFFFF --inc 23", "hf mf value --blk 4 -k FFFFFFFFFFFF --dec 5",
       "hf mf value --blk 4 -k FFFFFFFFFFFF --get"],
      ["hf mf value --blk 4 -k FFFFFFFFFFFF --set -2147483647", "hf mf value --blk 4 -k FFFFFFFFFFFF --get",
       "hf mf value --blk 4 -k FFFFFFFFFFFF --res --transfer 5", "hf mf rdbl --blk 5"],
      "hf mf value --blk 4 --set 1000",
      "hf mf chk", "hf mf chk -k FFFFFFFFFFFF --tblk 0", "hf mf chk --1k -f mfc_default_keys",
      "hf mf chk -a -f mfc_default_keys --no-default", ["hf mf chk --dump", "hf mf view -f " + MF1K + "-dump.bin"],
      ["hf mf chk --emu", "hf mf eview"],
      "hf mf fchk --1k", ["hf mf fchk --1k --dump"], "hf mf fchk --1k -f mfc_default_keys.dic",
      ["hf mf fchk --1k --emu", "hf mf eview"], "hf mf fchk --1k --mem", "hf mf fchk --blk 3 -a",
      "hf mf autopwn", "hf mf autopwn --1k -f mfc_default_keys", "hf mf autopwn -s 0 -a -k FFFFFFFFFFFF",
      "hf mf autopwn -v", "hf mf autopwn -l", "hf mf autopwn --mem", "hf mf autopwn --ns",
      "hf mf autopwn --suffix again",
      ["hf mf autopwn", "hf mf view -f " + MF1K + "-dump.bin -v", "hf mf view -f " + MF1K + "-dump.json"],
      "hf mf dump", ["hf mf dump", "hf mf dump", "hf mf view -f " + MF1K + "-dump.bin"],
      "hf mf dump --ns -v", "hf mf dump --legacy", "hf mf dump --mini --sk -f mini",
      ["hf mf fchk --1k --dump", "hf mf dump -k " + MF1K + "-key.bin"],
      ["hf mf fchk --1k --dump", "hf mf dump", "hf mf wrbl --blk 1 -d 11111111111111111111111111111111",
       "hf mf restore --1k", "hf mf rdbl --blk 1"],
      ["hf mf fchk --1k --dump", "hf mf dump", "hf mf restore --1k --force --ka -f " + MF1K + "-dump.bin -k " + MF1K + "-key.bin"],
      ["hf mf fchk --1k --dump", "hf mf wipe -f " + MF1K + "-key.bin", "hf mf dump --ns"],
      ["hf mf ndefformat", "hf mf ndefread", "hf mf mad"],
      "hf mf mad", "hf mf ndefread",
      ["hf mf sim --1k -u 11223344", "<enter 2>"], ["hf mf sim --1k -u 11223344 -i", "<enter 2>"],
      ["hf mf sim --1k -i -x", "<enter 2>"], ["hf mf sim --1k -u 11223344 -x -e", "<enter 4>", "hf mf egetsc -s 3"],
      ["hf mf eclr", "hf mf eview"],
      ["hf mf esetblk --blk 4 -d 00112233445566778899AABBCCDDEEFF", "hf mf egetblk --blk 4", "hf mf egetsc -s 1",
       "hf mf eview"],
      ["hf mf ecfill --1k", "hf mf eview", "hf mf esave", "hf mf ekeyprn"],
      ["hf mf dump", "hf mf eload -f " + MF1K + "-dump.bin", "hf mf eview", "hf mf esave -f emu"],
      ["hf mf eload -f {t}/mifare/s50-empty.bin", "hf mf egetsc -s 0"],
      ["hf mf eload -f {t}/mifare/s20-empty.json --mini", "hf mf eview --mini"],
      "hf mf nack", "hf mf nack -v", "hf mf darkside", "hf mf setmod",
      "hf mf nested --1k --blk 0 -a -k FFFFFFFFFFFF", "hf mf nested --blk 0 -a -k FFFFFFFFFFFF --tblk 4 --ta",
      "hf mf staticnested --1k --blk 0 -a -k FFFFFFFFFFFF",
      "hf mf hardnested --blk 0 -a -k FFFFFFFFFFFF --tblk 4 --ta", "hf saflok read", "hf mf cgetblk --blk 0",
      "hf mf gdmgetblk --blk 0", "hf mf gen3uid --uid 01020304", "hf mf gen3freeze", "hf mf gview")
cases("mfc4k", None,
      "hf mf info", "hf mf chk --4k", ["hf mf fchk --4k --dump"], "hf mf autopwn", "hf mf autopwn --4k",
      "hf mf dump --4k", "hf mf rdsc -s 39", "hf mf rdsc -s 32 -b", "hf mf rdbl --blk 255",
      ["hf mf fchk --4k --dump", "hf mf dump --4k", "hf mf wrbl --blk 200 -d 22222222222222222222222222222222",
       "hf mf restore --4k", "hf mf rdbl --blk 200"],
      ["hf mf ecfill --4k", "hf mf esave --4k"], "hf mf ndefformat --4k")
cases("mfc1k-hardened", None, "hf mf info", "hf mf autopwn", "hf mf fchk --1k", "hf mf dump")
cases("mfc1k-static", None, "hf mf info", "hf mf autopwn", "hf mf chk")
cases("mfc1k-keys", None,
      "hf mf info", "hf mf chk", "hf mf chk -a", "hf mf chk -b", ["hf mf fchk --1k --dump"], "hf mf autopwn",
      "hf mf autopwn -f mfc_default_keys.dic", "hf mf rdsc -s 3 -k 000000000000", "hf mf dump",
      ["hf mf fchk --1k --dump", "hf mf dump", "hf mf view -f hf-mf-0BADF00D-dump.bin"],
      ["hf mf autopwn", "hf mf wipe -f hf-mf-0BADF00D-key.bin", "hf mf fchk --1k"],
      ["hf mf chk --emu", "hf mf eview"], "hf mf mad")
cases("mfc1k-ndef", None,
      "hf mf info", "hf mf mad", "hf mf mad -v", "hf mf mad --aid e103 -v", "hf mf ndefread",
      "hf mf ndefread -v", ["hf mf ndefread -f ndef"], "mad read", "mad verify",
      "nfc mf cread", "hf mf autopwn", ["hf mf autopwn", "hf mf view -f hf-mf-C0FFEE11-dump.bin -v"],
      ["hf mf ndefformat", "hf mf ndefread"])
cases("mfc1k-gen1a", None,
      "hf mf info", "hf mf info -v", "hf mf cgetblk --blk 0", "hf mf cgetsc -s 0", "hf mf cview",
      ["hf mf csetuid -u 11223344", "hf 14a reader"],
      ["hf mf csetuid -w -u 11223344 -a 0004 -s 08", "hf mf cgetsc -s 0"],
      ["hf mf csetblk --blk 1 -d 000102030405060708090a0b0c0d0e0f", "hf mf cgetblk --blk 1"],
      ["hf mf csave", "hf mf view -f hf-mf-DEADBEEF-dump.bin"],
      ["hf mf csave", "hf mf csetblk --blk 1 -d ffffffffffffffffffffffffffffffff",
       "hf mf cload -f hf-mf-DEADBEEF-dump.bin", "hf mf cgetblk --blk 1"],
      ["hf mf cwipe", "hf mf cgetsc -s 0"], ["hf mf csave --emu", "hf mf cload --emu"], "hf mf autopwn",
      "hf mf gview")
cases(None, None, "hf mf info", "hf mf rdbl --blk 0", "hf mf chk", "hf mf fchk --1k", "hf mf autopwn",
      "hf mf dump", "hf mf cgetblk --blk 0")

# -- nested and static nested -----------------------------------------------------
for card in ["mfc1k-nested", "mfc1k-static-nested"]:
    uid = {"mfc1k-nested": "5CAB1E42", "mfc1k-static-nested": "31337A0F"}[card]
    cases(card, None,
          "hf mf info", "hf mf chk", "hf mf autopwn", "hf mf autopwn -s 0 -a -k FFFFFFFFFFFF -v",
          ["hf mf autopwn", f"hf mf view -f hf-mf-{uid}-dump.bin", f"hf mf dump -k hf-mf-{uid}-key.bin --ns"],
          "hf mf nested --1k --blk 0 -a -k FFFFFFFFFFFF", "hf mf nested --blk 0 -a -k FFFFFFFFFFFF --tblk 20 --ta",
          "hf mf nested --blk 0 -a -k FFFFFFFFFFFF --tblk 36 --tb", "hf mf nested --1k --blk 0 -a -k FFFFFFFFFFFF --dump",
          "hf mf staticnested --1k --blk 0 -a -k FFFFFFFFFFFF", "hf mf staticnested --1k --blk 0 -a -k FFFFFFFFFFFF --dumpkeys",
          ["script run hf_mf_autopwn", "<type y>", "<enter 3>"], "hf mf dump")

# -- MIFARE Ultralight and NTAG ------------------------------------------------
for card in ["mfu", "mfu-ev1", "ntag213", "ntag215", "ntag216"]:
    cases(card, None,
          "hf mfu info", ["hf mfu dump", f"hf mfu view -f hf-mfu-{MFU_UID}-dump.bin",
                          f"hf mfu view -f hf-mfu-{MFU_UID}-dump.json"],
          "hf mfu rdbl -b 4", "hf mfu ndefread", "nfc type2 read")
cases("ntag213", None,
      "hf mfu rdbl -b 0 -k FFFFFFFF", "hf mfu rdbl -b 0 -k 11223344", "hf mfu rdbl -b 44", "hf mfu rdbl -b 45",
      ["hf mfu wrbl -b 4 -d 01020304", "hf mfu rdbl -b 4"],
      ["hf mfu wrbl -b 6 -d 0102030405060708090a0b0c0d0e0f10", "hf mfu rdbl -b 6"],
      "hf mfu dump -k FFFFFFFF", "hf mfu dump --ns -z", "hf mfu dump -p 10 -q 4", "hf mfu dump -f mine",
      ["hf mfu dump", "hf mfu wrbl -b 5 -d 55555555", f"hf mfu restore -f hf-mfu-{MFU_UID}-dump.bin",
       "hf mfu dump --ns"],
      ["hf mfu dump", f"hf mfu restore -f hf-mfu-{MFU_UID}-dump.bin -s -e", "hf mfu dump --ns"],
      ["hf mfu ndefformat", "hf mfu ndefread"], ["hf mfu ndefformat --erase -v", "hf mfu dump --ns"],
      ["hf mfu wipe", "hf mfu dump --ns"], ["hf mfu setuid -u 04112233445566", "hf mfu info"], "hf mfu chk",
      ["hf mfu dump", f"hf mfu eload -f hf-mfu-{MFU_UID}-dump.bin", "hf mfu eview", "hf mfu esave -f emu"],
      ["hf mfu esetblk -b 4 -d 01020304", "hf mfu eview"],
      ["hf mfu sim -t 7", "<enter 2>"], ["hf mfu sim -t 2 -u 11223344556677 -v", "<enter 2>"],
      "hf mfu incr -c 0 -v 1", "hf mfu cauth -k 49454D4B41455242214E4143554F5946",
      "hf mfu aesauth -k 00000000000000000000000000000000", "hf mfu aesgetuid",
      # not "hf mf rdbl"/"rdsc"/"chk"/"fchk": pm3sim/mifare.py calls card_.key_matches()
      # unconditionally, which crashes its serve thread on a non-MIFARE-Classic HF card
      "hf mf info")

# -- iCLASS --------------------------------------------------------------------
ICLASS = "hf-iclass-4A678E15FEFF12E0"
cases("iclass", None,
      "hf iclass wrbl --blk 6 -d 0102030405060708 -k AEA684A6DAB23278", "hf iclass wrbl --blk 7 -d 1122334455667788 --ki 0 --elite",
      "hf iclass creditepurse --ki 1 -d FEFFFFFF",
      ["hf iclass dump --ki 0", f"hf iclass restore -f hf-iclass-4A678E15FEFF12E0-dump.bin --ki 0 --first 6 --last 9"],
      "hf iclass info", "hf iclass reader", ["hf iclass reader -@", "<enter 3>"],
      "hf iclass rdbl --blk 6 --ki 0", "hf iclass rdbl --blk 7 -k AEA684A6DAB23278", "hf iclass rdbl --blk 3 --ki 0",
      "hf iclass rdbl --blk 6 -k 0000000000000000", "hf iclass rdbl --blk 6 --ki 1 --credit",
      "hf iclass rdbl --blk 6 --ki 0 -v", "hf iclass rdbl --blk 6 --ki 0 --elite",
      ["hf iclass rdbl --blk 6 --ki 0 -@", "<enter 2>"],
      "hf iclass dump --ki 0", "hf iclass dump -k AEA684A6DAB23278 --credit FDCB5A52EA8F3090",
      "hf iclass dump --ki 0 -z", "hf iclass dump --ki 0 --ns", "hf iclass dump --ki 0 -f mine",
      ["hf iclass dump --ki 0", f"hf iclass view -f {ICLASS}-dump.bin", f"hf iclass view -f {ICLASS}-dump.json -v"],
      ["hf iclass dump --ki 0", f"hf iclass eload -f {ICLASS}-dump.json", "hf iclass eview", "hf iclass esave -f emu"],
      ["hf iclass wrbl --blk 6 -d 0102030405060708 --ki 0"], "hf iclass chk -f iclass_default_keys.dic",
      ["hf iclass sim -t 0 --csn 031fec8af7ff12e0", "<enter 2>"], "hf search", "hf iclass sam -d a005a103800104")

# -- ISO 15693 -----------------------------------------------------------------
TAG15 = "hf-15-E007000012345678"
cases("iso15693", None,
      "hf 15 info", "hf 15 info -*", "hf 15 info -u E007000012345678 -v", "hf 15 reader",
      ["hf 15 reader -@", "<enter 3>"],
      "hf 15 rdbl -* -b 0", "hf 15 rdbl -u E007000012345678 -b 1 -v", "hf 15 rdbl -* -b 100",
      "hf 15 rdmulti -* -b 0 --cnt 6", "hf 15 rdmulti -u E007000012345678 -b 2 --cnt 3 -o",
      ["hf 15 wrbl -* -b 8 -d 01020304", "hf 15 rdbl -* -b 8"],
      "hf 15 dump", ["hf 15 dump -*", f"hf 15 view -f {TAG15}-dump.bin", f"hf 15 view -f {TAG15}-dump.json"],
      "hf 15 dump --ns -z",
      ["hf 15 dump", "hf 15 wrbl -* -b 1 -d 00000000", f"hf 15 restore -* -f {TAG15}-dump.bin", "hf 15 rdbl -* -b 1"],
      "hf 15 raw -ac -d 260100", "hf 15 raw -ac -d 022B", "hf 15 raw -ac -d 022000", "hf 15 raw -ac -d 02ff",
      "hf 15 writeafi --afi 12", "hf 15 writedsfid --dsfid 12", "hf 15 findafi",
      "hf 15 csetuid -u E011223344556677", "hf 15 csetuid -u E011223344556677 --v2", ["hf 15 wipe -*", "hf 15 dump --ns"],
      ["hf 15 sniff", "hf 15 list", "trace save -f iso15"], "hf 15 eview", "hf search")

# -- LF: each tag ----------------------------------------------------------------
LF_TAGS = {"em410x": "lf em 410x reader", "hid": "lf hid reader", "indala": "lf indala reader",
           "fdxb": "lf fdxb reader", "awid": "lf awid reader", "viking": "lf viking reader",
           "ioprox": "lf io reader"}
for tag, reader in LF_TAGS.items():
    cases(None, tag, "lf search", "lf search -u", "lf search -c", reader, [reader, "data samples -n 2000", "data print -x"],
          "auto")

cases(None, "em410x",
      "lf read", "lf read -s 20000 -v", ["lf read", "data rawdemod --am", "data print -x"], ["lf read", "data save -f capture"],
      ["lf read", "lf search -1"], ["lf em 410x reader -@", "<enter 3>"], ["lf em 410x watch", "<enter 3>"],
      ["lf em 410x sim --id 0F0368568B", "<enter 2>"], ["lf em 410x spoof", "<enter 2>"],
      ["!printf '0F0368568B\\n1122334455\\n' > ids.txt", "lf em 410x brute -f ids.txt", "<enter 4>"],
      ["lf sniff", "data plot"], "lf sniff -s 5000 -v", ["lf read -@", "<enter 3>"], "lf config",
      ["lf config -b 4 -a 1", "lf read", "lf em 410x reader", "lf config --reset"],
      ["lf config -b 1 --dec 2", "lf read -s 4000", "data print", "lf config -r"],
      ["lf config -b 8 --dec 3 --134", "lf read", "data rawdemod --am", "lf config"],
      ["lf config -t 20 -s 100", "lf read -s 1000", "lf config -r"],
      "lf cmdread -d 50 -z 116 -o 166 -e R -s 4000", "lf relay")
cases(None, None,
      "lf read", "lf em 410x reader", "lf hid reader", "lf hitag info", "lf hitag reader", "lf hitag hts reader",
      "lf hitag htu reader", "lf hitag pro reader", "lf em 4x05 info", "lf em 4x05 chk -e 1122334455", "lf em 4x50 info",
      "lf em 4x50 reader", "lf em 4x70 info", "lf pcf7931 reader", "lf ti reader", "lf cotag reader",
      "lf motorola reader", "lf visa2000 reader", "lf t55xx detect", "lf t55xx read -b 0", "auto")
cases(None, "hid",
      ["lf hid watch", "<enter 3>"], ["lf hid sim -w H10301 --fc 31 --cn 337", "<enter 2>"],
      ["lf awid watch", "<enter 2>"], ["lf io watch", "<enter 2>"], ["lf hid reader -@", "<enter 3>"],
      ["lf hid brute -w H10301 --field fc --fc 224 --cn 6278 -d 200", "<enter 3>"],
      ["lf hid brute -v -w H10301 --field cn --fc 21 --cn 65533 --up -d 100", "<enter 3>"])
cases(None, "awid", ["lf awid brute --fmt 26 --fc 50 -d 200", "<enter 3>"], ["lf awid sim --fmt 26 --fc 50 --cn 1337", "<enter 2>"])
cases(None, "indala", ["lf indala sim -r a0000000c2c436c1", "<enter 2>"], ["lf indala reader -@", "<enter 3>"])
cases(None, "fdxb", ["lf fdxb sim -c 999 -n 112233", "<enter 2>"], ["lf viking sim --cn 00001337", "<enter 2>"])
for command in ["lf gallagher sim --rc 1 --fc 22153 --cn 1253518 --il 1", "lf keri sim --id 112233",
                "lf noralsy sim --cn 112233", "lf presco sim -c 1e1a 1234", "lf pyramid sim --fc 123 --cn 11223",
                "lf jablotron sim --cn 01b669", "lf nedap sim --st 1 --cc 101 --id 1337", "lf paradox sim --fc 96 --cn 40426",
                "lf motorola sim", "lf visa2000 sim --cn 112233", "lf sim", "lf simask --am", "lf simfsk", "lf simpsk"]:
    cases(None, None, ["data load -f {t}/lf_EM4102-1.pm3", command, "<enter 2>"])

# -- LF: cloning to a T5577 and reading it back ------------------------------------
CLONES = [
    ("lf em 410x clone --id 0F0368568B", "lf em 410x reader"),
    ("lf em 410x clone --id 1234567890 --clk 32", "lf em 410x reader"),
    ("lf electra clone --id 0F0368568B", "lf em 410x reader"),
    ("lf hid clone -w H10301 --fc 31 --cn 337", "lf hid reader"),
    ("lf hid clone -r 2006ec0c86", "lf hid reader"),
    ("lf hid clone -r 09e000000001400076000c86", "lf hid reader"),
    ("lf avid clone --id 046794110", "lf avid reader"),
    ("lf awid clone --fmt 26 --fc 50 --cn 1337", "lf awid reader"),
    ("lf destron clone --uid 1A2B3C4D5E", "lf destron reader"),
    ("lf fdxb clone -c 999 -n 112233 -a", "lf fdxb reader"),
    ("lf gallagher clone --rc 0 --fc 9876 --cn 1234 --il 1", "lf gallagher reader"),
    ("lf gproxii clone --xor 141 --fmt 26 --fc 123 --cn 1337", "lf gproxii reader"),
    ("lf idteck clone -r 4944544B351FBE4B", "lf idteck reader"),
    ("lf indala clone -r a0000000a0002021", "lf indala reader"),
    ("lf indala clone --fc 123 --cn 1337", "lf indala reader"),
    ("lf indala clone -r 80000001b23523a6c2e31eba3cbee4afb3c6ad1fcf649393928c14e5", "lf indala reader"),
    ("lf io clone --vn 1 --fc 101 --cn 1337", "lf io reader"),
    ("lf jablotron clone --cn 01b669", "lf jablotron reader"),
    ("lf keri clone -t i --cn 12345", "lf keri reader"),
    ("lf motorola clone -r a0000000a0002021", "lf motorola reader"),
    ("lf nedap clone --st 1 --cc 101 --id 1337", "lf nedap reader"),
    ("lf nexwatch clone --cn 521512301 -m 1 --nc", "lf nexwatch reader"),
    ("lf noralsy clone --cn 112233", "lf noralsy reader"),
    ("lf pac clone --cn CD4F5552", "lf pac reader"),
    ("lf paradox clone --fc 96 --cn 40426", "lf paradox reader"),
    ("lf paxton clone --id 74222750 --t55", "lf em 410x reader"),
    ("lf presco clone -c 1e1a", "lf presco reader"),
    ("lf pyramid clone --fc 123 --cn 11223", "lf pyramid reader"),
    ("lf securakey clone -r 7FCB400001ADEA5344300000", "lf securakey reader"),
    ("lf viking clone --cn 01A337", "lf viking reader"),
    ("lf visa2000 clone --cn 112233", "lf visa2000 reader"),
    ("lf trovan clone --id 1022000000084146", "lf trovan reader"),
    ("lf ti writer -r 1234567812345678", "lf ti reader"),
]
for clone, reader in CLONES:
    cases(None, "t5577", [clone, reader, "lf search", "lf t55xx detect"])

# -- T55xx ----------------------------------------------------------------------
cases(None, "t5577",
      "lf search", "lf t55xx detect", ["lf t55xx detect", "lf t55xx dump"], "lf t55xx read -b 0",
      ["lf t55xx detect", "lf t55xx write -b 1 -d 11223344", "lf t55xx read -b 1"], ["lf t55xx detect", "lf t55xx info"],
      "lf t55xx trace", "lf t55xx p1detect",
      ["lf t55xx detect", "lf t55xx protect -n 11223344", "lf t55xx detect -p 11223344", "lf t55xx read -b 7 -p 11223344 -o",
       "lf t55xx read -b 0 -p 11223344"],
      ["lf t55xx wipe", "lf t55xx detect"], "lf t55xx chk -m", "lf t55xx chk", "lf t55xx bruteforce -s 51243640 -e 51243650",
      "lf t55xx resetread", "lf t55xx resetread -1", "lf t55xx special", "lf t55xx wakeup -p 11223344", "lf t55xx config",
      ["lf t55xx config --FSK1 --rate 50", "lf t55xx config"], "lf t55xx deviceconfig", "lf t55xx deviceconfig -a 30",
      "lf t55xx recoverpw -p 11223344", "lf t55xx dangerraw -b 0 -d 00000000 -p 0",
      ["lf em 410x clone --id 0F0368568B", "lf t55xx detect", "lf t55xx dump", "lf t55xx wipe",
       "lf t55xx restore -f lf-t55xx-000880E0-dump.bin", "lf em 410x reader"],
      ["lf em 410x clone --id 0F0368568B", "lf t55xx detect", "lf t55xx dump --override -f card", "lf t55xx wipe",
       "lf t55xx restore -f card.bin", "lf em 410x reader"])
cases(None, "t5577-password",
      "lf t55xx detect", "lf t55xx chk", "lf t55xx chk -m", ["lf t55xx detect -p 51243648", "lf t55xx read -b 1 -p 51243648"],
      ["lf t55xx detect -p 51243648", "lf t55xx dump -p 51243648"], ["lf t55xx wipe -p 51243648", "lf t55xx detect"],
      "lf search", "lf t55xx bruteforce -s 51243640 -e 51243650", "lf em 410x reader")

# -- Lua scripts ------------------------------------------------------------------
cases("mfc1k", None,
      ["script run hf_mf_keycheck", "<type y>", "<type >"], ["script run hf_mf_dump_luxeo"], "script run hf_mf_em_util",
      ["script run hf_mf_uidkeycalc", "<type y>", "<type >"], "script run hf_mf_uidkeycalc_mizip",
      ["script run hf_mf_autopwn", "<type y>"],
      "script run hf_mf_tnp3_dump", "script run hf_mf_tnp3_dump -n", ["script run hf_mf_tnp3_sim", "<enter 2>"],
      "script run hf_mf_sim_hid -f 1 -c 100", "script run hf_mf_uid_downgrade -f 1 -c 5",
      "script run hf_mf_mini_dumpdecrypt", "script run mfc_hammerlite -w 3",
      ["script run hf_mf_format -k FFFFFFFFFFFF -n 112233445566 -a FF0780", "<type y>"],
      "script run hf_14a_raw -o -x 6000F57b", ["script run hf_14a_raw -o -p -c -x 3000", "hf 14a list"],
      ["script run hf_mf_uidbruteforce -s 0x11223344 -e 0x11223346 -t 100 -x mfc", "<enter 2>", "<enter 2>", "<enter 2>"])
cases("mfc1k-gen1a", None,
      ["script run hf_mf_magicrevive", "<type y>"], ["script run hf_mf_magicrevive -u", "<type y>"],
      "script run hf_mf_em_util", "script run hf_mf_uscuid_prog -t 2 -u 04A72B85489F51",
      "script run hf_mf_ultimatecard -c",
      ["hf mf csave", "script run data_mf_bin2eml -i hf-mf-DEADBEEF-dump.bin -o hf-mf-DEADBEEF-dump.eml",
       "script run hf_mf_gen3_writer", "<type n>", "<type 1>", "<type n>", "<type n>", "<type y>", "<type y>"])
cases("ntag213", None,
      "script run ntag_getsig", ["script run ntag_clean", "hf mfu dump --ns"], "script run hf_ndef_dump",
      "script run hf_ndef_dump -v", ["script run hf_mfu_setuid -u 04112233445566", "hf mfu info"],
      ["script run hf_mfu_magicwrite -u 04112233445566", "hf 14a reader"],
      "script run ntag_hammertime -w 3 -r 2 -z 2 -f 5 -s 4 -e 8",
      "script run hf_ntag_bruteforce -s 00000000 -e 00000003", "script run hf_ntag_dt -x pass -p DNGR -n SUDO",
      "script run hf_ntag_3d -c 46 -m 50 -p 5448 -s 4555 -l 200", "script run hf_14a_protectimus_nfc -i",
      "script run hf_mfu_amiibo_restore", "script run hf_mfu_ultra -k FFFFFFFF -q")
cases("mfu-ev1", None, "script run mfuev1_counter_reset -c 0", "script run ntag_getsig")
cases("mfc1k-ndef", None, "script run hf_ndef_dump", ["script run hf_mf_keycheck", "<type n>"])
cases("iso15693", None, "script run hf_15_magic -u E004013344556677", "script run hf_15_magic -u E004013344556677 -a")
cases("ntag213", None,
      ["script run hf_14a_aztek"], "script run hf_14a_i2crevive", "script run hf_14a_read_ltocm",
      ["script run hf_14a_simapdu", "<enter 2>"], ["script run hf_14b_calypso", "<enter 3>"],
      ["script run hf_14b_mobib", "<enter 3>"], ["script run hf_legic", "<type q>", "<enter 3>"],
      "script run hf_legic_buffer2card", "script run hf_mfp_raw",
      "script run hf_i2c_plus_2k_utils -m r -b 04")
cases(None, "t5577",
      ["script run lf_t55xx_reset", "lf t55xx detect"],
      ["script run lf_awid_bulkclone -f 1 -b 1000", "<type y>", "<type q>"],
      ["script run lf_hid_bulkclone -f 1 -b 1000 -c 2", "<enter 2>", "lf hid reader"],
      ["script run lf_hid_bulkclone_v2 -f 1 -b 1000", "<enter 2>", "<type q>"],
      ["script run lf_ioprox_bulkclone -f 1 -b 1000", "<enter 2>", "<type q>"],
      ["script run lf_em4100_bulk -s 1122334455", "<type q>"],
      ["script run lf_electra -s 11AA22BB55", "lf em 410x reader"],
      "script run lf_t55xx_chk -s 2024 -e 2024 -y", "script run lf_t55xx_chk_date",
      ["script run lf_t55xx_fix", "<type q>"], ["script run lf_t55xx_multiwriter", "<type q>"],
      "script run multi_bruteforce -r viking -b 1 -c 2 -t 1", "script run lf_ht2_paxton",
      ["script run lf_em_tearoff_protect -n 2 -s 200 -e 210", "<enter 3>"],
      ["script run lf_em_tearoff -n 2 -s 200 -e 202", "<enter 3>"], "script run lf_em4x05_kybercrystals")
cases(None, "em410x", "script run lf_ident_json -c 1 -s 1", "script run lf_electra -e")
cases(None, None, "script run mem_readpwd", "script run mem_readpwd -o 0 -l 64", "script run mem_spiffs_readpwd",
      "script run init_rdv4")

# -- Python scripts, and the pm3 module -------------------------------------------
cases("ntag213", None, "script run hf_mfu_uscuid -r", "script run umc_tool", "script run ntag22x_suncmac_recovery -h")
cases("mfu-ev1", None, "script run mfuev1_counter_reset -c 0", "script run mfuev1_counter_reset -c 0 -f")
cases("mfc1k", None, "script run mf_backdoor_dump", "script run fm11rf08s_recovery", "script run fm11rf08s_full")
cases("mfc1k-static", None, "script run fm11rf08s_recovery")
cases(None, None, "script run read_t-union", ["script run theremin.py", "<enter 4>"],
      "script run {share}/online_probe.py", ["script run {share}/online_stream.py", "<enter 3>"],
      "script run {share}/online_probe.lua")
cases("mfc1k", None, "script run {share}/online_probe.py", "script run {share}/online_probe.lua")

# (case title, [(pattern, replacement)]): test data a script draws at random, left out of the
# output and of what was sent to the reader
NOISE = [
    ("mfc_hammerlite", [(r"data: [0-9A-F ]{47}", "data: <random>"), (r"(?m)^(CMD_\S*WRITEBL\S* \[\d+\]).*$", r"\1")]),
    ("ntag_hammertime", [(r"Writing [0-9A-F]{8}", "Writing <random>"),
                         (r"(?m)^(CMD_HF_ISO14443A_READER \[22\] [0-9a-f]*a2[0-9a-f]{2})[0-9a-f]{8}$",
                          r"\1<random>")]),
]

# (case title, why): differences which are not Android's, listed apart from the others
KNOWN = [
    ("lf t55xx deviceconfig -a|script run init_rdv4",
     "upstream reads the options not given uninitialised (argtable3 does not clear "
     "ival[]), so each build sends what its heap held there; the reader applies every value but 0 -- "
     "init_rdv4.lua hits this through its own `lf t55xx deviceconfig --rN ...` calls, which leave -f/-g unset"),
    ("script run lf_(electra|t55xx_(fix|multiwriter))|script run lf_ht2_paxton",
     "these scripts find their own log file with the MS-DOS idiom `io.popen('dir ... 2>nul:')`; on Linux that "
     "makes a literal file named nul: holding dir's stderr, never read back. The app's `dir` (pm3pty.c) execs "
     "`ls -C`, a different program from upstream's GNU dir, so that stderr differs; the log file the script "
     "actually reads, and everything it prints, are the same on both sides"),
    ("script run mem_spiffs_readpwd",
     "its default filename (hf_bog.log) is not on the simulated flash; CMD_SPIFFS_STAT answers with status "
     "PM3_EFILE and no data (as the real firmware does for a missing file), but l_GetFromFlashMemSpiffs "
     "(client/src/scripting.c) never checks resp.status and reads the file length from an NG reply's data "
     "buffer, which a zero-length frame leaves exactly as it was on the stack before the call -- not Android's: "
     "the same stale read happens on a real desktop build, just with whatever garbage was on its own stack"),
]

# files written into the share directory, both clients read them from there
PROBES = {
    "online_probe.py": '''
import pm3
p = pm3.pm3()
p.console("hw status", capture=False)
p.console("hf 14a info", quiet=True)
print(repr(p.grabbed_output))
p.console("hf mf rdbl --blk 0", capture=True, quiet=False)
print(len(p.grabbed_output.splitlines()), p.name)
for command in ("hw ping", "hf mf chk --1k", "lf search"):
    print(command, "->", p.console(command, capture=True, quiet=True))
    print(p.grabbed_output)
''',
    "online_stream.py": '''
import pm3
p = pm3.pm3()
readings = []
p.console_stream("hf tune --value", lambda text: readings.append(text.strip()))
print("got readings:", len(readings) > 3, readings[:2])
''',
    "online_probe.lua": '''
local cmds = require('commands')
core.console('hf 14a info')
core.clearCommandBuffer()
core.SendCommandNG(cmds.CMD_PING, 'deadbeef00ff8081')
local reply, err = core.WaitForResponseTimeout(cmds.CMD_PING, 2000)
if reply then
    print(#reply, (reply:sub(1, 40):gsub('.', function(c) return string.format('%02x', c:byte()) end)))
else
    print(err)
end
core.SendCommandNG(cmds.CMD_STATUS, '')
print(core.WaitForResponseTimeout(cmds.CMD_STATUS, 2000) and 'status' or 'no status')
''',
}
