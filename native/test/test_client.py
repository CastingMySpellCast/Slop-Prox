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
import threading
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
    return re.sub(r"\x1b\[[0-9;]*m|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)", "", text)


def socket_timer(side, port):
    """(kind, seconds left) of the timer on the established TCP socket whose local or remote port this is."""
    for line in Path("/proc/net/tcp").read_text().splitlines()[1:]:
        fields = line.split()
        address = fields[1] if side == "local" else fields[2]
        if fields[3] == "01" and int(address.rsplit(":", 1)[1], 16) == port:
            kind, left = fields[5].split(":")
            return int(kind, 16), int(left, 16) / os.sysconf("SC_CLK_TCK")
    return None


class Terminal:
    """A client on pm3pty, as the app runs it: its input is a terminal, not a pipe."""

    def __init__(self, process):
        self.process = process
        self.raw = bytearray()
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        while chunk := self.process.stdout.read1(65536):
            self.raw += chunk

    def send(self, line):
        self.process.stdin.write(f"{line}\n".encode())
        self.process.stdin.flush()

    def wait_for(self, text, count=1, timeout=10):
        deadline = time.monotonic() + timeout
        while plain(self.raw.decode(errors="replace")).count(text) < count:
            if time.monotonic() > deadline:
                output = plain(self.raw.decode(errors="replace"))
                raise AssertionError(f"no {text!r} within {timeout}s\n{output[-1500:]}")
            time.sleep(0.05)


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

    def environment(self, app=True):
        env = {**os.environ, "HOME": self.home.name, "PM3_SHARE_DIR": str(BUILD / "share")}
        env.pop("PM3_APP_MARKERS", None)
        env.pop("PM3_APP_SECRET", None)
        if app:
            env["PM3_APP_MARKERS"] = "1"
        return env

    def terminal(self):
        return Terminal(self.start([str(BUILD / "pm3pty"), "-n", "--", str(BUILD / "proxmark3")],
                                   stdin=subprocess.PIPE, stdout=subprocess.PIPE, env=self.environment(),
                                   cwd=self.home.name))

    def calling_device(self):
        device = self.start([sys.executable, "-I", str(FAKE), "--connect", str(self.port)],
                            stderr=subprocess.PIPE, text=True)
        self.assertIn("connected", device.stderr.readline())
        threading.Thread(target=device.stderr.read, daemon=True).start()
        return device

    def client(self, app=True, arguments=()):
        return self.start([str(BUILD / "proxmark3"), *arguments], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, env=self.environment(app), cwd=self.home.name)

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

    def assert_kept_alive(self, side):
        # 2 is the keepalive timer, which without the client's own setting runs for two hours
        deadline = time.monotonic() + 10
        while not ((timer := socket_timer(side, self.port)) and timer[0] == 2 and timer[1] <= 20):
            if time.monotonic() > deadline:
                self.fail(f"the client's idle socket is not checked on: {timer}")
            time.sleep(0.05)

    # a reader that goes away says nothing, and the app sends it nothing to find out
    def test_an_idle_network_link_is_kept_alive(self):
        self.listening_device()
        client = self.client()
        client.stdin.write(f"hw connect -p tcp:127.0.0.1:{self.port}\n".encode())
        client.stdin.flush()
        self.assert_kept_alive("remote")

    def test_an_idle_link_the_device_opened_is_kept_alive(self):
        client = self.client()
        client.stdin.write(f"hw connect -p tcp:127.0.0.1:{self.port} --wait\n".encode())
        client.stdin.flush()
        self.calling_device()
        self.assert_kept_alive("local")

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

    def test_reconnect_of_a_listening_link_leaves_stdin_alone(self):
        terminal = self.terminal()
        terminal.send(f"hw connect -p tcp:127.0.0.1:{self.port} --wait")
        device = self.calling_device()
        terminal.send("hw ping")
        terminal.wait_for("Ping response received")

        # the link drops: the client listens again in the background
        device.kill()
        device.wait()
        time.sleep(0.5)
        for number in range(8):
            terminal.send(f"rem line-{number}")
            terminal.wait_for(f"remark: line-{number}")
            time.sleep(0.3)

        # the device calls back and is found again
        device = self.calling_device()
        time.sleep(1.5)
        terminal.send("hw ping")
        terminal.wait_for("Ping response received", count=2)

        # and after another drop the background reconnect can still be stopped
        device.kill()
        device.wait()
        time.sleep(0.5)
        terminal.send("rem dropped-again")
        terminal.wait_for("remark: dropped-again")
        time.sleep(1)
        terminal.send("hw disconnect")
        terminal.send("rem done")
        terminal.wait_for("remark: done")

    def test_a_network_port_that_never_answers_is_given_up(self):
        # a full listen queue drops further connects, as a host that is gone does
        with socket.socket() as server:
            server.bind(("127.0.0.1", self.port))
            server.listen(0)
            with socket.create_connection(("127.0.0.1", self.port)):
                client = self.client(arguments=["-p", f"tcp:127.0.0.1:{self.port}", "--dumpmem", "dump"])
                # this waits 30 s for a port; counted in attempts it was five minutes
                output = plain(client.communicate(timeout=90)[0].decode(errors="replace"))
        self.assertIn("Could not find Proxmark3", output)

    def test_a_tool_that_starts_pm3_itself_gets_the_reader(self):
        self.check_shell_command('!pm3_online_check.py -c "hw ping"')

    def test_the_card_wipe_tool_gets_the_reader(self):
        self.check_shell_command('!pm3_mf7b_wipe.py -c "hw ping"', tool="pm3_mf7b_wipe.py")

    def test_a_shell_pm3_gets_the_reader_and_gives_it_back(self):
        self.check_shell_command('!pm3 -c "hw ping"')

    def check_shell_command(self, command, tool="pm3_online_check.py"):
        # the fake serves one client at a time, as the app's bridge does the reader
        name = f"pm3-test-{os.getpid()}-{self.port}"
        device = self.start([sys.executable, "-I", str(FAKE), "--socket", name],
                            stderr=subprocess.PIPE, text=True)
        self.assertIn("listening", device.stderr.readline())
        threading.Thread(target=device.stderr.read, daemon=True).start()
        tools = Path(self.home.name, "bin")
        tools.mkdir()
        (tools / "pm3").symlink_to(BUILD / "pm3pty")  # as the app links it
        (tools / tool).write_text('#!/bin/sh\nexec pm3 "$@"\n')  # stands in: it starts `pm3`
        (tools / tool).chmod(0o755)
        env = self.environment()
        env.update(PATH=f"{tools}{os.pathsep}{env['PATH']}", PM3_CLIENT=str(BUILD / "proxmark3"))
        terminal = Terminal(self.start([str(BUILD / "pm3pty"), "-n", "--", str(BUILD / "proxmark3")],
                                       stdin=subprocess.PIPE, stdout=subprocess.PIPE, env=env, cwd=self.home.name))
        terminal.send(f"hw connect -p socket:{name}")
        terminal.wait_for("OS........ Iceman/fake")
        terminal.send(command)
        terminal.wait_for("Ping response received", timeout=20)
        terminal.send("hw ping")
        terminal.wait_for("Ping response received", count=2)

class Dir(unittest.TestCase):
    """The `dir` some Lua scripts run to find the session log, as the app links it."""

    def test_the_bare_listing_has_full_paths_newest_first(self):
        with tempfile.TemporaryDirectory() as home:
            tools, logs = Path(home, "bin"), Path(home, "logs")
            tools.mkdir()
            logs.mkdir()
            (tools / "dir").symlink_to(BUILD / "pm3pty")
            (logs / "older-dir").mkdir()
            for name, when in (("log_1.txt", 1000), ("log_3.txt", 3000), ("log_2.txt", 2000)):
                (logs / name).write_text(name)
                os.utime(logs / name, (when, when))
            env = {**os.environ, "PATH": f"{tools}{os.pathsep}{os.environ['PATH']}"}
            # the line the scripts run
            listed = subprocess.run(["sh", "-c", f'dir /a-d /o-d /tw /b/s "{logs}/" 2>/dev/null'], env=env,
                                    capture_output=True, text=True, timeout=30, cwd=home).stdout
            self.assertEqual([f"{logs}/log_{n}.txt" for n in (3, 2, 1)], listed.splitlines())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--build", type=Path, default=BUILD)
    args, rest = parser.parse_known_args()
    BUILD = args.build.resolve()
    unittest.main(argv=[sys.argv[0], *rest])
