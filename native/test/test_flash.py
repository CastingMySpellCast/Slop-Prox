#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""The patched client flashing a fake reader, started the way the app starts it.

    python3 native/host.py --out app/build/pm3-host
    python3 native/build.py --abis "" --firmware default
    python3 native/test/test_flash.py

PM3_HOST and PM3_FIRMWARE name other build directories.
"""

import itertools
import os
import re
import struct
import subprocess
import tempfile
import threading
import time
import unittest
import uuid
import zlib
from pathlib import Path

from fake_bootloader import CMD_CHIP_INFO, CMD_DEVICE_INFO, CMD_READ_MEM_DOWNLOADED, MAGIC_PM3V, Profile, Reader

ROOT = Path(__file__).resolve().parents[2]
HOST = Path(os.environ.get("PM3_HOST", ROOT / "app/build/pm3-host"))
FIRMWARE = Path(os.environ.get("PM3_FIRMWARE", ROOT / "app/build/pm3/assets/pm3/firmware"))
ANSI = re.compile(r"\x1b\[[0-9;]*[A-Za-z]|\r")
MARKER = re.compile(r"\x1b\]5113;flash;(\d+)\x07")


def image(platform, name):
    return str(FIRMWARE / platform / f"{name}.elf")


def segments(path):
    """(address, bytes) of everything the ELF file puts into flash."""
    elf = Path(path).read_bytes()
    phoff, = struct.unpack_from("<I", elf, 28)
    phentsize, phnum = struct.unpack_from("<HH", elf, 42)
    for i in range(phnum):
        kind, offset, _, paddr, filesz = struct.unpack_from("<IIIII", elf, phoff + i * phentsize)
        if kind == 1 and filesz:
            yield paddr, elf[offset:offset + filesz]


def version_of(path):
    """Offset of the armsrc hash in the ELF file's version information."""
    elf = Path(path).read_bytes()
    found = re.search(rb"V[35]MP\x01\x01", elf) or re.search(rb"PM[35]V\x01\x01", elf)
    return found.start() + 4 + 3 + 50 + 30


class Client:
    def __init__(self, test, args, env, program="proxmark3"):
        home = test.home
        environment = dict(os.environ, HOME=home, PM3_SHARE_DIR=str(HOST / "share"), PM3_USER_DIR=home,
                           PM3_APP_MARKERS="1", TERM="xterm-256color", **env)
        command = [str(HOST / "pm3pty"), "-n", "-c", "100", "--", str(HOST / program),
                   "-p", "socket:" + test.name, *args]
        self.process = subprocess.Popen(command, cwd=home, env=environment, stdin=subprocess.PIPE,
                                        stdout=subprocess.PIPE)
        self.raw = bytearray()
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()

    def _read(self):
        while chunk := self.process.stdout.read1(65536):
            self.raw += chunk

    @property
    def output(self):
        return ANSI.sub("", self.raw.decode(errors="replace"))

    @property
    def progress(self):
        return [int(p) for p in MARKER.findall(self.raw.decode(errors="replace"))]

    def wait_for(self, text, timeout=30):
        deadline = time.monotonic() + timeout
        while text not in self.output:
            if time.monotonic() > deadline or self.process.poll() is not None:
                raise AssertionError(f"no {text!r} in:\n{self.output}")
            time.sleep(0.05)

    def enter(self):
        self.process.stdin.write(b"\n")
        self.process.stdin.flush()

    def wait(self, timeout=120):
        try:
            code = self.process.wait(timeout)
        finally:
            if self.process.poll() is None:
                self.process.kill()
                self.process.wait()
        self.reader.join(5)
        self.process.stdin.close()
        self.process.stdout.close()
        return code


class FlashTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory(prefix="pm3-flash-test-")
        self.addCleanup(self.directory.cleanup)
        self.home = self.directory.name
        self.name = "pm3-flash-" + uuid.uuid4().hex[:12]
        self.reader = None

    def start(self, **profile):
        self.reader = Reader(Profile(**profile), ("socket", self.name)).start()
        self.addCleanup(self.reader.close)
        self.pristine = bytes(self.reader.flash)
        return self.reader

    def run_client(self, *args, env=None, timeout=120, program="proxmark3"):
        client = Client(self, args, env or {}, program)
        code = client.wait(timeout)
        return code, client

    def flash(self, *images, options=(), **kwargs):
        # kwargs: env, timeout, program
        args = ["--flash", *options]
        for path in images:
            args += ["--image", path]
        return self.run_client(*args, **kwargs)

    # -------------------------------------------------------------- assertions

    def assertFlashed(self, path):
        self.assertEqual([], self.reader.named("wrong_offset"))
        for address, data in segments(path):
            offset = address - self.reader.flash_start
            actual = bytes(self.reader.flash[offset:offset + len(data)])
            self.assertEqual(zlib.crc32(data), zlib.crc32(actual),
                             f"{Path(path).name} at 0x{address:08x} did not arrive")

    def assertBootloaderUntouched(self):
        size = self.reader.boot_size
        self.assertEqual(self.pristine[:size], bytes(self.reader.flash[:size]))
        self.assertEqual([], [p for p in self.reader.pages if p[0] < self.reader.flash_start + size])

    def assertNothingWritten(self):
        self.assertEqual(0, self.reader.writes)
        self.assertEqual(self.pristine, bytes(self.reader.flash))

    def assertOk(self, code, client):
        self.assertEqual(0, code, client.output)
        self.assertIn("All done", client.output)
        self.assertEqual([], self.reader.named("bootloader_hung"), client.output)

    def assertStayedInBootloader(self, code, client):
        self.assertNotEqual(0, code, client.output)
        self.assertNotIn("All done", client.output)
        self.assertIn("Staying in the bootloader", client.output)
        self.assertEqual("boot", self.reader.mode)
        self.assertEqual([], self.reader.named("reset"), client.output)


class Proxmark3(FlashTest):
    def test_bootrom_and_fullimage(self):
        self.start()
        code, client = self.flash(image("rdv4", "bootrom"), image("rdv4", "fullimage"),
                                  options=["--unlock-bootloader"])
        self.assertOk(code, client)
        self.assertFlashed(image("rdv4", "bootrom"))
        self.assertFlashed(image("rdv4", "fullimage"))
        self.assertEqual("os", self.reader.mode)
        boot_end = self.reader.flash_start + self.reader.boot_size
        self.assertTrue(all(unlocked for address, unlocked in self.reader.pages if address < boot_end))
        # the bootloader is locked again before the OS is written
        self.assertFalse(any(unlocked for address, unlocked in self.reader.pages if address >= boot_end))
        self.assertEqual(sorted(client.progress), client.progress)
        self.assertEqual((0, 100), (client.progress[0], client.progress[-1]))

    def test_fullimage_leaves_the_bootloader_alone(self):
        self.start()
        code, client = self.flash(image("generic", "fullimage"))
        self.assertOk(code, client)
        self.assertFlashed(image("generic", "fullimage"))
        self.assertBootloaderUntouched()

    def test_one_packet_at_a_time_without_the_pipeline(self):
        self.start(pipeline=False)
        code, client = self.flash(image("easy", "fullimage"))
        self.assertOk(code, client)
        self.assertFlashed(image("easy", "fullimage"))
        self.assertEqual(0, self.reader.padded)

    def test_bootrom_needs_unlock(self):
        self.start()
        code, client = self.flash(image("rdv4", "bootrom"))
        self.assertNotEqual(0, code)
        self.assertIn("bootloader writes are not enabled", client.output)
        self.assertNothingWritten()
        self.assertEqual("os", self.reader.mode, "the reader is left in the bootloader")

    def assertRepairKeptInBootloader(self, platform="rdv4", **fault):
        # the bootrom in flash may be half written: a reset would boot it, and so would the button
        self.start(start_mode="boot", **fault)
        code, client = self.flash(image(platform, "bootrom"), options=["--unlock-bootloader"])
        self.assertNotEqual(0, code, client.output)
        self.assertNothingWritten()
        self.assertEqual([], self.reader.named("reset"), client.output)
        self.assertEqual("boot", self.reader.mode)
        self.assertIn("rerun the flash", client.output)
        self.assertNotIn("Short-press", client.output)
        self.assertNotIn("pressing the pm3 button", client.output)

    def test_lost_reply_before_a_bootrom_write_does_not_reset(self):
        self.assertRepairKeptInBootloader(mute=CMD_CHIP_INFO)
        self.assertTrue(self.reader.named("muted"))

    def test_lost_first_reply_before_a_bootrom_write_does_not_reset(self):
        self.assertRepairKeptInBootloader(mute=CMD_DEVICE_INFO)

    def test_refused_start_before_a_bootrom_write_does_not_reset(self):
        self.assertRepairKeptInBootloader(nack_start=True)

    def test_wrong_bootrom_image_does_not_reset(self):
        self.assertRepairKeptInBootloader(platform="pm5")

    def test_unlocked_bootrom(self):
        self.start()
        code, client = self.flash(image("rdv4", "bootrom"), options=["--unlock-bootloader"])
        self.assertOk(code, client)
        self.assertFlashed(image("rdv4", "bootrom"))
        size = self.reader.boot_size
        self.assertEqual(self.pristine[size:], bytes(self.reader.flash[size:]))

    def test_reader_already_in_bootloader(self):
        self.start(start_mode="boot", blank_os=True)
        code, client = self.flash(image("rdv4", "fullimage"))
        self.assertOk(code, client)
        self.assertFlashed(image("rdv4", "fullimage"))
        self.assertEqual([], self.reader.named("os_start_flash"))

    def test_other_firmware_needs_force(self):
        path = Path(self.home, "other.elf")
        data = bytearray(Path(image("rdv4", "fullimage")).read_bytes())
        at = version_of(image("rdv4", "fullimage"))
        data[at:at + 9] = b"000000000"
        path.write_bytes(data)
        self.start()
        code, client = self.flash(str(path))
        self.assertNotEqual(0, code)
        self.assertIn("--force", client.output)
        self.assertEqual([], self.reader.named("open"), "the reader was touched")
        code, client = self.flash(str(path), options=["--force"])
        self.assertOk(code, client)
        self.assertFlashed(str(path))

    def test_proxmark5_image_is_refused_even_with_force(self):
        self.start()
        code, client = self.flash(image("pm5", "fullimage"), options=["--force"])
        self.assertNotEqual(0, code)
        self.assertNothingWritten()

    def test_damaged_file_is_refused(self):
        path = Path(self.home, "cut.elf")
        path.write_bytes(Path(image("rdv4", "fullimage")).read_bytes()[:100_000])
        self.start()
        code, client = self.flash(str(path), options=["--force"])
        self.assertNotEqual(0, code)
        self.assertEqual([], self.reader.named("open"))

    def test_outdated_bootloader_waits_for_enter(self):
        self.start(old_bootloader=True, flash_kb=256)
        client = Client(self, ["--flash", "--image", image("generic-256", "fullimage")], {})
        client.wait_for("Press ENTER to continue or CTRL-C to cancel")
        time.sleep(1)
        self.assertEqual([], self.reader.named("start_flash"))
        self.assertNothingWritten()
        client.enter()
        code = client.wait()
        self.assertOk(code, client)
        self.assertFlashed(image("generic-256", "fullimage"))
        # no CRC in this bootloader, so the image is read back
        self.assertTrue(self.reader.named("read_mem"))

    def test_outdated_bootloader_prompt_cancelled(self):
        self.start(old_bootloader=True, flash_kb=256)
        client = Client(self, ["--flash", "--image", image("generic-256", "fullimage")], {})
        client.wait_for("CTRL-C to cancel")
        client.process.terminate()
        self.assertNotEqual(0, client.wait(20))
        time.sleep(0.5)
        self.assertNothingWritten()

    def test_outdated_bootloader_being_replaced_does_not_ask(self):
        self.start(old_bootloader=True, flash_kb=256)
        code, client = self.flash(image("generic-256", "bootrom"), options=["--unlock-bootloader"])
        self.assertOk(code, client)
        self.assertNotIn("Press ENTER", client.output)
        self.assertFlashed(image("generic-256", "bootrom"))

    def rerun(self):
        code, client = self.flash(image("rdv4", "fullimage"))
        self.assertOk(code, client)
        self.assertFlashed(image("rdv4", "fullimage"))
        self.assertEqual("os", self.reader.mode)

    def test_flash_controller_error(self):
        for pipeline in (True, False):
            with self.subTest(pipeline=pipeline):
                self.name += "x"
                self.start(nack_write=40, pipeline=pipeline)
                code, client = self.flash(image("rdv4", "fullimage"))
                self.assertStayedInBootloader(code, client)
                self.assertIn("Lock Error", client.output)
                self.rerun()

    def test_write_refused(self):
        self.start(reject_write=3)
        code, client = self.flash(image("rdv4", "fullimage"))
        self.assertStayedInBootloader(code, client)
        self.assertIn("out of bound", client.output)
        self.rerun()

    def test_write_error_in_the_bootrom(self):
        self.start(nack_write=4)
        code, client = self.flash(image("rdv4", "bootrom"), image("rdv4", "fullimage"),
                                  options=["--unlock-bootloader"])
        self.assertStayedInBootloader(code, client)
        code, client = self.flash(image("rdv4", "bootrom"), options=["--unlock-bootloader"])
        self.assertOk(code, client)
        self.assertFlashed(image("rdv4", "bootrom"))

    def test_programming_that_fails_after_the_ack(self):
        self.start()
        code, client = self.flash(image("rdv4", "fullimage"))
        self.assertOk(code, client)
        # in the middle, and the last packet, which only the closing CMD_START_FLASH can report
        for failing in (40, self.reader.writes):
            with self.subTest(failing=failing):
                self.name += "x"
                self.start(late_write_error=failing)
                code, client = self.flash(image("rdv4", "fullimage"))
                self.assertStayedInBootloader(code, client)
                self.assertIn("Lock Error", client.output)

    def test_start_refused(self):
        self.start(nack_start=True)
        code, client = self.flash(image("rdv4", "fullimage"))
        self.assertNotEqual(0, code)
        self.assertNothingWritten()

    def test_corrupted_page_fails_verification(self):
        self.start(corrupt_write=100)
        code, client = self.flash(image("rdv4", "fullimage"))
        self.assertStayedInBootloader(code, client)
        self.assertIn("Verify failed", client.output)

    def test_lost_ack_is_retried(self):
        self.start(silent_write=10, pipeline=False)
        code, client = self.flash(image("rdv4", "fullimage"))
        self.assertOk(code, client)
        self.assertIn("retrying block", client.output)
        self.assertFlashed(image("rdv4", "fullimage"))

    def test_cable_pulled_mid_write(self):
        for pipeline in (True, False):
            with self.subTest(pipeline=pipeline):
                self.name += "x"
                self.start(drop_write=200, pipeline=pipeline)
                code, client = self.flash(image("rdv4", "fullimage"), timeout=180)
                self.assertNotEqual(0, code, client.output)
                self.assertNotIn("All done", client.output)
                self.assertBootloaderUntouched()
                # the reader restarts: the user holds the button and flashes again
                self.reader.mode = "boot"
                self.rerun()

    def test_slow_return_as_bootloader(self):
        # the app's socket answers only after the user allows the new USB device
        self.start(to_boot_ms=35000)
        code, client = self.flash(image("rdv4", "fullimage"))
        self.assertOk(code, client)
        self.assertFlashed(image("rdv4", "fullimage"))

    def test_reboot_to_bootloader(self):
        self.start()
        code, client = self.run_client("--reboot-to-bootloader")
        self.assertEqual(0, code, client.output)
        self.assertEqual("boot", self.reader.mode)
        self.assertNothingWritten()
        code, client = self.run_client("--reboot-to-bootloader")
        self.assertEqual(0, code, client.output)
        self.assertEqual("boot", self.reader.mode)

    def test_dumpmem(self):
        for mode in ("os", "boot"):
            with self.subTest(mode=mode):
                self.name += "x"
                self.start(start_mode=mode)
                target = Path(self.home, f"dump-{mode}")
                code, client = self.run_client("--dumpmem", str(target))
                self.assertEqual(0, code, client.output)
                self.assertEqual(self.pristine, Path(f"{target}.bin").read_bytes())
                self.assertNothingWritten()
                self.assertEqual(mode, self.reader.mode)

    def test_dumpmem_of_a_smaller_chip_saves_what_it_has(self):
        self.start(flash_kb=256)
        target = Path(self.home, "dump")
        code, client = self.run_client("--dumpmem", str(target))
        self.assertEqual(0, code, client.output)
        self.assertIn("The flash ends after 262144", client.output)
        self.assertEqual(self.pristine, Path(f"{target}.bin").read_bytes())

    def test_dumpmem_with_a_lost_frame_saves_nothing(self):
        for lost in (3, 1023):  # in the middle, and the last one
            with self.subTest(lost=lost):
                self.name += "x"
                reader = self.start()
                send, chunk = reader._send_old, itertools.count()

                def lossy(conn, cmd, *args, **kwargs):
                    if cmd != CMD_READ_MEM_DOWNLOADED or next(chunk) != lost:
                        send(conn, cmd, *args, **kwargs)

                reader._send_old = lossy
                target = Path(self.home, f"lost-{lost}")
                code, client = self.run_client("--dumpmem", str(target))
                self.assertNotEqual(0, code, client.output)
                self.assertIn("Download incomplete", client.output)
                self.assertFalse(Path(f"{target}.bin").exists())


class ICopyX(FlashTest):
    """The iCopy-X bootloader only writes what the client built for it sends."""

    OWN = "proxmark3-icopyx"

    def both(self, **kwargs):
        return self.flash(image("icopyx", "bootrom"), image("icopyx", "fullimage"),
                          options=["--unlock-bootloader"], **kwargs)

    def test_own_client(self):
        self.start(icopyx=True)
        code, client = self.both(program=self.OWN)
        self.assertOk(code, client)
        self.assertFlashed(image("icopyx", "bootrom"))
        self.assertFlashed(image("icopyx", "fullimage"))
        self.assertEqual([], self.reader.named("write_ignored"))

    def test_standard_client_writes_nothing(self):
        self.start(icopyx=True)
        code, client = self.both()
        self.assertStayedInBootloader(code, client)
        self.assertIn("Verify failed", client.output)
        self.assertTrue(self.reader.named("write_ignored"))
        self.assertEqual(self.pristine, bytes(self.reader.flash))

    def test_standard_client_cannot_tell_without_verification(self):
        # every packet is acknowledged, so only reading back shows that nothing arrived
        self.start(icopyx=True, can_verify=False)
        code, client = self.flash(image("icopyx", "fullimage"))
        self.assertOk(code, client)
        self.assertIn("Not verified", client.output)
        self.assertEqual(self.pristine, bytes(self.reader.flash))

    def test_own_client_on_another_reader(self):
        self.start()
        code, client = self.flash(image("rdv4", "fullimage"), program=self.OWN)
        self.assertOk(code, client)
        self.assertFlashed(image("rdv4", "fullimage"))


class Wireless(FlashTest):
    ENV = {"PM3_WIRELESS_LINK": "1"}

    def test_bootloader_without_wireless_support(self):
        self.start()
        code, client = self.flash(image("rdv4", "fullimage"), env=self.ENV)
        self.assertNotEqual(0, code)
        self.assertIn("cannot flash over a wireless link", client.output)
        self.assertNothingWritten()

    def test_fullimage(self):
        self.start(bwm_bootrom=True)
        code, client = self.flash(image("rdv4", "fullimage"), env=self.ENV)
        self.assertOk(code, client)
        self.assertFlashed(image("rdv4", "fullimage"))


class Proxmark5(FlashTest):
    def setUp(self):
        super().setUp()
        resources = HOST / "share/resources"
        fpga = (resources / "fpga_pm5.bin").read_bytes()
        tail = fpga[-64:]
        self.usercode = int.from_bytes(tail[tail.rfind(b"\x0a\0\0\0") + 4:][:4], "big")
        self.fpga_crc = zlib.crc32(fpga)
        module = (resources / "proxmark5_ble_wifi_module.bin").read_bytes()
        self.module_crc = zlib.crc32(module)
        self.module_version = module[0x30:0x50].split(b"\0")[0].decode()

    def pm5(self, **profile):
        return self.start(chip="at32", bwm=True, bwm_new_version=self.module_version, **profile)

    def test_lost_ack_is_retried(self):
        for wireless in (False, True):
            with self.subTest(wireless=wireless):
                self.name += "x"
                # one packet per ACK: with several in flight nothing says which ACK is missing
                self.pm5(silent_write=10, bwm_bootrom=wireless, pipeline=False)
                code, client = self.flash(image("pm5-bwm", "fullimage"),
                                          env={"PM3_WIRELESS_LINK": "1"} if wireless else {})
                self.assertOk(code, client)
                self.assertIn("retrying block", client.output)
                self.assertFlashed(image("pm5-bwm", "fullimage"))

    def test_bootrom_and_fullimage(self):
        self.pm5()
        code, client = self.flash(image("pm5-bwm", "bootrom"), image("pm5-bwm", "fullimage"),
                                  options=["--unlock-bootloader"])
        self.assertOk(code, client)
        self.assertFlashed(image("pm5-bwm", "bootrom"))
        self.assertFlashed(image("pm5-bwm", "fullimage"))
        self.assertEqual([self.fpga_crc], [e["crc"] for e in self.reader.named("fpga_finish")])
        self.assertEqual(self.usercode, self.reader.fpga_usercode)
        self.assertEqual([self.module_crc], [e["crc"] for e in self.reader.named("ota_end")])
        self.assertEqual(self.module_version, self.reader.bwm_version)

    def test_up_to_date_parts_are_left_alone(self):
        self.pm5(fpga_usercode=self.usercode, bwm_version=self.module_version)
        code, client = self.flash(image("pm5-bwm", "fullimage"))
        self.assertOk(code, client)
        self.assertEqual([], self.reader.named("fpga_start") + self.reader.named("ota_begin"))

    def test_no_fpga_no_bwm(self):
        self.pm5()
        code, client = self.flash(image("pm5-bwm", "fullimage"), options=["--no-fpga", "--no-bwm"])
        self.assertOk(code, client)
        self.assertFlashed(image("pm5-bwm", "fullimage"))
        self.assertEqual([], self.reader.named("fpga_start") + self.reader.named("ota_begin"))

    def test_no_bwm_only(self):
        self.pm5()
        code, client = self.flash(image("pm5-bwm", "fullimage"), options=["--no-bwm"])
        self.assertOk(code, client)
        self.assertEqual(1, len(self.reader.named("fpga_finish")))
        self.assertEqual([], self.reader.named("ota_begin"))

    def test_no_fpga_only(self):
        self.pm5()
        code, client = self.flash(image("pm5-bwm", "fullimage"), options=["--no-fpga"])
        self.assertOk(code, client)
        self.assertEqual([], self.reader.named("fpga_start"))
        self.assertEqual(1, len(self.reader.named("ota_end")))

    def test_failed_fpga_upgrade_is_reported(self):
        self.pm5(fpga_fail=True)
        code, client = self.flash(image("pm5-bwm", "fullimage"), options=["--no-bwm"])
        self.assertNotEqual(0, code)
        self.assertIn("Main firmware verified, but the FPGA", client.output)
        self.assertFlashed(image("pm5-bwm", "fullimage"))

    def test_slow_return_after_the_flash(self):
        # a permission prompt or a Bluetooth reconnect before the FPGA and BWM are checked
        self.pm5(to_os_ms=15000)
        code, client = self.flash(image("pm5-bwm", "fullimage"))
        self.assertOk(code, client)
        self.assertEqual(1, len(self.reader.named("fpga_finish")))
        self.assertEqual(1, len(self.reader.named("ota_end")))

    def test_proxmark3_image_is_refused(self):
        self.pm5()
        code, client = self.flash(image("rdv4", "fullimage"), options=["--force"])
        self.assertNotEqual(0, code)
        self.assertNothingWritten()

    def test_wireless(self):
        self.pm5(bwm_bootrom=True)
        code, client = self.flash(image("pm5-bwm", "fullimage"), env={"PM3_WIRELESS_LINK": "1"})
        self.assertOk(code, client)
        self.assertFlashed(image("pm5-bwm", "fullimage"))
        self.assertEqual(1, len(self.reader.named("ota_end")))


if __name__ == "__main__":
    for needed in (HOST / "proxmark3", HOST / "proxmark3-icopyx", FIRMWARE / "rdv4/fullimage.elf",
                   FIRMWARE / "icopyx/fullimage.elf"):
        if not needed.is_file():
            raise SystemExit(f"{needed} is missing, see the top of {__file__}")
    unittest.main()
