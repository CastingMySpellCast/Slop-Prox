#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Drives the debug APK on an Android emulator and checks the client really runs.

    python3 native/build.py --abis x86_64 --firmware none
    ./gradlew assembleDebug -Ppm3.skipNative -Ppm3.abis=x86_64
    python3 native/test/android.py --boot api35          # starts the AVD itself
    python3 native/test/android.py                        # an emulator is already up
    python3 native/test/android.py --only offline,tcp     # some steps only

Needs ANDROID_HOME and, for --boot, an AVD of an x86_64 system image.  Without
/dev/kvm the emulator runs on multithreaded TCG: a boot takes 10 to 30 minutes
and every screen dump takes seconds, so the timeouts here are generous.

The app is driven through its own user interface (uiautomator and input).
What the client printed is read from its session log with run-as, so checks do
not depend on what happens to be scrolled into view.  Screenshots of every step
go to --out.
"""

from __future__ import annotations

import argparse
import os
import re
import shlex
import subprocess
import sys
import threading
import time
import traceback
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(Path(__file__).resolve().parent))
import fake_pm3  # noqa: E402

PACKAGE = "dev.proxmark.pocket"
ACTIVITY = f"{PACKAGE}/.MainActivity"
HOME = "files/pm3-home/.proxmark3"
TCP_PORT = 18888
SDK = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or "/opt/android-sdk")


class Failure(Exception):
    pass


class Node:
    def __init__(self, element):
        self.text = element.get("text", "")
        self.desc = element.get("content-desc", "")
        self.cls = element.get("class", "")
        self.package = element.get("package", "")
        self.enabled = element.get("enabled") == "true"
        x1, y1, x2, y2 = map(int, re.findall(r"-?\d+", element.get("bounds", "[0,0][0,0]")))
        self.bounds = (x1, y1, x2, y2)
        self.center = ((x1 + x2) // 2, (y1 + y2) // 2)

    def __repr__(self):
        return f"<{self.cls.rsplit('.', 1)[-1]} {self.text or self.desc!r} {self.bounds}>"


class Device:
    def __init__(self, serial, out):
        self.serial = serial
        self.out = out
        self.debuggable = None
        self.dumper = None
        out.mkdir(parents=True, exist_ok=True)

    # --------------------------------------------------------------- adb

    def adb(self, *args, timeout=600, check=False, binary=False):
        command = [str(SDK / "platform-tools/adb"), "-s", self.serial, *map(str, args)]
        done = subprocess.run(command, capture_output=True, timeout=timeout)
        output = done.stdout if binary else (done.stdout + done.stderr).decode(errors="replace")
        if check and done.returncode:
            raise Failure(f"adb {' '.join(map(str, args))}: {done.stderr.decode(errors='replace').strip()}")
        return output

    def shell(self, command, **kw):
        return self.adb("shell", command, **kw)

    def app(self, command, **kw):
        """A shell command as the app's user, in its data directory.

        run-as only works for a debuggable build; for a release build this
        needs the root shell of a userdebug emulator image.
        """
        if self.debuggable is None:
            self.debuggable = "DEBUGGABLE" in self.shell(f"dumpsys package {PACKAGE} | grep -m1 flags=")
        if self.debuggable:
            return self.shell(f"run-as {PACKAGE} sh -c {shlex.quote(command)}", **kw)
        uid = self.shell(f"stat -c %u /data/data/{PACKAGE}").strip()
        inner = f"cd /data/data/{PACKAGE} && {command}"
        return self.shell(f"su {uid} sh -c {shlex.quote(inner)}", **kw)

    def push_user_file(self, name, text):
        staged = self.out / "staged"
        staged.write_text(text)
        self.adb("push", staged, "/data/local/tmp/pm3-staged", check=True)
        self.shell("chmod 644 /data/local/tmp/pm3-staged")
        folder = os.path.dirname(f"{HOME}/{name}")
        self.app(f"mkdir -p {folder} && cp /data/local/tmp/pm3-staged {HOME}/{name}")
        staged.unlink()

    # --------------------------------------------------------------- screen

    def screenshot(self, name):
        data = self.adb("exec-out", "screencap", "-p", binary=True)
        (self.out / f"{name}.png").write_bytes(data)

    def start_dumper(self):
        """Compiles android/Dumper.java and leaves it connected on the device."""
        build = self.out / "dumper"
        build.mkdir(exist_ok=True)
        jar = SDK / "platforms/android-35/android.jar"
        d8 = sorted(SDK.glob("build-tools/*/d8"))[-1]
        source = Path(__file__).resolve().parent / "android/Dumper.java"
        subprocess.run(["javac", "-nowarn", "--release", "8", "-cp", jar, "-d", build, source],
                       check=True, capture_output=True)
        subprocess.run([d8, "--lib", jar, "--output", build / "dumper.jar", *build.glob("*.class")],
                       check=True, capture_output=True)
        self.adb("push", build / "dumper.jar", "/data/local/tmp/dumper.jar", check=True)
        self.dumper = subprocess.Popen(
            [str(SDK / "platform-tools/adb"), "-s", self.serial, "shell",
             "CLASSPATH=/data/local/tmp/dumper.jar app_process / Dumper"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=(self.out / "dumper.log").open("a"), text=True)
        self.read_dumper("READY")

    def read_dumper(self, end, timeout=900):
        lines = []
        watchdog = threading.Timer(timeout, self.dumper.kill)
        watchdog.start()
        try:
            for line in self.dumper.stdout:
                if line.strip() == end:
                    return "".join(lines)
                lines.append(line)
        finally:
            watchdog.cancel()
        self.dumper = None
        raise Failure("the screen dumper stopped")

    def dump(self):
        for _ in range(10):
            if self.dumper is None or self.dumper.poll() is not None:
                self.start_dumper()
            self.dumper.stdin.write("dump\n")
            self.dumper.stdin.flush()
            nodes = [Node(e) for e in ET.fromstring(self.read_dumper("END")).iter("node")]
            if nodes and not self.dismiss_system_dialog(nodes):
                return nodes
            time.sleep(3)
        raise Failure("there is nothing on the screen")

    def dismiss_system_dialog(self, nodes):
        """A slow emulator raises ANR dialogs for system processes; the app's own are failures."""
        title = next((n.text for n in nodes if "isn't responding" in n.text), None)
        if not title:
            return False
        if "Proxmark" in title:
            self.screenshot("anr")
            raise Failure(f"the app is not responding: {title}")
        for n in nodes:
            if n.text == "Wait":
                self.tap_at(*n.center)
                return True
        return False

    def find(self, label, nodes=None, exact=True):
        nodes = self.dump() if nodes is None else nodes
        for n in nodes:
            for value in (n.text, n.desc):
                if value == label or (not exact and label in value):
                    return n
        return None

    def wait_for(self, label, timeout=240, exact=True):
        end = time.time() + timeout
        while True:
            node = self.find(label, exact=exact)
            if node:
                return node
            if time.time() > end:
                self.screenshot("missing")
                raise Failure(f"'{label}' did not appear")
            time.sleep(3)

    def tap_at(self, x, y):
        self.shell(f"input tap {x} {y}")

    def tap(self, label, timeout=240, exact=True):
        node = self.wait_for(label, timeout, exact)
        self.tap_at(*node.center)
        return node

    def back(self):
        self.shell("input keyevent 4")

    def size(self):
        w, h = re.findall(r"(\d+)x(\d+)", self.shell("wm size"))[-1]
        return int(w), int(h)

    def swipe_row(self, y, left=True):
        w, _ = self.size()
        a, b = (int(w * 0.85), int(w * 0.15)) if left else (int(w * 0.15), int(w * 0.85))
        self.shell(f"input swipe {a} {y} {b} {y} 400")

    # --------------------------------------------------------------- app

    def start(self):
        self.shell(f"am start -W -n {ACTIVITY}")
        self.wait_for("Terminal", timeout=600)

    def stop(self):
        self.shell(f"am force-stop {PACKAGE}")

    def pid(self):
        return self.shell(f"pidof {PACKAGE}").strip()

    def processes(self):
        """pid, parent, name of every process of the app's user."""
        uid = self.app("id -un").strip()
        out = []
        for line in self.shell("ps -A -o USER,PID,PPID,ARGS").splitlines():
            cells = line.split(None, 3)
            if len(cells) == 4 and cells[0] == uid:
                out.append((int(cells[1]), int(cells[2]), cells[3]))
        return out

    def wait_unpacked(self, timeout=3600):
        end = time.time() + timeout
        while not self.app("ls files/pm3/.stamp 2>/dev/null").strip().endswith(".stamp"):
            if time.time() > end:
                raise Failure("the client's files were never unpacked")
            time.sleep(10)

    def client_log(self):
        return self.app(f"cat {HOME}/logs/log_*.txt 2>/dev/null")

    def wait_log(self, pattern, since, timeout=600):
        end = time.time() + timeout
        while True:
            new = self.client_log()[since:]
            found = re.search(pattern, new, re.M)
            if found:
                return new
            if time.time() > end:
                self.screenshot("log-timeout")
                raise Failure(f"the client never printed /{pattern}/; it printed:\n{new[-1500:]}")
            time.sleep(3)

    def terminal(self):
        if not self.find("Run command") and not self.find("Stop command"):
            self.tap("Terminal")

    def type_command(self, command):
        self.terminal()
        nodes = self.dump()
        field = next((n for n in nodes if n.cls.endswith("EditText")), None)
        if not field:
            raise Failure("no command field on the terminal screen")
        self.tap_at(*field.center)
        time.sleep(1)
        self.shell(f"input text {shlex.quote(command.replace(' ', '%s'))}")
        time.sleep(1)
        self.shell("input keyevent 66")
        self.hide_keyboard()

    def hide_keyboard(self):
        """The keyboard leaves little room for the output, which is read off the screen."""
        time.sleep(2)
        if "mInputShown=true" in self.shell("dumpsys input_method"):
            self.back()
            time.sleep(2)

    def run(self, command, pattern, timeout=600, shot=None):
        """Types a command and waits for `pattern` in what the client prints."""
        since = len(self.client_log())
        self.type_command(command)
        out = self.wait_log(pattern, since, timeout)
        self.wait_idle(timeout)
        if shot:
            self.screenshot(shot)
        return out

    def wait_idle(self, timeout=600):
        end = time.time() + timeout
        while self.find("Stop command"):
            if time.time() > end:
                raise Failure("the command did not finish")
            time.sleep(3)


# ------------------------------------------------------------------- steps

def step_prepare(d, args):
    d.adb("wait-for-device")
    d.adb("root")
    time.sleep(8)
    d.adb("wait-for-device")
    # Set as early as possible: without this the watchdog kills system_server
    # again and again under TCG, and the first boot never completes.
    if d.shell("getprop ro.hw_timeout_multiplier").strip() in ("", "1"):
        d.shell("setprop ro.hw_timeout_multiplier 30; stop; start")
    end = time.time() + 3600
    while d.shell("getprop sys.boot_completed").strip() != "1" \
            or ": found" not in d.shell("service check activity"):
        if time.time() > end:
            raise Failure("the emulator did not boot")
        time.sleep(10)
    for setting in ["global window_animation_scale 0", "global transition_animation_scale 0",
                    "global animator_duration_scale 0", "secure immersive_mode_confirmations confirmed",
                    "system screen_off_timeout 1800000"]:
        d.shell(f"settings put {setting}")
    d.shell("svc power stayon true; wm dismiss-keyguard; input keyevent 82")
    # services that spin on an emulator without hardware acceleration (not
    # com.android.phone: it then crashes in a loop)
    for package in ["com.android.bluetooth", "com.android.cellbroadcastreceiver.module"]:
        d.shell(f"pm disable-user --user 0 {package}")
    # "automated test device" images draw nothing, which makes screenshots black
    d.shell("setprop debug.hwui.drawing_enabled true; am force-stop " + PACKAGE)
    print("    sdk", d.shell("getprop ro.build.version.sdk").strip(),
          "page size", d.shell("getconf PAGE_SIZE").strip(), d.shell("getenforce").strip())


def step_install(d, args):
    d.adb("uninstall", PACKAGE)
    d.debuggable = None
    out = d.adb("install", "-g", args.apk, timeout=1200)
    if "Success" not in out:
        raise Failure(out)
    d.shell(f"cmd package compile -m speed -f {PACKAGE}", timeout=1800)
    d.adb("logcat", "-G", "16M")
    d.adb("logcat", "-c")


def step_start(d, args):
    d.start()
    d.screenshot("01-device")
    d.tap("Terminal")
    since = len(d.client_log())
    d.screenshot("02-terminal")
    d.wait_unpacked()
    # the client keeps command listings out of its log: read the screen
    d.type_command("help")
    d.wait_for("{ Smart card", timeout=600, exact=False)
    d.wait_idle()
    d.screenshot("03-help")
    procs = d.processes()
    client = [p for p in procs if "libpm3.so" in p[2] and "libpm3pty.so" not in p[2].split()[0]]
    launcher = [p for p in procs if p[2].split()[0].endswith("libpm3pty.so")]
    if not client or not launcher:
        raise Failure(f"client or launcher not running: {procs}")
    exe = d.app(f"readlink /proc/{client[0][0]}/exe").strip()
    tty = d.app(f"readlink /proc/{client[0][0]}/fd/0").strip()
    if not (exe.startswith("/data/app/") and exe.endswith("/lib/x86_64/libpm3.so")):
        raise Failure(f"the client runs from {exe!r}")
    if not tty.startswith("/dev/pts/"):
        raise Failure(f"the client's stdin is {tty!r}, not a pseudo terminal")
    print(f"    client {exe}\n    stdin {tty}")
    for path in ["files/pm3/share/dictionaries/mfc_default_keys.dic", "files/pm3/python/lib/python311.zip",
                 "files/pm3/commands.json", "files/pm3/bin/mfkey32v2"]:
        if d.app(f"ls {path}").strip() != path:
            raise Failure(f"{path} was not unpacked")


OFFLINE = [
    ("wiegand", "wiegand decode --raw 2006ec0c86", r"(FC|Facility)\D+\d+"),
    ("analyse", "analyse lcr -d 04008064BA", r"Target\W.*BA|Final LRC|LRC"),
    ("crc", "analyse crc -d 010203040506", r"CRC"),
    ("load", "data load -f lf_ATA5577_em410x.pm3", r"loaded\D+\d+\D+samples"),
    ("demod", "lf em 410x demod", r"EM 410x(?: XL)? ID\s+[0-9A-F]{10}"),
    ("hid", "data load -f lf_ATA5577_hid.pm3; lf hid demod", r"raw:\s*[0-9a-fA-F]{8,}"),
    ("trace", "trace load -f hf_14a_mfu.trace", r"loaded|Recorded activity"),
    ("tracelist", "trace list -1 -t 14a", r"REQA|WUPA|ANTICOLL"),
]


def step_offline(d, args):
    for name, command, pattern in OFFLINE:
        d.run(command, pattern, shot=f"10-{name}")
        print(f"    ok  {command}")


def step_plot(d, args):
    d.run("data load -f lf_ATA5577_em410x.pm3", r"samples")
    d.run("data plot", r"data plot")
    d.terminal()
    if d.find("Plot"):
        d.tap("Plot")
    d.wait_for("LF", timeout=120, exact=False)
    time.sleep(5)
    d.screenshot("20-plot")


LUA = """local cmds = require('commands')
print('LUA-OK ' .. _VERSION)
core.console('wiegand decode --raw 2006ec0c86')
"""
PY = """import ctypes, hashlib, ssl, sqlite3, subprocess, sys, zlib, lzma, bz2
import bitarray, cffi
from Cryptodome.Cipher import AES
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
import pm3
a = AES.new(bytes(16), AES.MODE_ECB).encrypt(bytes(16))
b = Cipher(algorithms.AES(bytes(16)), modes.ECB()).encryptor().update(bytes(16))
assert a == b
p = pm3.pm3()
p.console('wiegand decode --raw 2006ec0c86', capture=False)
print(subprocess.run('mfkey64', capture_output=True, text=True, shell=True).stdout[:60])
print('PY-OK', sys.version.split()[0], a.hex()[:8], ssl.OPENSSL_VERSION.split()[1])
"""
CMD = """rem CMD-OK begins
wiegand decode --raw 2006ec0c86
rem CMD-OK ends
"""


def step_scripts(d, args):
    d.push_user_file("luascripts/pocket_test.lua", LUA)
    d.push_user_file("pyscripts/pocket_test.py", PY)
    d.push_user_file("cmdscripts/pocket_test.cmd", CMD)
    d.run("script list", r"pocket_test", shot="30-script-list")
    d.run("script run pocket_test.lua", r"LUA-OK", shot="31-lua")
    d.run("script run data_hex_crc -d 010203040506070809", r"(?i)crc", shot="32-lua-bundled")
    d.run("script run pocket_test.py", r"PY-OK", shot="33-python")
    d.run("script run parity.py", r"(?i)finished|parity|usage", shot="34-python-bundled")
    d.run("script run pocket_test.cmd", r"CMD-OK ends", shot="35-cmd")


def step_tools(d, args):
    """Every bundled host tool must at least load and run in the app's SELinux domain."""
    tools = d.app("ls files/pm3/bin").split()
    tools = [t for t in tools if t not in ("pm3", "proxmark3", "dir")]
    if len(tools) < 25:
        raise Failure(f"only {len(tools)} tools linked: {tools}")
    loop = ("for t in " + " ".join(tools) + "; do timeout 20 $t </dev/null >o.txt 2>&1; "
            "echo TOOL $t $?; head -c 300 o.txt; echo; done >tools.txt 2>&1; rm o.txt; echo TOOLS-DONE\n")
    d.push_user_file("tools.sh", loop)
    since = len(d.client_log())
    d.type_command("!sh tools.sh")
    d.wait_log(r"sh tools.sh", since)
    end = time.time() + 1500
    while True:
        out = d.app(f"cat {HOME}/tools.txt 2>/dev/null")
        if len(re.findall(r"^TOOL ", out, re.M)) == len(tools) and not d.find("Stop command"):
            break
        if time.time() > end:
            raise Failure(f"the tools did not finish:\n{out[-2000:]}")
        time.sleep(10)
    (d.out / "tools.txt").write_text(out)
    bad = [line for line in out.splitlines()
           if re.search(r"CANNOT LINK|not found|Permission denied|can't execute|Exec format|inaccessible", line)]
    # 124 is timeout(1), 126/127 could not execute, above 128 a signal
    codes = {name: int(code) for name, code in re.findall(r"^TOOL (\S+) (\d+)$", out, re.M)}
    crashed = {n: c for n, c in codes.items() if c in (126, 127) or (c > 128 and c != 255)}
    if bad or crashed:
        raise Failure(f"tools failed: {crashed} {bad[:10]}")
    # one real job: mfkey64 on the sample of its own usage text
    d.run("!mfkey64 9c599b32 82a4166c a1e458ce 6eea41e0 5cadf439 > k.txt", r"mfkey64")
    key = d.app(f"cat {HOME}/k.txt")
    if "ffffffffffff" not in key.lower():
        raise Failure(f"mfkey64 did not find the key:\n{key}")
    print(f"    {len(tools)} tools run")


def step_tcp(d, args):
    server = fake_pm3.listen(argparse.Namespace(tcp=TCP_PORT, socket=None))
    requests = []

    def accept():
        while True:
            try:
                conn, _ = server.accept()
            except OSError:
                return
            requests.append(time.time())
            threading.Thread(target=fake_pm3.serve, args=(conn, False), daemon=True).start()

    threading.Thread(target=accept, daemon=True).start()
    try:
        d.tap("Terminal")
        d.tap("Connect")
        d.wait_for("Wi-Fi / TCP")
        d.tap("Wi-Fi / TCP")
        for label, value in (("Host or IP address", "10.0.2.2"), ("TCP port", str(TCP_PORT))):
            fields = [n for n in d.dump() if n.cls.endswith("EditText")]
            field = fields[0 if label.startswith("Host") else 1]
            d.tap_at(*field.center)
            d.shell("input keyevent KEYCODE_MOVE_END " + "67 " * 24)
            d.shell(f"input text {value}")
        d.back()  # hide the keyboard
        since = len(d.client_log())
        d.tap("Connect over TCP")
        d.wait_log(r"(?i)capabilit|Communicating|firmware|\[ ?Proxmark3", since)
        d.wait_for("Disconnect", timeout=300)
        d.screenshot("40-connected")
        d.run("hw ping", r"Ping response\s*received|received.*ms", shot="41-ping")
        d.run("hw tune", r"125\.00 kHz.*V|LF antenna", shot="42-tune")
        d.run("hw version", r"Iceman/fake", shot="43-version")
        d.tap("Device")
        time.sleep(3)
        d.screenshot("44-device-connected")
        d.tap("Terminal")
        d.tap("Disconnect")
        d.wait_for("Connect", timeout=300)
        d.screenshot("45-disconnected")
        d.tap("Connect")
        d.wait_for("Wi-Fi / TCP")
        d.tap("Wi-Fi / TCP")
        d.tap("Connect over TCP")
        d.wait_for("Disconnect", timeout=300)
        d.run("hw ping", r"Ping response\s*received|received.*ms", shot="46-reconnected")
        d.tap("Disconnect")
        d.wait_for("Connect", timeout=300)
        print(f"    {len(requests)} connections to the simulated reader")
    finally:
        server.close()


SLOW_LUA = """print('SLOW-START')
local i = 0
while true do
    i = i + 1
    core.console('rem tick ' .. i)
    core.console('msleep -t 1000')
end
"""
SLOW_PY = """import time
print('SLOWPY-START', flush=True)
while True:
    time.sleep(1)
    print('tick', flush=True)
"""


def step_stop(d, args):
    d.push_user_file("luascripts/pocket_slow.lua", SLOW_LUA)
    d.push_user_file("pyscripts/pocket_slow.py", SLOW_PY)
    for name, command, started in [("msleep", "msleep -t 600000", r"msleep"),
                                   ("lua", "script run pocket_slow.lua", r"SLOW-START"),
                                   ("python", "script run pocket_slow.py", r"SLOWPY-START"),
                                   ("shell", "!sleep 600", r"sleep 600")]:
        since = len(d.client_log())
        d.type_command(command)
        d.wait_log(started, since)
        d.wait_for("Stop command")
        d.screenshot(f"50-{name}-running")
        d.tap("Stop command")
        d.wait_idle(timeout=300)
        d.screenshot(f"51-{name}-stopped")
        d.run("rem alive-" + name, rf"alive-{name}")
        print(f"    ok  stopped {command}")


def step_lifecycle(d, args):
    d.run("rem before-rotation", r"before-rotation")
    pid = d.pid()
    client = [p[0] for p in d.processes() if p[2].split()[0].endswith("libpm3.so")]
    d.shell("settings put system accelerometer_rotation 0")
    for rotation, name in ((1, "60-landscape"), (0, "61-portrait")):
        d.shell(f"settings put system user_rotation {rotation}")
        time.sleep(15)
        d.wait_for("Run command", timeout=300)
        d.screenshot(name)
    d.shell("input keyevent 3")
    time.sleep(20)
    d.screenshot("62-home")
    d.shell(f"am start -W -n {ACTIVITY}")
    d.wait_for("Run command", timeout=300)
    d.screenshot("63-foreground")
    d.run("rem after-resume", r"after-resume")
    now = [p[0] for p in d.processes() if p[2].split()[0].endswith("libpm3.so")]
    if d.pid() != pid or now != client:
        raise Failure(f"the app or client restarted: {pid} {client} -> {d.pid()} {now}")
    # a running command across rotation and the background
    d.type_command("msleep -t 600000")
    d.wait_for("Stop command")
    d.shell("settings put system user_rotation 1")
    time.sleep(15)
    d.shell("input keyevent 3")
    time.sleep(10)
    d.shell(f"am start -W -n {ACTIVITY}")
    d.wait_for("Stop command", timeout=300)
    d.shell("settings put system user_rotation 0")
    time.sleep(15)
    d.tap("Stop command")
    d.wait_idle()
    # process death: the system kills the backgrounded app, then it comes back
    d.shell("input keyevent 3")
    time.sleep(10)
    d.shell(f"am kill {PACKAGE}")
    time.sleep(5)
    d.start()
    d.terminal()
    d.run("rem after-kill", r"after-kill", shot="64-after-kill")


def tap_chip(d, label, shot):
    """Chips sit in a horizontally scrolling row; bring the chip into view first."""
    row_y = None
    for _ in range(8):
        nodes = d.dump()
        node = d.find(label, nodes)
        anchor = d.find("Guided", nodes) or d.find("Vault", nodes) or d.find("Phone NFC", nodes)
        if anchor:
            row_y = anchor.center[1]
        if node:
            d.tap_at(*node.center)
            time.sleep(3)
            d.screenshot(shot)
            return
        if row_y is None:
            row_y = next((n.center[1] for n in nodes if n.text in ("HF / NFC", "LF / T55xx", "Hardware")), None)
        d.swipe_row(row_y or 400)
    raise Failure(f"no chip '{label}'")


def alive(d, what):
    nodes = d.dump()
    if not any(n.package == PACKAGE for n in nodes):
        d.screenshot("crash")
        raise Failure(f"the app is gone after opening {what}")
    return nodes


def step_screens(d, args):
    d.stop()
    d.start()
    pid = d.pid()
    d.tap("Tools")
    for i, category in enumerate(["Guided", "Phone NFC", "HF / NFC", "LF / T55xx", "Trace & Scripts",
                                  "Hardware", "Vault"]):
        tap_chip(d, category, f"70-tools-{i}")
        alive(d, category)
    d.tap("Key Dictionaries")
    time.sleep(3)
    alive(d, "Key Dictionaries")
    d.screenshot("70-tools-dictionaries")
    for name, label in (("71-history", "History"), ("72-device", "Device")):
        d.tap(label)
        time.sleep(3)
        alive(d, label)
        d.screenshot(name)
    d.tap("Guide")
    time.sleep(3)
    alive(d, "Guide")
    d.screenshot("73-guide")
    d.tap("Back")
    d.tap("Settings")
    time.sleep(3)
    alive(d, "Settings")
    d.screenshot("74-settings")
    d.back()
    d.tap("Connect device")
    d.wait_for("Connect Proxmark")
    for i, tab in enumerate(["Blue Shark", "USB OTG", "BLE (PM5)", "Wi-Fi / TCP"]):
        d.tap(tab)
        time.sleep(3)
        alive(d, tab)
        d.screenshot(f"75-picker-{i}")
    d.back()
    time.sleep(3)
    if d.find("Connect Proxmark"):
        d.back()
    d.tap("Explore in 3D")
    time.sleep(30)
    alive(d, "the 3D viewer")
    d.screenshot("76-viewer")
    d.back()
    d.tap("Field")
    time.sleep(3)
    alive(d, "Field mode")
    d.screenshot("77-field")
    d.back()
    d.wait_for("Terminal")
    if d.pid() != pid:
        raise Failure("the app restarted while opening screens")


BAD_LOG = [
    r"CANNOT LINK EXECUTABLE", r"dlopen failed", r"UnsatisfiedLinkError", r"cannot locate symbol",
    r"error=13", r"error=2,", r"Cannot run program", r"Exec format error",
    r"avc:\s+denied.*(untrusted_app|dev\.proxmark|libpm3|proxmark3)",
    r"FATAL EXCEPTION", r"ANR in dev\.proxmark", r"Fatal signal .*(libpm3|proxmark|mfkey|nested|ht2)",
    r">>> .*(dev\.proxmark|libpm3).* <<<",
]


def step_logcat(d, args):
    log = d.adb("logcat", "-d", "-v", "time", timeout=900)
    (d.out / "logcat.txt").write_text(log)
    bad = [line for line in log.splitlines() if any(re.search(p, line) for p in BAD_LOG)]
    mine = [line for line in log.splitlines() if "avc:" in line and "untrusted_app" in line]
    print(f"    {len(log.splitlines())} lines, {len(mine)} SELinux messages about untrusted apps")
    if bad:
        raise Failure("logcat:\n" + "\n".join(bad[:40]))


STEPS = {
    "prepare": step_prepare, "install": step_install, "start": step_start, "offline": step_offline,
    "plot": step_plot, "scripts": step_scripts, "tools": step_tools, "tcp": step_tcp, "stop": step_stop,
    "lifecycle": step_lifecycle, "screens": step_screens, "logcat": step_logcat,
}


def boot(avd, port, out):
    """Starts the AVD without hardware acceleration, one host thread per guest core."""
    env = dict(os.environ, ANDROID_HOME=str(SDK), ANDROID_I_WANT_MY_TCG="yes")
    command = [str(SDK / "emulator/emulator"), "-avd", avd, "-port", str(port), "-no-window", "-no-audio",
               "-no-boot-anim", "-no-snapshot", "-no-metrics", "-gpu", "swiftshader_indirect"]
    if os.access("/dev/kvm", os.W_OK):
        subprocess.Popen(command, env=env, stdout=(out / "emulator.log").open("w"), stderr=subprocess.STDOUT)
    else:
        command += ["-accel", "off", "-cores", str(min(4, os.cpu_count() or 4)),
                    "-qemu", "-accel", "tcg,thread=multi"]
        subprocess.Popen(command, env=env, stdout=(out / "emulator.log").open("w"), stderr=subprocess.STDOUT)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--apk", type=Path, default=ROOT / "app/build/outputs/apk/debug/app-debug.apk")
    parser.add_argument("--out", type=Path, default=ROOT / "app/build/android-test")
    parser.add_argument("--serial", default="emulator-5554")
    parser.add_argument("--boot", metavar="AVD", help="start this AVD first")
    parser.add_argument("--only", help="comma separated steps: " + ",".join(STEPS))
    args = parser.parse_args()
    device = Device(args.serial, args.out)
    if args.boot:
        boot(args.boot, int(args.serial.rsplit("-", 1)[-1]), args.out)
    names = args.only.split(",") if args.only else list(STEPS)
    failed = []
    for name in names:
        print(f"== {name}", flush=True)
        started = time.time()
        try:
            STEPS[name](device, args)
            print(f"   passed in {time.time() - started:.0f}s", flush=True)
        except Exception as error:  # carry on: one broken screen must not hide the rest
            failed.append(name)
            print(f"   FAILED: {error}", flush=True)
            if not isinstance(error, Failure):
                traceback.print_exc()
            try:
                device.screenshot(f"fail-{name}")
                # leave a usable app for the next step
                device.stop()
                device.start()
            except Exception:
                pass
    print("failed: " + ", ".join(failed) if failed else "all steps passed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
