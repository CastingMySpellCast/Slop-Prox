#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""The patched tools/pm3-clone.sh, with a stand-in for `pm3` and Android's `cmp`.

    python3 native/host.py
    python3 native/test/test_clone.py [--build app/build/pm3-host]
"""

import argparse
import os
import shutil
import signal
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BUILD = ROOT / "app/build/pm3-host"
SOURCE_UID, TARGET_UID = "AABBCCDD", "11223344"
CONTENT = bytes(range(256)) * 4

# answers the script's commands as the client would, and like it never replaces a file
FAKE_PM3 = textwrap.dedent('''\
    #!/usr/bin/env python3
    import os, pathlib, sys
    state = pathlib.Path(os.environ["FAKE_STATE"])
    command = sys.argv[sys.argv.index("-c") + 1].split(";")[0]
    words = command.split()
    with open(state / "commands", "a") as log:
        log.write(command + "\\n")

    def save(name, data):
        path = pathlib.Path(name)
        number = 0
        while path.exists():
            number += 1
            path = pathlib.Path(name).with_name(f"{pathlib.Path(name).stem}-{number:03d}.bin")
        path.write_bytes(data)
        print(f"[+] Saved {len(data)} bytes to binary file `{path}`")

    content = (state / "source.bin").read_bytes()
    restored = state / "restored"
    if os.environ.get("FAKE_FAMILY") == "mfu":
        if command.startswith("hf 14a info"):
            # the destination shows up once the source was dumped
            print(f"[+]  UID: {'04 22 33 44 55 66 77' if (state / 'dumped').exists() else '04 AA BB CC DD EE FF'}")
            print("[+] NTAG 213")
        elif command.startswith("hf mfu dump"):
            (state / "dumped").touch()
            name = words[words.index("-f") + 1]
            save(name, (state / "target.bin").read_bytes() if restored.exists() else content)
            if os.environ.get("FAKE_PARTIAL") and not restored.exists():
                got, total, tag = os.environ["FAKE_PARTIAL"].split(" ", 2)
                print(f"[+]       TYPE: {tag}")
                print(f"[!] Partial dump created. ({got} of {total} blocks)")
        elif command.startswith("hf mfu restore"):
            restored.touch()
    elif command.startswith("hf 14a info"):
        done = (state / "autopwns").exists()
        note = os.environ.get("FAKE_UID_NOTE", "")
        print(f"[+]  UID: {'11 22 33 44' if done else 'AA BB CC DD'} {note}")
        print(f"[+]    {os.environ.get('FAKE_TARGET_CARD' if done else 'FAKE_CARD', 'MIFARE Classic 1K')}")
    elif command.startswith("hf mf autopwn"):
        with open(state / "autopwns", "a") as log:
            log.write("x")
        key = state / f"hf-mf-key{len((state / 'autopwns').read_text())}.bin"
        key.write_bytes(bytes(192))
        for row in os.environ.get("FAKE_KEYS", "000 1 1").split(","):
            sector, a, b = row.split()
            print(f"[+]  {sector} | 003 | FFFFFFFFFFFF | {a} | FFFFFFFFFFFF | {b} ")
        print("[+] ( 0:Failed / 1:Success )")
        print(f"[+] Found keys have been dumped to `{key}`")
        save(state / "hf-mf-auto-dump.bin", content)
    elif command.startswith("hf mf restore"):
        # as the client: without --ka the -k keys go into the sector trailers, so the card keeps its own
        restored.write_text("source keys" if "--ka" in words else "its own keys")
        # it tries key B first, which a blank card refuses
        for block in (1, 2):
            print(f"[=]   {block} | 00 | ( fail ) key B")
            if str(block) != os.environ.get("FAKE_LOCKED_BLOCK"):
                print(f"[=]   {block} | 00 | ( ok )")
    elif command.startswith("hf mf dump"):
        name = words[words.index("-f") + 1]
        key = pathlib.Path(words[words.index("-k") + 1]).name
        if restored.exists() and "dst-" in name:
            data = bytearray((state / "target.bin").read_bytes())
            if restored.read_text() == "its own keys":
                for block in range(3, len(data) // 16, 4):
                    data[block * 16:block * 16 + 6] = data[block * 16 + 10:block * 16 + 16] = bytes(6)
            elif key != "hf-mf-key1.bin":
                print("[-] Authentication failed")  # the card has the source's keys now
                sys.exit(0)
        else:
            data = content
            if "readcheck" in name and os.environ.get("FAKE_UNREADABLE"):
                print(os.environ["FAKE_UNREADABLE"])
        save(name, bytes(data))
''')

# Android 8.0's toybox head knows no -c
ANDROID_HEAD = textwrap.dedent('''\
    #!/bin/sh
    for argument in "$@"; do
      case "$argument" in -c*) echo "head: Unknown option c" >&2; exit 1 ;; esac
    done
    exec /usr/bin/head "$@"
''')

# an NTAG213 dump: a 56 byte header and 45 pages
NTAG = bytes(11) + bytes([44]) + bytes(44) + bytes(range(180))

# toybox's cmp, which Android has, knows no -n
ANDROID_CMP = textwrap.dedent('''\
    #!/bin/sh
    for argument in "$@"; do
      case "$argument" in -n*) echo "cmp: Unknown option n" >&2; exit 2 ;; esac
    done
    exec /usr/bin/cmp "$@"
''')


class Clone(unittest.TestCase):
    def setUp(self):
        home = tempfile.TemporaryDirectory()
        self.addCleanup(home.cleanup)
        self.home = Path(home.name)
        self.tools = self.home / "bin"
        self.tools.mkdir()
        for name, text in (("pm3", FAKE_PM3), ("cmp", ANDROID_CMP), ("head", ANDROID_HEAD)):
            (self.tools / name).write_text(text)
            (self.tools / name).chmod(0o755)
        self.state = self.home / "state"
        self.state.mkdir()
        (self.state / "source.bin").write_bytes(CONTENT)
        self.work = self.home / "tmp" / "pm3"

    def clone(self, target=CONTENT, port="socket:test", **extra):
        (self.state / "target.bin").write_bytes(target)
        env = {**os.environ, "PATH": f"{self.tools}{os.pathsep}{os.environ['PATH']}", "TMPDIR": str(self.home / "tmp"),
               "FAKE_STATE": str(self.state), "PM3_CLIENT": "/app/libpm3.so", "PM3_PORT": port, **extra}
        run = subprocess.run(["bash", str(BUILD / "src/tools/pm3-clone.sh")], input="n\n", env=env,
                             capture_output=True, text=True, timeout=60, cwd=self.home)
        return run.returncode, run.stdout + run.stderr

    def differs_at(self, offset):
        target = bytearray(CONTENT)
        target[offset] ^= 0xFF
        return bytes(target)

    def assertCloned(self, result):
        self.assertEqual(result[0], 0, result[1])
        self.assertIn("Clone completed", result[1])

    def assertRefused(self, result):
        self.assertNotEqual(result[0], 0, result[1])
        self.assertNotIn("Clone completed", result[1])

    def test_a_matching_copy(self):
        self.assertCloned(self.clone())

    def test_a_note_after_the_uid_is_not_part_of_it(self):
        code, output = self.clone(FAKE_UID_NOTE="( ONUID, re-used )")
        self.assertCloned((code, output))
        self.assertIn("UID detected: AABBCCDD\n", output)
        self.assertTrue((self.work / f"src-{SOURCE_UID}-readcheck.bin").exists())

    def ntag(self, *offsets, size=len(NTAG), **extra):
        """Clones NTAG to a tag that differs at these offsets of the dump file."""
        (self.state / "source.bin").write_bytes(NTAG[:size])
        target = bytearray(NTAG[:size])
        for offset in offsets:
            target[offset] ^= 0xFF
        return self.clone(bytes(target), FAKE_FAMILY="mfu", **extra)

    def test_ultralight_header_and_uid_pages_are_the_tags_own(self):
        # version, signature, counters; pages 0 to 2
        self.assertCloned(self.ntag(0, 20, 50, 56, 60, 67))

    def test_ultralight_config_pages_are_not_copied(self):
        result = self.ntag(56 + 41 * 4)
        self.assertCloned(result)
        self.assertIn("they were not copied", result[1])

    def test_ultralight_user_memory_that_differs(self):
        for offset in (56 + 3 * 4, 56 + 4 * 4, 56 + 39 * 4 + 3):
            with self.subTest(offset=offset):
                shutil.rmtree(self.state)
                self.state.mkdir()
                result = self.ntag(offset)
                self.assertRefused(result)
                self.assertIn(f"page {(offset - 56) // 4} byte {(offset - 56) % 4}", result[1])

    def test_plain_ultralight_has_no_config_pages(self):
        # 16 pages, the last ones are user memory
        self.assertRefused(self.ntag(56 + 15 * 4, size=56 + 16 * 4))

    def test_a_block_that_no_key_writes(self):
        code, output = self.clone(FAKE_LOCKED_BLOCK="2")
        self.assertRefused((code, output))
        self.assertIn("Restore failed for locked blocks: 2", output)

    def test_a_copy_that_differs(self):
        self.assertRefused(self.clone(self.differs_at(100)))

    def test_only_block_0_may_differ(self):
        self.assertCloned(self.clone(self.differs_at(5)))

    def test_a_copy_that_is_shorter(self):
        self.assertRefused(self.clone(CONTENT[:512]))

    def test_an_earlier_dump_is_neither_compared_nor_replaced(self):
        self.work.mkdir(parents=True)
        earlier = self.work / f"dst-{TARGET_UID}-dump.bin"
        earlier.write_bytes(CONTENT)
        self.assertRefused(self.clone(self.differs_at(100)))
        self.assertEqual(earlier.read_bytes(), CONTENT)

    def test_a_partly_read_ultralight_is_not_cloned(self):
        for read in ("10 45 NTAG 213 144bytes (NT2H1311G0DU)", "41 45 NTAG 213 144bytes (NT2H1311G0DU)",
                     "20 48 MIFARE Ultralight C (MF0ULC)"):
            with self.subTest(read=read):
                shutil.rmtree(self.state)
                self.state.mkdir()
                result = self.ntag(FAKE_PARTIAL=read)
                self.assertRefused(result)
                self.assertIn(f"Only {read.split()[0]} of {read.split()[1]} blocks were read", result[1])

    def test_ultralight_c_keys_are_never_read(self):
        result = self.ntag(FAKE_PARTIAL="44 48 MIFARE Ultralight C (MF0ULC)")
        self.assertCloned(result)
        self.assertIn("keys cannot be read", result[1])

    def test_a_missing_key_stops_in_any_sector(self):
        for keys, named in (("000 0 1", "0 "), ("000 1 1,007 1 0", "7 ")):
            with self.subTest(keys=keys):
                shutil.rmtree(self.state)
                self.state.mkdir()
                (self.state / "source.bin").write_bytes(CONTENT)
                result = self.clone(FAKE_KEYS=keys)
                self.assertRefused(result)
                self.assertIn(f"keys of sectors: {named}", result[1])

    def test_unreadable_classic_blocks_are_named(self):
        result = self.clone(FAKE_UNREADABLE="[-] Sector...  1 Block...  2 ( fail )\n"
                                            "[!] Timeout reading sector... 12  block...  0")
        self.assertRefused(result)
        self.assertIn("Read failed for sector 1 block 2, sector 12 block 0.", result[1])

    def test_a_4k_card_is_cloned_whole(self):
        content = CONTENT * 4
        (self.state / "source.bin").write_bytes(content)
        four = {"FAKE_CARD": "MIFARE Classic 4K", "FAKE_TARGET_CARD": "MIFARE Classic 4K"}
        self.assertCloned(self.clone(content, **four))
        for command in (self.state / "commands").read_text().splitlines():
            if command.startswith("hf mf "):
                self.assertIn(" --4k", command)

    def test_a_4k_copy_that_differs_past_the_first_kilobyte(self):
        content = CONTENT * 4
        (self.state / "source.bin").write_bytes(content)
        target = bytearray(content)
        target[3000] ^= 0xFF
        self.assertRefused(self.clone(bytes(target), FAKE_CARD="MIFARE Classic 4K",
                                      FAKE_TARGET_CARD="MIFARE Classic 4K"))

    def onto_a_larger_card(self, source, size, content, target, whole):
        (self.state / "source.bin").write_bytes(content)
        self.assertCloned(self.clone(content, FAKE_CARD=source, FAKE_TARGET_CARD=target))
        commands = [c for c in (self.state / "commands").read_text().splitlines() if c.startswith("hf mf ")]
        # the destination's own size to find its keys, the source's to write and verify
        self.assertEqual([c for c in commands if "autopwn" in c],
                         [f"hf mf autopwn {size}", f"hf mf autopwn {whole}"])
        for command in commands:
            if "autopwn" not in command:
                self.assertIn(f" {size} ", command)

    def test_a_1k_card_goes_onto_a_4k_card(self):
        self.onto_a_larger_card("MIFARE Classic 1K", "--1k", CONTENT, "MIFARE Classic 4K", "--4k")

    def test_a_mini_goes_onto_a_1k_card(self):
        self.onto_a_larger_card("MIFARE Mini", "--mini", CONTENT[:320], "MIFARE Classic 1K", "--1k")

    def test_unreadable_ultralight_pages_are_named(self):
        script = (BUILD / "src/tools/pm3-clone.sh").read_text()
        check = script[script.index("ensure_mfu_read_ok() {"):]
        check = check[:check.index("\n}\n") + 3]
        # Android's awk, like mawk, has no three argument match()
        awk = shutil.which("mawk")
        if awk:
            (self.tools / "awk").symlink_to(awk)
        log = self.home / "dump.log"
        log.write_text("[!] read failed at page 9\n[!] read failed at page 5\n")
        env = {**os.environ, "PATH": f"{self.tools}{os.pathsep}{os.environ['PATH']}"}
        run = subprocess.run(["bash", "-c", check + 'ensure_mfu_read_ok "$1"', "bash", str(log)], env=env,
                             capture_output=True, text=True, timeout=60)
        self.assertIn("Read failed for pages: 5 9", run.stdout + run.stderr)

    def test_a_4k_source_is_not_written_to_a_1k_card(self):
        content = CONTENT * 4
        (self.state / "source.bin").write_bytes(content)
        (self.state / "target.bin").write_bytes(content)
        env = {**os.environ, "PATH": f"{self.tools}{os.pathsep}{os.environ['PATH']}", "TMPDIR": str(self.home / "tmp"),
               "FAKE_STATE": str(self.state), "PM3_CLIENT": "/app/libpm3.so", "PM3_PORT": "socket:test",
               "FAKE_CARD": "MIFARE Classic 4K"}
        run = subprocess.Popen(["bash", str(BUILD / "src/tools/pm3-clone.sh")], env=env, cwd=self.home, text=True,
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT, start_new_session=True)
        # it waits for another card for good
        try:
            output = run.communicate(timeout=8)[0]
        except subprocess.TimeoutExpired:
            os.killpg(run.pid, signal.SIGKILL)
            output = run.communicate()[0]
        self.assertIn("(1k) is smaller than the source (4k)", output)
        self.assertNotIn("hf mf restore", (self.state / "commands").read_text())

    def test_the_console_must_be_connected(self):
        code, output = self.clone(port="")
        self.assertEqual(code, 1, output)
        self.assertIn("Connect to the Proxmark3 first", output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--build", type=Path, default=BUILD)
    args, rest = parser.parse_known_args()
    BUILD = args.build.resolve()
    unittest.main(argv=[sys.argv[0], *rest])
