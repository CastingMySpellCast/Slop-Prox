# SPDX-License-Identifier: GPL-3.0-or-later
"""LF side of the simulated reader: sampling, tags, T5577, clone, sim and tune.

Every LF tag is a set of 32 bit T55x7 blocks plus a block 0 configuration,
rendered as the envelope samples the client demodulates itself.  Read only tags
(EM4100, a factory HID or Indala card) use the same rendering and ignore writes.
The block values of the factory cards are what the pinned client writes for the
same credential with its own `clone` commands.

A simulation or watch ends on CMD_BREAK_LOOP, or when the simulated button is
pressed PM3SIM_BUTTON seconds (default 60) after it started.
"""
import math
import os
import random
import struct

from .core import BIGBUF_SIZE, Card, card, on
from .base import debug_print

# T55x7 block 0
BITRATES = [8, 16, 32, 40, 50, 64, 100, 128]
NRZ, PSK1, PSK2, PSK3, FSK1, FSK2, FSK1A, FSK2A, MANCHESTER = range(9)
BIPHASE, DIPHASE = 16, 24
PWD_BIT = 0x10
# RF/n of a 0 and a 1 bit
FSK_PERIODS = {FSK1: (5, 8), FSK2: (10, 8), FSK1A: (8, 5), FSK2A: (8, 10)}

HIGH, LOW = 208, 48


def bits_of(blocks):
    return [(block >> (31 - i)) & 1 for block in blocks for i in range(32)]


def modulate(bits, config, count):
    """count samples, one per carrier cycle, of the tag repeating bits."""
    clock = BITRATES[(config >> 18) & 7]
    modulation = (config >> 12) & 0x1F
    out = bytearray()
    index = 0
    previous = bits[-1]
    level = 0           # running level of biphase
    phase = 0           # PSK carrier phase
    fsk_left = 0.0      # carrier cycles carried into the next FSK bit
    fsk_pos = 0
    while len(out) < count:
        bit = bits[index % len(bits)]
        index += 1
        if modulation == MANCHESTER:
            first = HIGH if bit else LOW
            out += bytes([first]) * (clock // 2) + bytes([HIGH + LOW - first]) * (clock - clock // 2)
        elif modulation in (BIPHASE, DIPHASE):
            mid = bit == (1 if modulation == BIPHASE else 0)
            level ^= 1
            out += bytes([HIGH if level else LOW]) * (clock // 2)
            if mid:
                level ^= 1
            out += bytes([HIGH if level else LOW]) * (clock - clock // 2)
        elif modulation in FSK_PERIODS:
            period = FSK_PERIODS[modulation][bit]
            fsk_left += clock
            while fsk_left >= period / 2:
                half = period // 2
                out += bytes([HIGH]) * (period - half) + bytes([LOW]) * half
                fsk_left -= period
                fsk_pos += period
        elif modulation in (PSK1, PSK2, PSK3):
            if modulation == PSK1:
                phase = bit
            elif modulation == PSK2:
                phase ^= bit
            else:
                phase ^= bit & (previous ^ 1)
            carrier = 2 << ((config >> 10) & 3)
            for i in range(clock):
                high = (((len(out)) // (carrier // 2)) % 2 == 0) ^ bool(phase)
                out.append(LOW if high else HIGH)
        else:   # NRZ / direct
            out += bytes([HIGH if bit else LOW]) * clock
        previous = bit
    return out[:count]


def analog(samples, seed=1):
    """Rounds the edges and adds a little noise, like the peak detector does."""
    rng = random.Random(seed)
    value = 128.0
    out = bytearray(len(samples))
    for i, sample in enumerate(samples):
        value += (sample - value) * 0.85
        out[i] = max(0, min(255, round(value) + rng.randint(-2, 2)))
    return out


def noise(count, seed=2):
    rng = random.Random(seed)
    return bytearray(128 + rng.randint(-2, 2) for _ in range(count))


class LfTag(Card):
    """A tag that repeats blocks 1..n.  writable makes it a T5577."""
    band = "lf"
    writable = False

    def __init__(self, config, data):
        self.page0 = [config] + list(data) + [0] * (7 - len(data))
        # page 1: traceability data of a genuine ATA5577
        self.page1 = [config, 0xE0150A48, 0x0A2B1C3D, 0]

    def stream(self):
        config = self.page0[0]
        last = (config >> 5) & 7
        return self.page0[1:last + 1] or [config]

    def signal(self, count, blocks=None):
        # a capture starts wherever the tag happens to be in its stream
        start = 1337
        return analog(modulate(bits_of(blocks or self.stream()), self.page0[0], count + start)[start:])

    # -- T55xx commands -------------------------------------------------------
    def read(self, count, block, page, password):
        """The answer to a block read.  password is None for a read without."""
        if not self.writable:
            return self.signal(count)
        protected = self.page0[0] & PWD_BIT
        if protected and password != self.page0[7]:
            return self.signal(count)     # ignored, the tag keeps its regular stream
        if block > 7:                     # regular read mode, without a block address
            return self.signal(count, self.page1[1:3] if page else None)
        words = self.page1 if page else self.page0
        return self.signal(count, [words[block % len(words)]])

    def write(self, block, value, page, password):
        if not self.writable or page:
            return
        if self.page0[0] & PWD_BIT and password != self.page0[7]:
            return
        self.page0[block & 7] = value


class T5577(LfTag):
    writable = True

    def __init__(self, config=0x000880E0, data=(), password=None):
        super().__init__(config, data)
        if password is not None:
            self.page0[0] |= PWD_BIT
            self.page0[7] = password


@card("t5577")
def blank():
    return T5577()


@card("t5577-password")
def locked():
    # EM410x 0F0368568B in blocks 1 and 2, password 51243648
    return T5577(0x00148040, (0xFF83C033, 0x22A646E4), password=0x51243648)


@card("em410x")
def em410x():
    return LfTag(0x00148040, (0xFF83C033, 0x22A646E4))       # ID 0F0368568B


@card("hid")
def hid():
    return LfTag(0x00107060, (0x1D555955, 0x55695AA9, 0x5559995A))   # H10301, FC 31, CN 337


@card("indala")
def indala():
    return LfTag(0x00081040, (0xA0000000, 0xC2C436C1))


@card("fdxb")
def fdxb():
    return LfTag(0x00098080, (0x0032D6DC, 0x0402079F, 0x80402051, 0xA8040201))   # 999-000000112233


@card("awid")
def awid():
    return LfTag(0x00107060, (0x011DB288, 0x148E2811, 0x11111111))   # 26 bit, FC 50, CN 1337


@card("viking")
def viking():
    return LfTag(0x00088040, (0xF2000000, 0x0013377E))   # ID 00001337


@card("ioprox")
def ioprox():
    return LfTag(0x00147040, (0x00785960, 0x3059CDAF))   # version 1, FC 101, CN 1337


# -- sampling -----------------------------------------------------------------
DEFAULT_CONFIG = {"decimation": 1, "bits_per_sample": 8, "averaging": 1, "divisor": 95,
                  "trigger_threshold": 0, "samples_to_skip": 0}


def config_of(dev):
    return dev.store.setdefault("lf.config", dict(DEFAULT_CONFIG))


def put_samples(dev, samples):
    """Stores samples in BigBuf as the firmware packs them, returns the number of bits."""
    config = config_of(dev)
    step, width = config["decimation"], config["bits_per_sample"]
    samples = samples[::step]
    if width < 8:
        bits = "".join(format(s >> (8 - width), f"0{width}b") for s in samples)
        bits += "0" * (-len(bits) % 8)
        samples = bytes(int(bits[i:i + 8], 2) for i in range(0, len(bits), 8))
    total = len(samples) * 8
    samples = bytes(samples[:BIGBUF_SIZE])
    dev.bigbuf[:] = bytes(BIGBUF_SIZE)
    dev.bigbuf[:len(samples)] = samples
    return min(total, len(samples) * 8)


def antenna_samples(dev, wanted):
    config = config_of(dev)
    step, width = config["decimation"], config["bits_per_sample"]
    room = BIGBUF_SIZE * 8 // width
    count = min(wanted or room, room) * step
    skip = config["samples_to_skip"]
    signal = dev.lf.signal(count + skip)[skip:] if dev.lf else noise(count)
    return put_samples(dev, signal)


@on("CMD_LF_ACQ_RAW_ADC", "CMD_LF_SNIFF_RAW_ADC")
def acquire(dev, pkt):
    word, = pkt.unpack("<I")
    wanted = word & 0x3FFFFFFF
    if word & 0x40000000:           # real time: the samples go out raw, unframed
        config = config_of(dev)
        size = (wanted * config["bits_per_sample"] + 7) // 8
        signal = dev.lf.signal(size) if dev.lf else noise(size)
        dev.conn.sendall(bytes(signal))
        return
    bits = antenna_samples(dev, wanted)
    dev.reply(pkt.cmd, struct.pack("<I", bits))


@on("CMD_LF_SAMPLING_GET_CONFIG")
def get_config(dev, pkt):
    dev.reply(pkt.cmd, struct.pack("<bbbhhib", *config_of(dev).values(), 1))


@on("CMD_LF_SAMPLING_SET_CONFIG")
def set_config(dev, pkt):
    decimation, width, averaging, divisor, threshold, skip, verbose = pkt.unpack("<bbbhhib")
    config = config_of(dev)
    if 0 < decimation < 9:
        config["decimation"] = decimation
    if 0 < width < 9:
        config["bits_per_sample"] = width
    if averaging > -1:
        config["averaging"] = 1 if averaging else 0
    if 18 < divisor < 256:
        config["divisor"] = divisor
    if threshold > -1:
        config["trigger_threshold"] = threshold
    if skip > -1:
        config["samples_to_skip"] = skip
    if verbose:
        print_config(dev)


def print_config(dev):
    c = config_of(dev)
    khz = 12000 / (c["divisor"] + 1)
    for line in ["LF Sampling config",
                 f"  [q] divisor............. {c['divisor']} ( {khz:.2f} kHz )",
                 f"  [b] bits per sample..... {c['bits_per_sample']}",
                 f"  [d] decimation.......... {c['decimation']}",
                 f"  [a] averaging........... {'yes' if c['averaging'] else 'no'}",
                 f"  [t] trigger threshold... {c['trigger_threshold']}",
                 f"  [s] samples to skip..... {c['samples_to_skip']} ", ""]:
        debug_print(dev, line)


@on("CMD_LF_SAMPLING_PRINT_CONFIG")
def show_config(dev, pkt):
    print_config(dev)
    dev.reply(pkt.cmd)


# -- T55xx --------------------------------------------------------------------
@on("CMD_LF_T55XX_READBL")
def t55_read(dev, pkt):
    password, block, page, use_password, _downlink = pkt.unpack("<IBBBB")
    if isinstance(dev.lf, LfTag):
        signal = dev.lf.read(12000, block, page, password if use_password else None)
    else:
        signal = noise(12000)
    dev.bigbuf[:] = bytes(BIGBUF_SIZE)
    dev.bigbuf[:len(signal)] = signal
    dev.reply(pkt.cmd)


@on("CMD_LF_T55XX_WRITEBL")
def t55_write(dev, pkt):
    value, password, block, flags = pkt.unpack("<IIBB")
    if isinstance(dev.lf, LfTag):
        dev.lf.write(block, value, bool(flags & 2), password if flags & 1 else None)
    dev.reply(pkt.cmd)


@on("CMD_LF_T55XX_RESET_READ")
def t55_reset(dev, pkt):
    antenna_samples(dev, 12000)
    dev.reply(pkt.cmd)


@on("CMD_LF_T55XX_SET_CONFIG", "CMD_LF_T55XX_WAKEUP", "CMD_LF_T55XX_DANGERRAW")
def t55_ack(dev, pkt):
    dev.reply(pkt.cmd)


@on("CMD_LF_T55XX_CHK_PWDS")
def t55_chk(dev, pkt):
    """`lf t55xx chk -m`: the dictionary in flash holds the usual cloner passwords."""
    debug_print(dev, "T55XX Check pwds using flashmemory starting")
    found, password = 0, 0
    for candidate in (0x00000000, 0x11223344, 0x51243648, 0x50524F58):
        tag = dev.lf
        if isinstance(tag, LfTag) and tag.writable and tag.page0[0] & PWD_BIT and tag.page0[7] == candidate:
            found, password = 1, candidate
    dev.reply(pkt.cmd, struct.pack("<BI", found, password))


def write_blocks(dev, blocks):
    if isinstance(dev.lf, LfTag):
        for number, value in enumerate(blocks):
            dev.lf.write(number, value, False, None)


@on("CMD_LF_EM410X_CLONE")
def clone_em410x(dev, pkt):
    _q5, _em, clock, high, low = pkt.unpack("<BBBII")
    clock = clock or 64
    number = ((high << 32) | low) & 0xFFFFFFFFFF
    nibbles = [(number >> shift) & 0xF for shift in range(36, -1, -4)]
    word = 0x1FF
    columns = 0
    for nibble in nibbles:
        word = (word << 5) | (nibble << 1) | (bin(nibble).count("1") & 1)
        columns ^= nibble
    word = (word << 5) | (columns << 1)
    rate = {16: 1, 32: 2, 40: 3, 50: 4, 64: 5}.get(clock)
    if rate is None:
        dev.reply(pkt.cmd, status="PM3_EINVARG")
        return
    write_blocks(dev, [(rate << 18) | (MANCHESTER << 12) | (2 << 5), word >> 32, word & 0xFFFFFFFF])
    dev.reply(pkt.cmd)


def manchester16(value):
    out = 0
    for i in range(15, -1, -1):
        out = (out << 2) | (0b10 if (value >> i) & 1 else 0b01)
    return out


@on("CMD_LF_HID_CLONE")
def clone_hid(dev, pkt):
    high2, high, low, long_format = pkt.unpack("<IIIB")
    if long_format:
        data = [0x1D000000 | (manchester16(high2 >> 16) & 0xFFFFFF), manchester16(high2 & 0xFFFF),
                manchester16(high >> 16), manchester16(high & 0xFFFF),
                manchester16(low >> 16), manchester16(low & 0xFFFF)]
    else:
        data = [0x1D000000 | (manchester16(high & 0xFFF) & 0xFFFFFF),
                manchester16(low >> 16), manchester16(low & 0xFFFF)]
    write_blocks(dev, [(4 << 18) | (FSK2A << 12) | (len(data) << 5)] + data)
    dev.reply(pkt.cmd)


@on("CMD_LF_VIKING_CLONE")
def clone_viking(dev, pkt):
    _q5, _em, first, second = struct.unpack_from(">BBII", pkt.data)
    write_blocks(dev, [0x00088040, first, second])
    dev.reply(pkt.cmd)


# -- other chips the LF search probes for -------------------------------------
@on("CMD_LF_EM4X_LOGIN", "CMD_LF_EM4X_READWORD", "CMD_LF_EM4X50_INFO", "CMD_LF_EM4X50_READ",
    "CMD_LF_EM4X50_READER", "CMD_LF_EM4X70_INFO", "CMD_LF_HITAGS_UID", "CMD_LF_HITAGS_READ",
    "CMD_LF_HITAG_READER", "CMD_LF_HITAGU_UID", "CMD_LF_HITAGU_READ", "CMD_LF_HITAGPRO_XCHG")
def no_answer(dev, pkt):
    dev.reply(pkt.cmd, status="PM3_ERFTRANS")


# -- simulation and watching --------------------------------------------------
def until_stopped(dev):
    dev.break_requested(float(os.environ.get("PM3SIM_BUTTON", "60")))


@on("CMD_LF_UPLOAD_SIM_SAMPLES")
def upload(dev, pkt):
    dev.reply(pkt.cmd)


@on("CMD_LF_SIMULATE", "CMD_LF_FSK_SIMULATE", "CMD_LF_ASK_SIMULATE", "CMD_LF_PSK_SIMULATE",
    "CMD_LF_NRZ_SIMULATE", "CMD_LF_HID_SIMULATE")
def simulate(dev, pkt):
    until_stopped(dev)
    dev.reply(pkt.cmd, status="PM3_EOPABORTED")


@on("CMD_LF_EM410X_WATCH", "CMD_LF_HID_WATCH", "CMD_LF_AWID_WATCH", "CMD_LF_IO_WATCH")
def watch(dev, pkt):
    until_stopped(dev)
    dev.reply(pkt.cmd, status="PM3_EOPABORTED")


# -- live antenna tuning ------------------------------------------------------
def tune(dev, pkt, idle, loaded, tag):
    mode = pkt.data[0] if pkt.data else 0
    if mode in (1, 3):
        dev.store["lf.tune"] = 0
        dev.reply(pkt.cmd)
    elif mode == 2:
        step = dev.store.get("lf.tune", 0)
        dev.store["lf.tune"] = step + 1
        volt = (loaded if tag else idle) + round(120 * math.sin(step / 2))
        dev.reply(pkt.cmd, struct.pack("<I", volt))
    else:
        dev.reply(pkt.cmd, status="PM3_EINVARG")


@on("CMD_MEASURE_ANTENNA_TUNING_LF")
def tune_lf(dev, pkt):
    tune(dev, pkt, 34100, 21300, dev.lf)


@on("CMD_MEASURE_ANTENNA_TUNING_HF")
def tune_hf(dev, pkt):
    tune(dev, pkt, 24580, 17900, dev.hf)
