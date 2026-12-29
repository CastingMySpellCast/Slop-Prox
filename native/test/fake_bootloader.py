#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""A simulated Proxmark3 the flasher can flash: OS plus bootloader.

    python3 native/test/fake_bootloader.py --socket pm3-flash   # client: -p socket:pm3-flash
    python3 native/test/fake_bootloader.py --tcp 18890          # one "USB cable" over TCP

The bootloader half follows bootrom/bootrom.c handler by handler, the OS half
answers what `--flash`, `--dumpmem` and the PM5 upgrades after a flash use.
A reset behaves like USB: the connection and the listener go away, and come
back as the other mode.

Events are printed to stdout, one JSON object per line. Faults are injected with
the options below, see Profile.
"""

import argparse
import base64
import json
import socket
import struct
import sys
import threading
import time
import zlib

NG_COMMAND = 0x61334D50     # PM3a
NG_RESPONSE = 0x62334D50    # PM3b
POSTAMBLE = 0x3362
OLD_FRAME = 8 + 3 * 8 + 512

CMD_DEVICE_INFO = 0x0000
CMD_FINISH_WRITE = 0x0003
CMD_HARDWARE_RESET = 0x0004
CMD_START_FLASH = 0x0005
CMD_CHIP_INFO = 0x0006
CMD_BL_VERSION = 0x0007
CMD_CHIP_TYPE = 0x0008
CMD_FLASH_CRC = 0x0009
CMD_NACK = 0x00FE
CMD_ACK = 0x00FF
CMD_DEBUG_PRINT_STRING = 0x0100
CMD_VERSION = 0x0107
CMD_PING = 0x0109
CMD_READ_MEM_DOWNLOAD = 0x010A
CMD_READ_MEM_DOWNLOADED = 0x010B
CMD_CAPABILITIES = 0x0112
CMD_QUIT_SESSION = 0x0113
CMD_PM5_BWM_ESP_OTA = 0x017E
CMD_FPGA_CONFIG_START = 0x0501
CMD_FPGA_CONFIG_WRITE = 0x0502
CMD_FPGA_CONFIG_FINISH = 0x0503

FLAG_BOOTROM_PRESENT = 1 << 0
FLAG_OSIMAGE_PRESENT = 1 << 1
FLAG_MODE_BOOTROM = 1 << 2
FLAG_MODE_OS = 1 << 3
FLAG_START_FLASH = 1 << 4
FLAG_CHIP_INFO = 1 << 5
FLAG_VERSION = 1 << 6
FLAG_READ_MEM = 1 << 7
FLAG_CHIP_TYPE = 1 << 8
FLAG_BWM_STREAM = 1 << 9
FLAG_WRITE_PIPELINE = 1 << 11
FLAG_DUAL_PLANE = 1 << 12
FLAG_FLASH_CRC = 1 << 13
FLAG_BWM_PIPELINE = 1 << 14

START_FLASH_MAGIC = 0x54494F44
START_FLASH_DUAL_PLANE = 0x4C415544
MAGIC_PM3V = 0x56334D50
MAGIC_PM5V = 0x56354D50

PM3_SUCCESS = 0
PM3_EINVARG = -2
PM3_EOVFLOW = -9
PM3_EOUTOFBOUND = -17


def bl_version(major, minor=0, patch=0):
    return (major << 22) | (minor << 12) | patch


class Profile:
    """What this reader is, and what goes wrong with it."""

    def __init__(self, **options):
        self.chip = "at91"          # at91 (Proxmark3) or at32 (Proxmark5)
        self.flash_kb = None        # 512, or 4032 for at32
        self.start_mode = "os"      # os or boot
        self.blank_os = False       # no OS image: the bootloader stays
        self.old_bootloader = False  # no CMD_BL_VERSION / CHIP_TYPE / CRC: prompts "Press ENTER"
        self.can_verify = True      # CMD_FLASH_CRC or CMD_READ_MEM_DOWNLOAD
        self.icopyx = False         # a bootloader built for the iCopy-X
        self.bl_version = bl_version(1)
        self.pipeline = True        # DEVICE_INFO_FLAG_UNDERSTANDS_WRITE_PIPELINE
        self.bwm_bootrom = False    # bootloader can flash over a wireless link
        self.reboot_ms = 600
        self.to_boot_ms = None      # longer or shorter than reboot_ms into the bootloader
        self.to_os_ms = None        # ... and into the OS
        self.write_ms = 0           # how long programming a page takes
        # faults, all counted in CMD_FINISH_WRITE packets from 1; 0 is off
        self.nack_write = 0         # flash controller error on this packet
        self.reject_write = 0       # PM3_EOUTOFBOUND on this packet
        self.silent_write = 0       # this packet's ACK never comes
        self.drop_write = 0         # the cable is pulled when this packet arrives
        self.drop_down_ms = 1500    # ... and plugged back after this long
        self.corrupt_write = 0      # a byte of this packet lands wrong in flash
        self.late_write_error = 0   # ACKed, then programming fails: told on the next command
        self.nack_start = False     # CMD_START_FLASH is refused
        self.mute = None            # this bootloader command never gets an answer
        # Proxmark5 extras
        self.bwm = False            # firmware built with BWM
        self.bwm_version = "v0.0.1"
        self.fpga_usercode = 0x11111111
        self.bwm_new_version = None  # what the module reports after an OTA and reset
        self.fpga_fail = False
        for key, value in options.items():
            if not hasattr(self, key):
                raise ValueError(f"unknown profile option {key}")
            setattr(self, key, value)
        if self.flash_kb is None:
            self.flash_kb = 4032 if self.chip == "at32" else 512


class Dropped(Exception):
    """The link to the host went away, by a reset or a pulled cable."""


class Reader:
    def __init__(self, profile, address, emit=None):
        """address: ("tcp", port) or ("socket", abstract name)."""
        self.profile = profile
        self.address = address
        self.events = []
        self._emit = emit
        at32 = profile.chip == "at32"
        self.flash_start = 0x08000000 if at32 else 0x00100000
        self.boot_size = 0x4000 if at32 else 0x2000
        self.flash = bytearray(b"\xff") * (profile.flash_kb * 1024)
        # something to lose: a bootloader, and an OS unless blank
        self.flash[:self.boot_size] = bytes([0xB0]) * self.boot_size
        if not profile.blank_os:
            self.flash[self.boot_size:self.boot_size + 4096] = bytes([0x05]) * 4096
        # FlashCodeGetEWMinUnit: a 256 byte page, or an AT32 sector
        self.unit = (0x1000 if profile.flash_kb > 1024 else 0x800) if at32 else 256
        self.mode = profile.start_mode
        self.padded = 0             # writes that came with USB padding, as when pipelined
        self.writes = 0             # CMD_FINISH_WRITE packets, all sessions
        self.pages = []             # (address, unlocked) of every page programmed
        self.bwm_version = profile.bwm_version
        self.fpga_usercode = profile.fpga_usercode
        self.ota = bytearray()
        self.ota_pending = False
        self.fpga_data = bytearray()
        self.fpga_length = None
        self.hung = False
        self._faulted = set()
        self._enter_bootloader = False
        self._closed = False
        self._server = None
        self._conn = None
        self._listening = threading.Event()
        self._thread = threading.Thread(target=self._serve, daemon=True)
        self._reset_bootrom()

    # ------------------------------------------------------------------ service

    def start(self):
        self._thread.start()
        if not self._listening.wait(5):
            raise RuntimeError("the fake reader did not start")
        return self

    def close(self):
        self._closed = True
        for sock in (self._conn, self._server):
            if sock is not None:
                try:
                    sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                sock.close()
        self._thread.join(5)

    def event(self, kind, **data):
        record = dict(event=kind, t=round(time.monotonic(), 4), mode=self.mode, **data)
        self.events.append(record)
        if self._emit:
            self._emit(record)

    def named(self, kind):
        return [e for e in self.events if e["event"] == kind]

    def _listen(self):
        if self.address[0] == "tcp":
            server = socket.socket()
            server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            server.bind(("127.0.0.1", self.address[1]))
        else:
            server = socket.socket(socket.AF_UNIX)
            server.bind("\0" + self.address[1])
        server.listen(4)
        server.settimeout(0.1)
        return server

    def _serve(self):
        down_ms = 0
        while not self._closed:
            if down_ms:
                time.sleep(down_ms / 1000)
            down_ms = 0
            self._server = self._listen()
            self._listening.set()
            self.event("present")
            while not self._closed and not down_ms:
                try:
                    conn, _ = self._server.accept()
                except socket.timeout:
                    continue
                except OSError:
                    break
                self._conn = conn
                conn.settimeout(None)
                self.event("open")
                try:
                    self._session(conn)
                except Dropped as drop:
                    down_ms = drop.args[0]
                except (ConnectionError, OSError):
                    pass
                self.event("close", partial=len(self.unit_buffer))
                conn.close()
                self._conn = None
            self._server.close()

    def _session(self, conn):
        buffer = bytearray()
        self._padding = 0
        while True:
            conn.settimeout(0.1 if buffer else None)
            try:
                chunk = conn.recv(65536)
            except socket.timeout:
                # the bootloader drops a command that never completes
                self.event("partial_dropped", length=len(buffer), head=bytes(buffer[:8]).hex())
                buffer.clear()
                continue
            if not chunk:
                return
            buffer += chunk
            while buffer:
                # a pipelined write is padded to 576 bytes, and the bootloader
                # drops what follows a command in the same USB packet
                if self._padding:
                    if len(buffer) < self._padding:
                        break
                    if buffer[:self._padding] == bytes(self._padding):
                        del buffer[:self._padding]
                        self.padded += 1
                    self._padding = 0
                    continue
                frame = self._take_frame(buffer)
                if frame is None:
                    break
                if self.hung:
                    continue
                self._handle(conn, frame)

    def _take_frame(self, buffer):
        if len(buffer) < 8:
            return None
        magic = struct.unpack_from("<I", buffer)[0]
        if self.mode == "os" and magic == NG_COMMAND:
            length = struct.unpack_from("<H", buffer, 4)[0] & 0x7FFF
            total = 8 + length + 2
            if len(buffer) < total:
                return None
            cmd = struct.unpack_from("<H", buffer, 6)[0]
            data = bytes(buffer[8:8 + length])
            del buffer[:total]
            return ("ng", cmd, data)
        if len(buffer) < OLD_FRAME:
            return None
        cmd, a0, a1, a2 = struct.unpack_from("<QQQQ", buffer)
        data = bytes(buffer[32:OLD_FRAME])
        del buffer[:OLD_FRAME]
        if self.mode == "boot" and cmd == CMD_FINISH_WRITE and self.profile.pipeline:
            self._padding = 576 - OLD_FRAME
        return ("old", cmd, data, (a0, a1, a2))

    def _send_old(self, conn, cmd, arg0=0, arg1=0, arg2=0, data=b""):
        frame = struct.pack("<QQQQ", cmd, arg0 & 0xFFFFFFFF, arg1 & 0xFFFFFFFFFFFFFFFF, arg2)
        conn.sendall(frame + data[:512].ljust(512, b"\0"))

    def _send_ng(self, conn, cmd, data=b"", status=PM3_SUCCESS):
        header = struct.pack("<IHbbH", NG_RESPONSE, len(data) | 0x8000, status, 0, cmd)
        conn.sendall(header + data + struct.pack("<H", POSTAMBLE))

    def _handle(self, conn, frame):
        if self.mode == "boot":
            if frame[0] == "old":
                self._bootrom(conn, frame[1], frame[2], frame[3])
        elif frame[0] == "old":
            self._os_old(conn, frame[1], frame[3])
        else:
            self._os_ng(conn, frame[1], frame[2])

    # ------------------------------------------------------------------ resets

    def _reset_bootrom(self):
        self.start_addr = self.end_addr = 0
        self.unlocked = False
        self.unit_buffer = bytearray()
        self.write_error = 0

    def _os_present(self):
        return any(b != 0xFF for b in self.flash[self.boot_size:self.boot_size + 8])

    def _reboot(self, to_bootloader):
        self.mode = "boot" if to_bootloader or not self._os_present() else "os"
        self._reset_bootrom()
        self.hung = False
        if self.mode == "os" and self.ota_pending:
            self.ota_pending = False
            self.bwm_version = self.profile.bwm_new_version or self.bwm_version
        self.event("reboot", into=self.mode)
        away = self.profile.to_boot_ms if self.mode == "boot" else self.profile.to_os_ms
        raise Dropped(self.profile.reboot_ms if away is None else away)

    # ------------------------------------------------------------------ OS

    def _os_old(self, conn, cmd, args):
        if cmd == CMD_DEVICE_INFO:
            flags = FLAG_OSIMAGE_PRESENT | FLAG_MODE_OS
            if not self.profile.old_bootloader:
                flags |= FLAG_BOOTROM_PRESENT
            self._send_old(conn, CMD_DEVICE_INFO, flags)
        elif cmd == CMD_START_FLASH:
            self.event("os_start_flash")
            self._reboot(to_bootloader=True)
        elif cmd == CMD_HARDWARE_RESET:
            # an old style handover: the button is held through the reset
            self._reboot(to_bootloader=self.profile.old_bootloader)
        elif cmd == CMD_READ_MEM_DOWNLOAD:
            self._read_mem(conn, args[0] & 0xFFFFFFFF, args[1] & 0xFFFFFFFF, args[2])
        else:
            self.event("os_unknown", cmd=cmd)

    def _os_ng(self, conn, cmd, data):
        if cmd == CMD_PING:
            self._send_ng(conn, cmd, data)
        elif cmd == CMD_CAPABILITIES:
            self._send_ng(conn, cmd, self._capabilities())
        elif cmd == CMD_VERSION:
            text = "\n [ ARM ]\n  OS: Iceman/fake\n\n [ FPGA ]\n  Usercode... 0x%08X\n" % self.fpga_usercode
            raw = text.encode() + b"\0"
            self._send_ng(conn, cmd, struct.pack("<III", 0x270B0A40, 327680, len(raw)) + raw)
        elif cmd == CMD_QUIT_SESSION:
            pass
        elif cmd == CMD_HARDWARE_RESET:
            self._reboot(to_bootloader=False)
        elif cmd == CMD_FPGA_CONFIG_START:
            sram, self.fpga_length = struct.unpack("<BI", data)
            self.fpga_data = bytearray()
            self.event("fpga_start", sram=sram, length=self.fpga_length)
            self._send_ng(conn, cmd, status=PM3_EINVARG if self.profile.fpga_fail else PM3_SUCCESS)
        elif cmd == CMD_FPGA_CONFIG_WRITE:
            self.fpga_data += data
            self._send_ng(conn, cmd)
        elif cmd == CMD_FPGA_CONFIG_FINISH:
            complete = len(self.fpga_data) == self.fpga_length
            if complete:
                tail = bytes(self.fpga_data[-64:])
                at = tail.rfind(b"\x0a\x00\x00\x00")
                if at >= 0:
                    self.fpga_usercode = int.from_bytes(tail[at + 4:at + 8], "big")
            self.event("fpga_finish", complete=complete, crc=zlib.crc32(self.fpga_data))
            self._send_ng(conn, cmd, status=PM3_SUCCESS if complete else PM3_EINVARG)
        elif cmd == CMD_PM5_BWM_ESP_OTA:
            self._ota(conn, data)
        else:
            self.event("os_unknown", cmd=cmd)

    def _ota(self, conn, data):
        action = data[0]
        if action == 4:  # version
            self._send_ng(conn, CMD_PM5_BWM_ESP_OTA, self.bwm_version.encode())
            return
        if action == 0:  # begin
            self.ota_length = struct.unpack("<I", data[1:5])[0]
            self.ota = bytearray()
            self.event("ota_begin", length=self.ota_length)
        elif action == 1:
            self.ota += data[1:]
        elif action == 2:  # end
            self.ota_pending = len(self.ota) == self.ota_length
            self.event("ota_end", complete=self.ota_pending, crc=zlib.crc32(self.ota))
        elif action == 3:
            self.ota = bytearray()
        self._send_ng(conn, CMD_PM5_BWM_ESP_OTA)

    def _capabilities(self):
        # packed struct capabilities_t of include/pm3_cmd.h
        pm5 = self.profile.chip == "at32"
        names = ["via_fpc", "via_usb", "flash", "smartcard", "fpc_usart", "fpc_dev", "fpc_host", "lf",
                 "hitag", "em4x50", "em4x70", "zx8211", "hfsniff", "hfplot", "14a", "14b", "15693",
                 "felica", "legic", "iclass", "seos", "nfcbarcode", "lcd", "hw_flash", "hw_smartcard",
                 "is_rdv4", "fpga_flash", "i2c_eeprom", "is_pm5", "pm5_std_ant"]
        on = {"via_usb", "lf", "14a"} | ({"fpga_flash", "is_pm5", "flash", "hw_flash"} if pm5 else set())
        bits = sum(1 << i for i, name in enumerate(names) if name in on)
        flags = (1 << 1) if self.profile.bwm else 0     # em_allocated, compiled_with_bwm
        return struct.pack("<BIIIHHB12s", 14, 115200, 40000, bits, 624, 4096, flags, b"")

    # ------------------------------------------------------------------ bootloader

    def _flags(self):
        flags = FLAG_BOOTROM_PRESENT | FLAG_MODE_BOOTROM | FLAG_START_FLASH | FLAG_CHIP_INFO
        if self._os_present():
            flags |= FLAG_OSIMAGE_PRESENT
        if self.profile.can_verify:
            flags |= FLAG_READ_MEM
        if self.profile.old_bootloader:
            return flags
        flags |= FLAG_VERSION | FLAG_CHIP_TYPE
        if self.profile.can_verify:
            flags |= FLAG_FLASH_CRC
        if self.profile.pipeline:
            flags |= FLAG_WRITE_PIPELINE
            if self.profile.chip == "at91":
                flags |= FLAG_DUAL_PLANE
        if self.profile.bwm_bootrom:
            flags |= FLAG_BWM_STREAM | FLAG_BWM_PIPELINE
        return flags

    def _bootrom(self, conn, cmd, data, args):
        a0, a1, a2 = (a & 0xFFFFFFFF for a in args)
        if cmd == self.profile.mute:
            self.event("muted", cmd=cmd)
        elif cmd == CMD_DEVICE_INFO:
            self._send_old(conn, cmd, self._flags(), 1, 921600 if self.profile.bwm_bootrom else 2)
        elif cmd == CMD_CHIP_INFO:
            # AT91SAM7S512 / 256, or an AT32F435RMT7
            chip = 0x70084546 if self.profile.chip == "at32" else (0x270B0A40 if self.profile.flash_kb > 256 else 0x270B0940)
            self._send_old(conn, cmd, chip)
        elif cmd == CMD_CHIP_TYPE and not self.profile.old_bootloader:
            self._send_old(conn, cmd, 1 if self.profile.chip == "at32" else 0)
        elif cmd == CMD_BL_VERSION and not self.profile.old_bootloader:
            self._send_old(conn, cmd, self.profile.bl_version)
        elif cmd == CMD_START_FLASH:
            self._start_flash(conn, a0, a1, a2)
        elif cmd == CMD_FINISH_WRITE:
            self._finish_write(conn, a0, a1, a2, data)
        elif cmd == CMD_HARDWARE_RESET:
            self.event("reset")
            self._reboot(to_bootloader=False)
        elif cmd == CMD_READ_MEM_DOWNLOAD:
            self._read_mem(conn, a0, a1, a2)
        elif cmd == CMD_FLASH_CRC and not self.profile.old_bootloader:
            offset = a0 - self.flash_start
            if offset < 0 or offset + a1 > len(self.flash):
                self._send_old(conn, CMD_NACK, 0, PM3_EOUTOFBOUND)
                return
            crc = zlib.crc32(self.flash[offset:offset + a1]) ^ 0xFFFFFFFF
            self.event("crc", address=a0, length=a1)
            self._send_old(conn, cmd, crc, a1)
        else:
            # Fatal(): the bootloader hangs until the power is cycled
            self.hung = True
            self.event("bootloader_hung", cmd=cmd)

    def _start_flash(self, conn, start, end, magic):
        if self.write_error:
            self._send_old(conn, CMD_NACK, self.write_error)
            self.write_error = 0
            return
        self.unlocked = magic == START_FLASH_MAGIC
        self.unit_buffer = bytearray()
        flash_end = self.flash_start + len(self.flash)
        boot_end = self.flash_start + self.boot_size
        inside = start >= self.flash_start and end <= flash_end
        allowed = self.unlocked or start >= boot_end or end < self.flash_start
        ok = inside and allowed and not self.profile.nack_start
        self.event("start_flash", start=start, end=end, unlocked=self.unlocked, ok=ok,
                   dual=magic == START_FLASH_DUAL_PLANE)
        if ok:
            self.start_addr, self.end_addr = start, end
            self._send_old(conn, CMD_ACK, start)
        else:
            self.start_addr = self.end_addr = 0
            self._send_old(conn, CMD_NACK)

    def _once(self, name):
        if name in self._faulted:
            return False
        self._faulted.add(name)
        return True

    def _finish_write(self, conn, address, magic, offset_arg, data):
        p = self.profile
        self.writes += 1
        n = self.writes
        if p.drop_write == n:
            self.event("cable_pulled", write=n, address=address)
            self._reset_bootrom()
            # a bus powered reader restarts: into the OS only if it has one
            self.mode = "os" if self._os_present() else "boot"
            raise Dropped(p.drop_down_ms)
        if self.write_error:
            self.unit_buffer = bytearray()
            self._send_old(conn, CMD_NACK, self.write_error)
            self.write_error = 0
            return
        # bootrom.c built for ICOPYX: without its client's two constants it leaves the
        # switch with ack still set, so the packet is acknowledged and not written
        if p.icopyx and (magic, offset_arg) != (0xFF, 0x1FD):
            self.event("write_ignored", write=n, address=address)
            self._send_old(conn, CMD_ACK, address)
            return
        device_magic = MAGIC_PM5V if p.chip == "at32" else MAGIC_PM3V
        if magic in (MAGIC_PM3V, MAGIC_PM5V) and magic != device_magic:
            self._send_old(conn, CMD_NACK, 0, PM3_EINVARG)
            return
        if p.reject_write == n:
            self.unit_buffer = bytearray()
            self._send_old(conn, CMD_NACK, 0, PM3_EOUTOFBOUND)
            return
        if p.nack_write == n:
            self.unit_buffer = bytearray()
            self.event("write_error", write=n, address=address)
            # AT91 MC_FSR: lock error, lock bits above
            self._send_old(conn, CMD_NACK, 0x00010004 if p.chip == "at91" else 1)
            return
        placed = p.bwm_bootrom and p.chip == "at32"
        if not placed and len(self.unit_buffer) + len(data) > 4096:
            self.unit_buffer = bytearray()
            self._send_old(conn, CMD_NACK, 0, PM3_EOVFLOW)
            return
        chunk = bytearray(data)
        if p.corrupt_write == n:
            chunk[7] ^= 0x40
        if placed:
            # a BWM bootrom puts the packet at its offset and programs the unit once all of it is in
            if offset_arg % len(chunk) or offset_arg + len(chunk) > self.unit:
                self._send_old(conn, CMD_NACK, 0, PM3_EINVARG)
                return
            if not self.unit_buffer or self.unit_address != address:
                self.unit_buffer, self.unit_address = bytearray(self.unit), address
                self.unit_have = set()
            self.unit_buffer[offset_arg:offset_arg + len(chunk)] = chunk
            self.unit_have.add(offset_arg)
            units = len(self.unit_have) * len(chunk) // self.unit
        else:
            # other bootroms append and ignore the offset, a wrong one is a client bug all the same
            # (0xFF, 0x1FD) are the iCopy-X client's constants in the same two arguments
            if (magic, offset_arg) != (0xFF, 0x1FD) and offset_arg != len(self.unit_buffer):
                self.event("wrong_offset", write=n, offset=offset_arg, expected=len(self.unit_buffer))
            self.unit_buffer += chunk
            units = len(self.unit_buffer) // self.unit
        for i in range(units):
            where = address + i * self.unit
            if where + self.unit - 1 >= self.end_addr or where < self.start_addr:
                self.unit_buffer = bytearray()
                self.event("write_refused", write=n, address=where)
                self._send_old(conn, CMD_NACK, 0, PM3_EOUTOFBOUND)
                return
            offset = where - self.flash_start
            if p.write_ms:
                time.sleep(p.write_ms / 1000)
            self.flash[offset:offset + self.unit] = self.unit_buffer[i * self.unit:(i + 1) * self.unit]
            self.pages.append((where, self.unlocked))
        del self.unit_buffer[:units * self.unit]
        self.event("write", write=n, address=address)
        if p.late_write_error == n:
            self.write_error = 0x00010004 if p.chip == "at91" else 1
        if p.silent_write == n:
            return
        self._send_old(conn, CMD_ACK, address)

    def _read_mem(self, conn, offset, count, flags):
        if flags & 1:  # raw address
            base = offset - self.flash_start
            source = bytes(self.flash[base:base + count]) if 0 <= base < len(self.flash) else bytes(count)
        else:
            if offset > len(self.flash):
                self._send_old(conn, CMD_NACK)
                return
            count = min(count, len(self.flash) - offset)
            source = bytes(self.flash[offset:offset + count])
        self.event("read_mem", offset=offset, length=count, raw=bool(flags & 1))
        for pos in range(0, count, 512):
            piece = source[pos:pos + 512]
            self._send_old(conn, CMD_READ_MEM_DOWNLOADED, pos, len(piece), data=piece)
        self._send_old(conn, CMD_ACK, 1)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--socket", help="abstract namespace unix socket name")
    group.add_argument("--tcp", type=int, help="TCP port on 127.0.0.1")
    parser.add_argument("--profile", default="{}", help="JSON object of Profile options")
    args = parser.parse_args()
    lock = threading.Lock()

    def emit(record):
        with lock:
            print(json.dumps(record), flush=True)

    reader = Reader(Profile(**json.loads(args.profile)),
                    ("tcp", args.tcp) if args.tcp else ("socket", args.socket), emit)
    reader.start()
    # commands on stdin: "dump" prints the flash
    for line in sys.stdin:
        if line.strip() == "dump":
            emit({"event": "flash", "data": base64.b64encode(zlib.compress(bytes(reader.flash))).decode()})
    reader.close()


if __name__ == "__main__":
    main()
