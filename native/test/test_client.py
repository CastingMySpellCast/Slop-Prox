#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""`hw connect` of the patched client, against the simulated Proxmark3.

    python3 native/host.py
    python3 native/test/test_client.py [--build app/build/pm3-host]
"""

import argparse
import os
import re
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
FAKE = ROOT / "native/test/fake_pm3.py"
BUILD = ROOT / "app/build/pm3-host"
VERSION_BLOCK = ["Client....", "Bootrom... Iceman/fake", "OS........ Iceman/fake v4.0",
                 "ARM firmware does not match"]


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def plain(text):
    return re.sub(r"\x1b\[[0-9;]*m|\x1b\][^\x07]*\x07", "", text)


class Connect(unittest.TestCase):
    def setUp(self):
        self.home = tempfile.TemporaryDirectory()
        self.addCleanup(self.home.cleanup)
        self.port = free_port()
        self.processes = []
        self.addCleanup(self.stop)

    def stop(self):
        for process in self.processes:
            process.kill()
            process.communicate()

    def start(self, command, **kwargs):
        process = subprocess.Popen(command, **kwargs)
        self.processes.append(process)
        return process

    def listening_device(self):
        device = self.start([sys.executable, "-I", str(FAKE), "--tcp", str(self.port)],
                            stderr=subprocess.PIPE, text=True)
        self.assertIn("listening", device.stderr.readline())

    def client(self, app=True, arguments=()):
        env = {**os.environ, "HOME": self.home.name, "PM3_SHARE_DIR": str(BUILD / "share")}
        env.pop("PM3_APP_MARKERS", None)
        if app:
            env["PM3_APP_MARKERS"] = "1"
        return self.start([str(BUILD / "proxmark3"), *arguments], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, env=env, cwd=self.home.name)

    def finish(self, process, commands=()):
        text = "".join(f"{line}\n" for line in [*commands, "quit"])
        output, _ = process.communicate(text.encode(), timeout=60)
        return plain(output.decode(errors="replace"))

    def test_version_block_under_the_app(self):
        self.listening_device()
        output = self.finish(self.client(), [f"hw connect -p tcp:127.0.0.1:{self.port}"])
        for wanted in VERSION_BLOCK:
            self.assertIn(wanted, output)

    def test_no_version_block_without_the_app(self):
        self.listening_device()
        output = self.finish(self.client(app=False), [f"hw connect -p tcp:127.0.0.1:{self.port}"])
        self.assertIn("Communicating with", output)
        self.assertNotIn("Bootrom...", output)

    def test_wait_listens_for_the_device(self):
        client = self.client()
        device = self.start([sys.executable, "-I", str(FAKE), "--connect", str(self.port)],
                            stderr=subprocess.PIPE, text=True)
        client.stdin.write(f"hw connect -p tcp:127.0.0.1:{self.port} --wait\n".encode())
        client.stdin.flush()
        self.assertIn("connected", device.stderr.readline())
        output = self.finish(client, ["hw ping"])
        for wanted in [*VERSION_BLOCK, "Ping response received"]:
            self.assertIn(wanted, output)

    def test_wait_ends_with_enter(self):
        client = self.client()
        client.stdin.write(f"hw connect -p tcp:127.0.0.1:{self.port} --wait\n".encode())
        client.stdin.flush()
        time.sleep(1)
        output = self.finish(client, ["", "rem still-there"])
        self.assertIn("aborted", output)
        self.assertIn("remark: still-there", output)

    def test_wait_on_the_command_line_gives_up_once(self):
        client = self.client(arguments=["-p", f"tcp:127.0.0.1:{self.port}", "--wait"])
        time.sleep(1)
        client.stdin.write(b"\n")
        client.stdin.flush()
        # one <Enter> ends the client, it does not listen again
        output = plain(client.communicate(timeout=10)[0].decode(errors="replace"))
        self.assertEqual(output.count("aborted"), 1)
        self.assertNotEqual(client.returncode, 0)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--build", type=Path, default=BUILD)
    args, rest = parser.parse_known_args()
    BUILD = args.build.resolve()
    unittest.main(argv=[sys.argv[0], *rest])
