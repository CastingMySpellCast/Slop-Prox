# SPDX-License-Identifier: GPL-3.0-or-later
"""HF ISO14443-A reader and MIFARE Classic cards, for the simulator.

Card models are plain 1K/4K/Mini memory images with configurable keys and
access bits, plus an optional Gen1A magic backdoor. Crypto1 itself is not
implemented: auth is checked by comparing keys in the clear, so `hf mf chk`,
`autopwn`'s dictionary stage, `rdbl`/`wrbl`, `dump`, `cload`/`csave` and
`sim` all exercise the real wire protocol and client parsing. `nested`,
`hardnested` and the darkside attack, which depend on the real crypto
stream, are not modelled; cards built with a weak/static PRNG still let
`hf mf info` print that fingerprint from `detect_classic_prng` /
`detect_classic_static_nonce`, which this module answers directly.
"""
import struct

from .core import C, Card, SUCCESS, card, on

MFBLOCK = 16
SECTOR_TRAILER_DEFAULT_ACL = bytes([0xFF, 0x07, 0x80]) + bytes([0x69])
# include/protocols.h -- a different header than core.py's C[] reads (pm3_cmd.h only)
MIFARE_AUTH_KEYA = 0x60


def _sector_count(blocks):
    if blocks <= 128:
        return blocks // 4
    return 32 + (blocks - 128) // 16


def _first_block(sector):
    return sector * 4 if sector < 32 else 128 + (sector - 32) * 16


def _blocks_in_sector(sector):
    return 4 if sector < 32 else 16


class Mifare1a(Card):
    """A MIFARE Classic 1K/2K/4K/Mini tag, with plain-compare auth."""
    band = "hf"

    def __init__(self, uid, blocks=64, sak=0x08, atqa=(0x04, 0x00), weak_prng=True,
                 static_nonce=False, gen1a=False, keys=None, data=None):
        self.uid = bytes.fromhex(uid) if isinstance(uid, str) else bytes(uid)
        self.blocks = blocks
        self.sak = sak
        self.atqa = bytes(atqa)  # [0]=LSB (first byte on the wire), [1]=MSB -- 0x0004 for 1K is (0x04, 0x00)
        self.weak_prng = weak_prng
        self.static_nonce = static_nonce
        self.gen1a = gen1a
        self.mem = bytearray(blocks * MFBLOCK)
        self._init_block0()
        self._init_trailers(keys or {})
        if data:
            self.mem[:len(data)] = data

    def _init_block0(self):
        bcc = self.uid[0] ^ self.uid[1] ^ self.uid[2] ^ self.uid[3]
        self.mem[0:4] = self.uid
        self.mem[4] = bcc
        self.mem[5] = self.sak
        self.mem[6:8] = bytes([self.atqa[0], self.atqa[1]])  # block 0: UID,BCC,SAK,ATQA LSB,ATQA MSB
        self.mem[8:16] = bytes(range(8))  # manufacturer bytes, arbitrary but stable

    def _init_trailers(self, keys):
        for sector in range(_sector_count(self.blocks)):
            trailer = _first_block(sector) + _blocks_in_sector(sector) - 1
            key_a, key_b = keys.get(sector, (b"\xff" * 6, b"\xff" * 6))
            off = trailer * MFBLOCK
            self.mem[off:off + 6] = key_a
            self.mem[off + 6:off + 10] = SECTOR_TRAILER_DEFAULT_ACL
            self.mem[off + 10:off + 16] = key_b

    def sector_of(self, block):
        return block // 4 if block < 128 else 32 + (block - 128) // 16

    def trailer_of(self, block):
        s = self.sector_of(block)
        return _first_block(s) + _blocks_in_sector(s) - 1

    def key_matches(self, block, keytype, key):
        trailer = self.mem[self.trailer_of(block) * MFBLOCK: self.trailer_of(block) * MFBLOCK + MFBLOCK]
        ref = trailer[0:6] if keytype == 0 else trailer[10:16]
        return bytes(key) == bytes(ref)

    def read_block(self, block):
        return bytes(self.mem[block * MFBLOCK:(block + 1) * MFBLOCK])

    def write_block(self, block, data):
        self.mem[block * MFBLOCK:(block + 1) * MFBLOCK] = data[:MFBLOCK]


@card("mfc1k")
def _mfc1k():
    return Mifare1a("1A2B3C4D", blocks=64, sak=0x08, weak_prng=True)


@card("mfc1k-hardened")
def _mfc1k_hardened():
    return Mifare1a("9A8B7C6D", blocks=64, sak=0x08, weak_prng=False)


@card("mfc1k-static")
def _mfc1k_static():
    return Mifare1a("55667788", blocks=64, sak=0x08, weak_prng=False, static_nonce=True)


@card("mfc4k")
def _mfc4k():
    return Mifare1a("11223344", blocks=256, sak=0x18, atqa=(0x02, 0x00), weak_prng=True)


@card("mfc1k-gen1a")
def _mfc1k_gen1a():
    return Mifare1a("DEADBEEF", blocks=64, sak=0x08, weak_prng=True, gen1a=True)


# -- HF 14A select -----------------------------------------------------------

def _select_status(dev):
    """Returns (status, card) for the select the client is about to do."""
    if dev.hf is None:
        return 0, None
    return 1, dev.hf


def _iso14a_card_select(card_):
    """Packs iso14a_card_select_t: uid[10], uidlen, atqa[2], sak, ats_len, ats[256]."""
    uid = card_.uid
    body = uid + bytes(10 - len(uid)) + bytes([len(uid)]) + bytes([card_.atqa[0], card_.atqa[1]]) + \
        bytes([card_.sak, 0]) + bytes(256)
    return body


@on("CMD_HF_ISO14443A_READER")
def iso14443a_reader(dev, pkt):
    flags, timeout, wait_us, length, lenbits = pkt.unpack("<IIIHH")
    data = pkt.data[16:16 + length]
    CONNECT, RAW, APPEND_CRC, NO_SELECT = 1, 8, 32, 128

    if flags & CONNECT:
        status, card_ = _select_status(dev)
        if flags & NO_SELECT == 0:
            sel = _iso14a_card_select(card_) if card_ else bytes(266)
            dev.reply("CMD_HF_ISO14443A_READER", struct.pack("<HBB", len(sel), status, 0) + sel)
            if status == 0:
                return
    if flags & RAW:
        cmd = data
        reply = _iso14a_exchange(dev, cmd) if cmd else b""
        dev.reply("CMD_HF_ISO14443A_READER", struct.pack("<HBB", len(reply), 0, 0) + reply)


@on("CMD_HF_ISO14443A_ENUM")
def iso14443a_enum(dev, pkt):
    """Replies iso14a_enum_t: count, flags, then uid[10], uidlen, sak, atqa[2], type per tag."""
    cards = b""
    if hasattr(dev.hf, "atqa"):  # one 14a card at most; the firmware reads ATQA only with several
        uid = dev.hf.uid
        cards = uid + bytes(10 - len(uid)) + bytes([len(uid), dev.hf.sak, 0, 0, 0])
    dev.reply("CMD_HF_ISO14443A_ENUM", bytes([1 if cards else 0, 0]) + cards)


def _weak_nonce(seed):
    """A 32-bit nonce that `validate_prng_nonce` (common/crapto1/crypto1.c)
    accepts: feed the swapped top half through its 16-bit filter and put the
    result back as the bottom half, exactly what a weak-PRNG card's own LFSR
    would produce."""
    def swap(x):
        return ((x & 0xFF) << 8) | (x >> 8)

    x = swap(seed & 0xFFFF)
    for _ in range(16):
        bit = (x ^ (x >> 2) ^ (x >> 3) ^ (x >> 5)) & 1
        x = ((x >> 1) | (bit << 15)) & 0xFFFF
    return ((seed & 0xFFFF) << 16) | swap(x)


def _hard_nonce(seed):
    """A nonce that does not satisfy `validate_prng_nonce`."""
    nonce = _weak_nonce(seed)
    return nonce ^ 1  # flip a low bit: still fails the filter check


def _iso14a_exchange(dev, cmd):
    """A tiny ISO 14443-A reply for RATS and a MIFARE auth nonce, enough for
    the client's own parsing (`hf mf info`'s ATS probe and PRNG fingerprint)."""
    card_ = dev.hf
    if card_ is None:
        return b""
    if hasattr(card_, "raw"):  # a card model that answers for itself
        return card_.raw(cmd)
    if cmd[:1] == b"\xe0":  # RATS
        ats = bytes([0x05, 0x78, 0x77, 0x80, 0x02])  # TL, T0(TA/TB/TC absent), historical...
        from .core import crc16_a
        return ats + crc16_a(ats)
    if cmd[:1] in (b"\x60", b"\x61"):  # MIFARE_AUTH_KEYA / KEYB, block follows
        nonce = _weak_nonce(0x1234) if card_.weak_prng else _hard_nonce(0x1234)
        return struct.pack(">I", nonce)
    return b""


def _classic(dev):
    """The card on the antenna if it is a MIFARE Classic; to these commands anything else is none."""
    return dev.hf if isinstance(dev.hf, Mifare1a) else None


# -- key check / read / write -------------------------------------------------

@on("CMD_HF_MIFARE_CHKKEYS")
def chkkeys(dev, pkt):
    """keytype, blockno, cleartrace, rfu, keycnt, then keycnt*6 bytes of keys."""
    card_ = _classic(dev)
    keytype, blockno, _clear, _rfu, keycnt = pkt.data[0], pkt.data[1], pkt.data[2], pkt.data[3], pkt.data[4]
    keys = pkt.data[5:5 + keycnt * 6]
    if card_ is None:
        dev.reply("CMD_HF_MIFARE_CHKKEYS", bytes(7), status="PM3_ETIMEOUT")
        return
    for i in range(keycnt):
        key = keys[i * 6:i * 6 + 6]
        if card_.key_matches(blockno, keytype, key):
            dev.reply("CMD_HF_MIFARE_CHKKEYS", key + b"\x01")
            return
    dev.reply("CMD_HF_MIFARE_CHKKEYS", bytes(6) + b"\x00", status="PM3_EUNDEF")


@on("CMD_HF_MIFARE_CHKKEYS_FAST")
def chkkeys_fast(dev, pkt):
    """sectorcnt, first/last chunk, strategy, use_flash, key_count, singlesector_params(u16),
    skip_sectors[5], then key_count*6 key bytes. Always answers with the full
    480+10+1 byte key table (newer-firmware shape): sector_t[40] (12 bytes each:
    keyA[6], keyB[6]), then an 8-byte bitmask of found key A's (bit 2n) and key
    B's (bit 2n+1) for sectors 0..63, a 2-byte extension for sectors 64..79, and
    a strategy-1 marker byte."""
    card_ = _classic(dev)
    sectorcnt, first_chunk, last_chunk, strategy, use_flash, key_count = pkt.data[0:6]
    singlesector = struct.unpack_from("<H", pkt.data, 6)[0]
    keys = pkt.data[13:13 + key_count * 6]  # header is 6 + u16 + skip_sectors[5] = 13 bytes
    found_mask = 0
    found_count = 0
    table = bytearray(480)
    if card_ is not None:
        for sector in range(min(sectorcnt, 40)):
            trailer = _first_block(sector) + _blocks_in_sector(sector) - 1
            for keytype in (0, 1):
                for i in range(key_count):
                    key = keys[i * 6:i * 6 + 6]
                    if card_.key_matches(trailer, keytype, key):
                        off = sector * 12 + keytype * 6
                        table[off:off + 6] = key
                        found_mask |= 1 << (sector * 2 + keytype)
                        found_count += 1
                        break
    if singlesector & 0x8000:  # MFC_CHKKEYS_FAST_SINGLE_SECTOR
        block_no = singlesector & 0xFF
        keytype = (singlesector >> 8) & 1
        if card_ is not None:
            for i in range(key_count):
                key = keys[i * 6:i * 6 + 6]
                if card_.key_matches(block_no, keytype, key):
                    dev.reply("CMD_HF_MIFARE_CHKKEYS_FAST", key, status=1)
                    return
        dev.reply("CMD_HF_MIFARE_CHKKEYS_FAST", b"", status=0)
        return
    # chk_fast_pack (armsrc/mifarecmd.c): the 64-bit mask is num_to_bytes'd (big
    # endian), the 16-bit extension is split low-byte-first; bytes_to_num and the
    # client's own (asBytes[489]<<8 | asBytes[488]) read them back the same way.
    payload = bytes(table) + struct.pack(">Q", found_mask & 0xFFFFFFFFFFFFFFFF) + \
        struct.pack("<H", (found_mask >> 64) & 0xFFFF) + b"\xff"
    dev.reply("CMD_HF_MIFARE_CHKKEYS_FAST", payload, status=found_count)


@on("CMD_HF_MIFARE_READBL")
def readbl(dev, pkt):
    blockno, keytype = pkt.data[0], pkt.data[1]
    key = pkt.data[2:8]
    card_ = _classic(dev)
    if card_ is not None and card_.key_matches(blockno, keytype, key) and blockno < card_.blocks:
        dev.reply("CMD_HF_MIFARE_READBL", card_.read_block(blockno))
    else:
        dev.reply("CMD_HF_MIFARE_READBL", bytes(MFBLOCK), status="PM3_EUNDEF")


@on("CMD_HF_MIFARE_READSC")
def readsc(dev, pkt):
    sectorno, keytype = pkt.data[0], pkt.data[1]
    key = pkt.data[2:8]
    card_ = _classic(dev)
    first = _first_block(sectorno)
    count = _blocks_in_sector(sectorno)
    if card_ is not None and card_.key_matches(first, keytype, key):
        dev.reply("CMD_HF_MIFARE_READSC", b"".join(card_.read_block(first + i) for i in range(count)))
    else:
        dev.reply("CMD_HF_MIFARE_READSC", bytes(MFBLOCK * count), status="PM3_EUNDEF")


@on("CMD_HF_MIFARE_WRITEBL_EX")
def writebl_ex(dev, pkt):
    # MifareWakeupType wakeup(u8), auth_cmd(u8), key[6], write_cmd(u8), block_no(u8), block_data[16]
    key = pkt.data[2:8]
    auth_cmd, write_cmd, block_no = pkt.data[1], pkt.data[8], pkt.data[9]
    data = pkt.data[10:10 + MFBLOCK]
    card_ = _classic(dev)
    keytype = 0 if (auth_cmd & 0xFF) == MIFARE_AUTH_KEYA else 1
    if card_ is not None and card_.key_matches(block_no, keytype, key) and block_no < card_.blocks:
        if block_no != card_.trailer_of(block_no) or True:  # trailer rewrite allowed, like the firmware
            card_.write_block(block_no, data)
        dev.reply("CMD_HF_MIFARE_WRITEBL_EX")
    else:
        dev.reply("CMD_HF_MIFARE_WRITEBL_EX", status="PM3_EUNDEF")


@on("CMD_HF_MIFARE_DUMP")
def dump(dev, pkt):
    """mf_dump_t: sectorcnt, retries, keya[40*6], keyb[40*6]. Replies mf_dump_resp_t
    (startidx u32, blocks u16, sector_status[40], block_status[256]); the card data
    itself follows the OLD CMD_DOWNLOAD_BIGBUF path the client reads right after."""
    sectorcnt, retries = pkt.data[0], pkt.data[1]
    keya = pkt.data[2:2 + 40 * 6]
    keyb = pkt.data[2 + 40 * 6:2 + 80 * 6]
    card_ = _classic(dev)
    block_status = bytearray(256)
    sector_status = bytearray(40)
    if card_ is None:
        dev.reply("CMD_HF_MIFARE_DUMP", struct.pack("<IH", 0, 0) + bytes(sector_status) + bytes(block_status),
                  status="PM3_ECARDEXCHANGE")
        return
    nblocks = 0
    for sector in range(min(sectorcnt, 40)):
        first = _first_block(sector)
        count = _blocks_in_sector(sector)
        key_a = keya[sector * 6:sector * 6 + 6]
        key_b = keyb[sector * 6:sector * 6 + 6]
        keytype = 0 if card_.key_matches(first, 0, key_a) else (1 if card_.key_matches(first, 1, key_b) else None)
        if keytype is None:
            sector_status[sector] = 0x02  # MFDUMP_SECTOR_KEYA_FAILED
            nblocks += count
            continue
        for b in range(count):
            block = first + b
            dev.bigbuf[block * MFBLOCK:(block + 1) * MFBLOCK] = card_.read_block(block)
            block_status[block] = 0x01 | (0x02 if keytype else 0)  # MFDUMP_BLOCK_OK [| KEYB]
        nblocks += count
    dev.reply("CMD_HF_MIFARE_DUMP", struct.pack("<IH", 0, nblocks) + bytes(sector_status) + bytes(block_status))


@on("CMD_DOWNLOAD_EML_BIGBUF")
def download_eml(dev, pkt):
    # CMD_DOWNLOAD_BIGBUF itself is handled once, generically, in base.py
    dev.download(pkt, pkt.cmd, "CMD_DOWNLOADED_EML_BIGBUF", dev.eml)


# -- emulator memory (eload / esave / sim) ------------------------------------

@on("CMD_HF_MIFARE_EML_MEMCLR")
def eml_memclr(dev, pkt):
    dev.eml = bytearray(len(dev.eml))
    dev.reply(pkt.cmd)


@on("CMD_HF_MIFARE_EML_MEMSET")
def eml_memset(dev, pkt):
    blockno, blockcnt, blockwidth, flags = struct.unpack_from("<HBBB", pkt.data)
    width = blockwidth or MFBLOCK
    body = pkt.data[5:5 + blockcnt * width]
    if flags & 0x01:  # MFEMUL_MEMSET_CLEAR
        dev.eml = bytearray(len(dev.eml))
    off = blockno * width
    dev.eml[off:off + len(body)] = body
    dev.reply(pkt.cmd)


@on("CMD_HF_MIFARE_EML_MEMGET")
def eml_memget(dev, pkt):
    blockno, blockcnt, blockwidth = struct.unpack_from("<HBB", pkt.data)
    width = blockwidth or MFBLOCK
    off = blockno * width
    dev.reply(pkt.cmd, bytes(dev.eml[off:off + blockcnt * width]))


@on("CMD_HF_MIFARE_EML_LOAD")
def eml_load(dev, pkt):
    """mfc_eload_t: sectorcnt, keytype, key[6]. Loads the selected card straight
    into emulator memory (the real firmware reads it off the card with the
    given key; here the simulator already holds both)."""
    sectorcnt, keytype = pkt.data[0], pkt.data[1]
    card_ = _classic(dev)
    loaded = bytearray(32)
    denied = bytearray(32)
    if card_ is None:
        dev.reply(pkt.cmd, bytes(loaded) + bytes(denied), status="PM3_ECARDEXCHANGE")
        return
    for sector in range(min(sectorcnt, 40)):
        first = _first_block(sector)
        for b in range(_blocks_in_sector(sector)):
            block = first + b
            off = block * MFBLOCK
            dev.eml[off:off + MFBLOCK] = card_.read_block(block)
            loaded[block // 8] |= 1 << (block % 8)
    dev.reply(pkt.cmd, bytes(loaded) + bytes(denied))


@on("CMD_HF_MIFARE_SIMULATE")
def simulate(dev, pkt):
    """mf_sim_t: flags(u16), exitAfter(u8), uid[10], atqa(u16), sak(u8).
    Without `-i` (the app's own usage: `hf mf sim --1k -u <uid>`), CmdHF14AMfSim
    sends this and returns to the prompt right away without waiting for any
    reply at all -- the simulation keeps running device-side until the next
    command, the physical button, or `hw reset`. One reply is still sent so a
    caller that *does* wait (the `-i` path) does not hang; it is not awaited
    by the app's own commands and must not block here."""
    dev.reply(pkt.cmd, status=SUCCESS)


# -- Gen1A / Gen1B magic backdoor ---------------------------------------------

@on("CMD_HF_MIFARE_CIDENT")
def cident(dev, pkt):
    card_ = _classic(dev)
    flag = 0x0001 if (card_ is not None and card_.gen1a) else 0x0000  # MAGIC_FLAG_GEN_1A
    dev.reply(pkt.cmd, struct.pack("<H", flag))


@on("CMD_HF_MIFARE_CSETBL")
def csetbl(dev, pkt):
    params, blockno = pkt.data[0], pkt.data[1]
    data = pkt.data[2:2 + MFBLOCK]
    card_ = _classic(dev)
    if card_ is None or not card_.gen1a or blockno >= card_.blocks:
        dev.reply(pkt.cmd, status="PM3_EUNDEF", reason=5)
        return
    card_.write_block(blockno, data)
    if blockno == 0:
        card_.uid = bytes(data[0:4])
        card_.sak = data[5]
        card_.atqa = bytes([data[6], data[7]])  # inverse of _init_block0's mem[6:8] packing
    dev.reply(pkt.cmd, card_.uid[0:4])


@on("CMD_HF_MIFARE_CGETBL")
def cgetbl(dev, pkt):
    params, blockno = pkt.data[0], pkt.data[1]
    card_ = _classic(dev)
    if card_ is None or not card_.gen1a or blockno >= card_.blocks:
        dev.reply(pkt.cmd, status="PM3_EUNDEF")
        return
    dev.reply(pkt.cmd, card_.read_block(blockno))


# -- PRNG / static nonce fingerprinting ---------------------------------------

@on("CMD_HF_MIFARE_STATIC_NONCE")
def static_nonce(dev, pkt):
    card_ = _classic(dev)
    NONCE_FAIL, NONCE_NORMAL, NONCE_STATIC = 0, 2, 3
    if card_ is None:
        dev.reply(pkt.cmd, bytes([NONCE_FAIL]), status="PM3_ESOFT")
        return
    value = NONCE_STATIC if card_.static_nonce else NONCE_NORMAL
    dev.reply(pkt.cmd, bytes([value]))


@on("CMD_HF_MIFARE_NACK_DETECT")
def nack_detect(dev, pkt):
    # ok=0 ("no bug"), 0 NACKs out of 0 auths: a stable, well-behaved answer.
    dev.reply(pkt.cmd, bytes([0, 0]) + struct.pack("<H", 0))

