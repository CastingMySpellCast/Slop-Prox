#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# DRAFT from an audit that was stopped early: not reviewed. Check its results before relying on them.
"""Runs the reader commands of online_cases.py on the Android client and a desktop one, each
against a simulated Proxmark3 of its own, and compares.

    sudo PM3_TEST_SHARED=/data/pm3test-online python3 native/test/online.py \\
        --desktop build-desktop/proxmark3 --python-home /opt/py311

This is differential.py for the commands that talk to a reader: the desktop build, the
directories, the user, the share files and the output normalisation are its Sides.  What
differs:

- every case starts a fresh simulator for each side (pm3sim, in a thread of this process),
  with the case's cards on its antennas: what is written to a card stays on it;
- both clients connect with `hw connect -p socket:NAME`, as the app does;
- both clients run on a pseudo terminal through native/src/pm3pty.c (built for the host
  for the desktop side) with each command typed at its prompt, as the app runs them.
  PM3_APP_MARKERS is then set on the desktop too: the markers tell when the prompt waits,
  and without them the two would differ by the app's own switches.  --pipe feeds the
  commands on stdin instead, both clients as differential.py runs them;
- compared: output, exit status, the files written (working directory and HOME), and
  every command each client sent to its simulator, with the payload.

What differs only because the two take different times is normalised away (TIMING), and
a case which differs is run again alone before it counts (--retry).  With --split the
Android client's replies arrive in pieces, as they can through the app's relay; the Android
build waits for the rest (patch 0005), so nothing may change.
Needs what differential.py needs, and gcc.  --match picks cases by card or command,
--show prints both transcripts, --transcripts keeps them in a directory.
"""

import argparse
import contextlib
import difflib
import itertools
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
import traceback
import types
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import differential  # noqa: E402
import emulate  # noqa: E402
import phone  # noqa: E402
import pm3sim  # noqa: E402, F401
from pm3sim import core  # noqa: E402
import online_cases  # noqa: E402

PTY_ARGS = ["-n", "-c", "100", "--"]        # as Pm3Runtime starts it
PROMPT_MARKER = b"\x1b]5113;prompt\x07"
PROMPT = "pm3 --> "
ENTER = re.compile(r"<enter ([\d.]+)>")
# OSC sequences, ended by BEL (the app's markers) or ST (hyperlinks); differential's ANSI
# pattern only knows BEL and would take a hyperlink and all that follows it
OSC = re.compile(r"\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)")
TYPE = re.compile(r"<type (.*)>")
# (pattern, replacement): what the two builds say about themselves, and the desktop's lack
# of the app's windows
EXPECTED = [
    (r"(?m)^(\s+Client\.\.\.\. ).*$", r"\1<version>"),
    (r"(?m)^  Iceman/\S+.*? [0-9a-f]{9}$", "  <version>"),
    (r"(?m)^(  (?:Compiler|Platform)\.+ ).*$", r"\1<toolchain>"),
    (r"(Python script support\.+ present \( )[\d.]+", r"\1N"),
    (r"(?m)^No GUI in this build!\n", ""),
    # hardnested names the processor's instructions, measures them and estimates from that
    (r"(Start using \d+ threads and )\S+( SIMD core)", r"\1N\2"),
    (r"(Brute force benchmark: )[^|]*?(?=\s*\|)", r"\1N"),
    (r"(?m)^\[=\] +\d+ (\| +\d+ \|.*\|)[^|\n]*$", r"[=] N \1 N"),
    # where <Enter> fell in the output depends on how far the command had got
    (r"(?m)^### <Enter>\n", ""),
    # the spinner of a progress line turns with time
    (r"(?m)^\[[\\|/-]\] (?=Received|Searching)", "[*] "),
    # the padding in hardnested's table follows the length of the names and numbers above
    (r"(?m)(?<=\[=\] N ).*$", lambda m: re.sub(" +", " ", m[0])),
    # Lua shortens a script's path from the front, by an amount which depends on its length
    (r"\.\.\.[^\s:']*?(?=(?:share/)?(?:luascripts|lualibs)/)(?:share/)?", "$SHARE/"),
]
# readings of a tuning loop: the last one shown depends on how often it went round
READINGS = [(r"\d+ mV / *\d+ V / *\d+ Vmax", "N mV / N V / N Vmax")]
# (pattern, replacement): output which depends on how long things took
TIMING = [
    (r"(?<=[\[(])\d+(?= ms[\])])", "N"),
    (r"\( *\d+ ms *\)", "( N ms )"),
    (r"(?i)(time[^\n]{0,40}?[ :]) *\d+(\.\d+)? ?(?=(ms|sec|seconds|s)\b)", r"\1N "),
    (r"\b\d+(\.\d+)?(?= (seconds|sec)\b)", "N"),
    (r"\b(in|after|took) \d+(\.\d+)? ?(?=(ms|s)\b)", r"\1 N "),
]


def collapse(lines, longest=16):
    """Blocks of lines which repeat at once, once: a continuous mode shows the same card as
    often as it gets round to it."""
    out = []
    for line in lines:
        out.append(line)
        for size in range(1, longest + 1):
            if len(out) >= 2 * size and out[-size:] == out[-2 * size:-size]:
                del out[-size:]
                break
    return out


# -- the simulator ----------------------------------------------------------------
def unread(cmd, data):
    """Blanks what the client leaves uninitialised in a payload and the firmware does not read:
    stack bytes, which happen to be zero on one machine and not on the other."""
    blank = []
    if cmd == core.C.get("CMD_HF_MIFARE_SIMULATE"):
        # mf_sim_t: the UID bytes past the UID's length, all of them when the UID is the emulator's
        field = int.from_bytes(data[:2], "little") & core.C["FLAG_MASK_UID"]
        length = {core.C["FLAG_4B_UID_IN_DATA"]: 4, core.C["FLAG_7B_UID_IN_DATA"]: 7,
                  core.C["FLAG_10B_UID_IN_DATA"]: 10}.get(field, 0)
        blank = [(3 + length, 13)]
    elif cmd == core.C.get("CMD_HF_ISO15693_WRITE_AFI") and len(data) == 15:
        # iso15_write_afi_t: password and UID, unless use_pwd and use_uid say they count
        blank = ([(0, 4)] if not data[4] else []) + ([(5, 13)] if not data[13] else [])
    elif cmd == core.C.get("CMD_LF_HID_SIMULATE") and len(data) == 15:
        blank = [(13, 15)]                  # lf_hidsim_t: Q5 and EM, for cloning only
    data = bytearray(data)
    for start, end in blank:
        data[start:end] = bytes(len(data[start:end]))
    return bytes(data)


class Reader(core.Device):
    """A simulated Proxmark3 which keeps what the client sends it."""

    def __init__(self, hf, lf):
        super().__init__(hf=core.CARDS[hf]() if hf else None, lf=core.CARDS[lf]() if lf else None, log=False)
        self.sent = []
        self.unhandled = set()

    def record(self, packet):
        super().record(packet)
        self.sent.append((packet.cmd, packet.ng, tuple(packet.args), bytes(packet.data)))
        if packet.cmd not in core.HANDLERS and packet.cmd != core.C["CMD_HARDWARE_RESET"]:
            self.unhandled.add(core.CMD_NAMES.get(packet.cmd, hex(packet.cmd)))

    def wire(self, polling):
        """What was sent, one command a line.  polling: repeated rounds count once."""
        lines = []
        for cmd, ng, args, data in self.sent:
            line = core.CMD_NAMES.get(cmd, hex(cmd))
            if not ng:
                line += "".join(f" 0x{a:x}" for a in args)
            lines.append(f"{line} [{len(data)}] {unread(cmd, data).hex()}")
        return "\n".join(collapse(lines) if polling else lines)


class Pieces:
    """A connection which delivers every reply in two pieces, a moment apart, as a relayed
    link may; the app's own USB and Bluetooth relay sits between the reader and its client."""

    def __init__(self, connection):
        self.connection = connection

    def sendall(self, data):
        self.connection.sendall(data[:len(data) // 3 or 1])
        time.sleep(0.02)
        self.connection.sendall(data[len(data) // 3 or 1:])

    def __getattr__(self, name):
        return getattr(self.connection, name)


class Simulator:
    """A fresh Reader on an abstract socket of its own, served by a thread."""
    numbers = itertools.count()

    def __init__(self, hf, lf, pieces=False):
        self.pieces = pieces
        self.reader = Reader(hf, lf)
        self.name = f"pm3online-{os.getpid()}-{next(self.numbers)}"
        self.server = socket.socket(socket.AF_UNIX)
        self.server.bind("\0" + self.name)
        self.server.listen(4)
        self.server.settimeout(0.1)
        self.connection = None
        self.done = threading.Event()
        self.thread = threading.Thread(target=self.serve, daemon=True)
        self.thread.start()

    def serve(self):
        while not self.done.is_set():
            try:
                connection, _ = self.server.accept()
            except TimeoutError:
                continue
            except OSError:
                break
            connection.settimeout(None)
            self.connection = connection
            # one client at a time, like the USB port
            core.serve(self.reader, Pieces(connection) if self.pieces else connection)

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.done.set()
        if self.connection is not None:
            with contextlib.suppress(OSError):
                self.connection.shutdown(socket.SHUT_RDWR)
        self.thread.join(10)
        self.server.close()


# -- the clients ------------------------------------------------------------------
def children(pid):
    try:
        return [int(p) for p in Path(f"/proc/{pid}/task/{pid}/children").read_text().split()]
    except OSError:
        return []


class Terminal:
    """A client on pm3pty, which gets its commands typed at the prompt."""

    def __init__(self, popen_arguments):
        self.process = subprocess.Popen(**popen_arguments, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                        stderr=subprocess.PIPE, bufsize=0)
        self.output = bytearray()
        self.lock = threading.Lock()
        self.changed = time.monotonic()
        self.typed = 0       # length of the output when the last line was typed
        self.readers = [threading.Thread(target=self.read, args=(s,), daemon=True)
                        for s in (self.process.stdout, self.process.stderr)]
        for reader in self.readers:
            reader.start()

    def read(self, stream):
        while chunk := stream.read(65536):
            with self.lock:
                self.output += chunk
                self.changed = time.monotonic()

    def quiet(self, seconds):
        return time.monotonic() - self.changed > seconds

    def at_prompt(self):
        """Whether the client asked for input since the last line typed."""
        with self.lock:
            return self.output.find(PROMPT_MARKER, self.typed) >= 0 and self.quiet(0.05)

    def type(self, line, shown):
        with self.lock:
            self.output += f"### {shown}\n".encode()      # the terminal does not echo
            self.typed = len(self.output)
            self.changed = time.monotonic()
        with contextlib.suppress(BrokenPipeError):
            self.process.stdin.write(f"{line}\n".encode())

    def text(self):
        with self.lock:
            return OSC.sub("", self.output.decode(errors="replace"))

    def run(self, steps, timeout):
        """Types the steps; returns (output, exit status)."""
        deadline = time.monotonic() + timeout

        def wait(condition):
            while not condition():
                if self.process.poll() is not None:
                    return False
                if time.monotonic() > deadline:
                    raise subprocess.TimeoutExpired(steps, timeout, output=self.text())
                time.sleep(0.02)
            return True

        try:
            for step in steps:
                if match := ENTER.fullmatch(step):
                    until = time.monotonic() + float(match[1])
                    wait(lambda: time.monotonic() > until)
                    if not self.at_prompt():        # a command which ended by itself needs none
                        self.type("", "<Enter>")
                elif match := TYPE.fullmatch(step):
                    wait(lambda: self.quiet(1.0))
                    self.type(match[1], f"<typed {match[1]}>")
                elif wait(self.at_prompt):
                    self.type(step, step)
                else:
                    break
            wait(lambda: self.process.poll() is not None)
        finally:
            self.close()
        return self.text(), self.process.returncode

    def close(self):
        if self.process.poll() is None:
            clients = children(self.process.pid)
            self.process.terminate()                 # pm3pty passes it on to the client
            try:
                self.process.wait(3)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait()
            for pid in clients:
                with contextlib.suppress(ProcessLookupError):
                    os.kill(pid, signal.SIGKILL)
        for reader in self.readers:
            reader.join(5)
        for stream in (self.process.stdin, self.process.stdout, self.process.stderr):
            stream.close()


class Online(differential.Sides):
    """differential.Sides, with its two clients started our way."""

    def __init__(self, args):
        # a directory of this run's own: Sides empties it, other runs keep theirs
        differential.BASE = phone.SHARED / f"online-{os.getpid()}"
        super().__init__(args)
        self.tty = not args.pipe
        self.pty = differential.BASE / "pm3pty"
        subprocess.run(["gcc", "-O2", "-Wall", "-o", str(self.pty), str(emulate.ROOT / "native/src/pm3pty.c")],
                       check=True)
        for name, text in online_cases.PROBES.items():
            (differential.BASE / "share" / name).write_text(text)
        self.partial = threading.local()
        # Sides.run prepares the directories and environment, these two start the processes
        self.device.run = self.run_android
        differential.subprocess = types.SimpleNamespace(run=self.run_desktop, TimeoutExpired=subprocess.TimeoutExpired)

    def run_android(self, args=(), stdin=None, timeout=None, cwd=None, env=None):
        env = dict(env or {})
        if self.tty:
            env["TERM"] = "xterm-256color"              # as the app sets it
            arguments = self.device.popen_arguments("libpm3pty.so", [*PTY_ARGS, self.device.program("libpm3.so")],
                                                    cwd, env)
        else:
            arguments = self.device.popen_arguments("libpm3.so", list(args), cwd, env)
        return self.start(arguments, stdin, timeout)

    def run_desktop(self, command, input=None, timeout=None, cwd=None, env=None, user=None, group=None,
                    extra_groups=None, **_):
        env = dict(env)
        if self.tty:
            env.update(TERM="xterm-256color", PM3_APP_MARKERS="1")
            command = [str(self.pty), *PTY_ARGS, *command]
        arguments = {"args": command, "env": env, "cwd": cwd, "user": user, "group": group,
                     "extra_groups": extra_groups}
        return self.start(arguments, input, timeout)

    def start(self, arguments, text, timeout):
        steps = text.splitlines()
        try:
            if self.tty:
                output, status = Terminal(arguments).run(steps, timeout)
                return subprocess.CompletedProcess(arguments["args"], status, output, "")
            # through a pipe an empty line is <Enter>, whenever the command looks for it
            lines = ["" if ENTER.fullmatch(s) else TYPE.sub(r"\1", s) for s in steps]
            result = subprocess.run(**arguments, input="".join(f"{line}\n" for line in lines), capture_output=True,
                                    text=True, errors="replace", timeout=timeout)
            result.stdout, result.stderr = OSC.sub("", result.stdout), OSC.sub("", result.stderr)
            return result
        except subprocess.TimeoutExpired as expired:
            partial = expired.output or ""
            self.partial.output = partial if isinstance(partial, str) else partial.decode(errors="replace")
            raise


# -- comparing --------------------------------------------------------------------
def tidy(output, port, polling):
    """Makes what two terminals show comparable."""
    output = output.replace(port, "$PORT").replace("\r\n", "\n")
    lines = []
    for line in output.split("\n"):
        if "\r" in line:        # a line written over and over: what stays visible
            line = next((part for part in reversed(line.split("\r")) if part.strip()), "")
        lines.append(line.replace("\b", ""))
    output = "\n".join(lines)
    for pattern, replacement in EXPECTED + TIMING + (READINGS if polling else []):
        output = re.sub(pattern, replacement, output)
    if polling:
        output = "\n".join(collapse(output.split("\n")))
    # what `hw connect` says is the same everywhere or an app marker's doing, cut it
    prompts = [m.start() for m in re.finditer(re.escape(PROMPT), output)]
    if len(prompts) > 1 and "Communicating with PM3" in output[:prompts[1]]:
        output = output[output.rfind("\n", 0, prompts[1]) + 1:]
    return output.rstrip()


def text_diff(a, b, limit, context=3):
    lines = list(difflib.unified_diff(a.splitlines(), b.splitlines(), "desktop", "android", lineterm="", n=context))
    lines = [line if len(line) < 400 else line[:400] + "..." for line in lines]
    return "\n".join(lines[:limit]) + (f"\n... {len(lines) - limit} more diff lines" if len(lines) > limit else "")


def file_diff(number, name):
    def content(side):
        folder = "home" if name.startswith("$HOME/") else "run"
        path = differential.BASE / folder / side / str(number) / name.removeprefix("$HOME/")
        data = path.read_bytes() if path.is_file() else b""
        try:
            return data.decode()
        except UnicodeDecodeError:
            return "\n".join(f"{i:06x} {data[i:i + 16].hex(' ')}" for i in range(0, len(data), 16))

    return f"--- {name}\n" + text_diff(content("desktop"), content("android"), 20, 1)


def compare(sides, number, case, args):
    hf, lf, steps = case
    title = f"=== {number} [{hf or '-'}/{lf or '-'}] {' ; '.join(steps)}"
    polling = any(ENTER.fullmatch(step) for step in steps)
    results = {}
    for side in ("desktop", "android"):
        sides.partial.output = ""
        with Simulator(hf, lf, args.split and side == "android") as sim:
            output, files, status = sides.run(side, number, [f"hw connect -p socket:{sim.name}", *steps],
                                              args.timeout)
        if output == "TIMEOUT":
            output += "\n" + sides.normalise(side, number, sides.partial.output)
        output, wire = tidy(output, sim.name, polling), sim.reader.wire(polling)
        for case_pattern, noise in online_cases.NOISE:
            if re.search(case_pattern, title):
                for pattern, replacement in noise:
                    output, wire = re.sub(pattern, replacement, output), re.sub(pattern, replacement, wire)
        results[side] = types.SimpleNamespace(output=output, files=files, status=status, wire=wire,
                                              unhandled=sim.reader.unhandled,
                                              connected="CMD_CAPABILITIES" in sim.reader.wire(True))
    a, b = results["desktop"], results["android"]
    if args.transcripts:
        for side, result in results.items():
            (args.transcripts / f"{number}-{side}.txt").write_text(
                f"{title}\nstatus {result.status}\nfiles {result.files}\n{result.output}\n\n--- sent\n{result.wire}\n")
    parts = []
    if not (a.connected and b.connected):
        parts.append(f"not connected: desktop {a.connected}, android {b.connected}")
    if "TIMEOUT" in (a.output[:7], b.output[:7]):
        parts.append(f"timeout: desktop {a.output[:7] == 'TIMEOUT'}, android {b.output[:7] == 'TIMEOUT'}")
    if a.status != b.status:
        parts.append(f"exit status: desktop {a.status}, android {b.status}")
    if a.files != b.files:
        parts.append(f"files: desktop {a.files}\n       android {b.files}")
        parts += [file_diff(number, name) for name in sorted(set(a.files) | set(b.files))
                  if a.files.get(name) != b.files.get(name)][:4]
    if a.output != b.output:
        parts.append(text_diff(a.output, b.output, 40))
    if a.wire != b.wire:
        parts.append("sent to the reader:\n" + text_diff(a.wire, b.wire, 30, 2))
    if args.show:
        print(f"{title}\n--- desktop (status {a.status}, files {sorted(a.files)})\n{a.output}\n"
              f"--- android (status {b.status}, files {sorted(b.files)})\n{b.output}", flush=True)
    return ("\n".join([title, *parts]) if parts else None), a.unhandled | b.unhandled


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--abi", default="arm64-v8a", choices=emulate.IMAGES)
    parser.add_argument("--out", type=Path, default=emulate.ROOT / "app/build/pm3")
    parser.add_argument("--desktop", type=Path, required=True, help="the desktop proxmark3 binary")
    parser.add_argument("--pythonpath", help="where the desktop finds the scripts' Python modules")
    parser.add_argument("--python-home", type=Path,
                        help="the CPython the desktop client embeds, when not the system's (best: the app's 3.11)")
    parser.add_argument("--jobs", type=int, default=os.cpu_count() or 4)
    parser.add_argument("--retry", type=int, default=1,
                        help="run the cases that differ again this often, one at a time, to tell timing from fault")
    parser.add_argument("--timeout", type=int, default=120, help="seconds for one client of a case")
    parser.add_argument("--pipe", action="store_true", help="commands on stdin instead of typed on a terminal")
    parser.add_argument("--match", help="only cases whose title (cards and commands) matches this")
    parser.add_argument("--show", action="store_true", help="print both transcripts of every case run")
    parser.add_argument("--transcripts", type=Path, help="keep every transcript in this directory")
    parser.add_argument("--report", type=Path, help="write the differences here")
    parser.add_argument("--keep", action="store_true", help="keep the run's directory")
    parser.add_argument("--split", action="store_true",
                        help="the Android side's replies arrive in pieces, the desktop's whole, as over USB")
    args = parser.parse_args()
    os.environ.setdefault("PM3SIM_BUTTON", "20")    # when nothing else ends a simulation
    if args.transcripts:
        args.transcripts.mkdir(parents=True, exist_ok=True)
    sides = Online(args)

    todo = list(enumerate(online_cases.CASES))
    if args.match:
        todo = [(n, c) for n, c in todo if re.search(args.match, f"[{c[0] or '-'}/{c[1] or '-'}] {' ; '.join(c[2])}")]

    def attempt(item):
        try:
            return compare(sides, item[0], item[1], args)
        except Exception:       # one broken case does not end the run
            return f"=== {item[0]} {item[1]}\n{traceback.format_exc()}", set()

    started = time.monotonic()
    with ThreadPoolExecutor(max_workers=args.jobs) as pool:
        results = list(pool.map(attempt, todo))
    unhandled = set().union(*(u for _, u in results))
    differing = [(item, d) for item, (d, _) in zip(todo, results) if d]
    flaky = []
    for _ in range(args.retry):
        again = []
        for item, first in differing:
            difference, _unhandled = attempt(item)
            if difference:
                again.append((item, difference))
            else:
                flaky.append(first)
        differing = again

    known = []
    for item, difference in differing:
        title = difference.split("\n", 1)[0]
        known += [(item, f"{difference}\n--- known: {why}") for pattern, why in online_cases.KNOWN
                  if re.search(pattern, title)][:1]
    differing = [(item, d) for item, d in differing if item not in [k for k, _ in known]]

    report = "\n\n".join(d for _, d in differing)
    if known:
        report += "\n\n##### not Android's doing\n\n" + "\n\n".join(d for _, d in known)
    if flaky:
        report += "\n\n##### differed once, the same when run again alone\n\n" + "\n\n".join(flaky)
    if args.report:
        args.report.write_text(report + "\n")
    else:
        print(report)
    print(f"device commands the simulator does not answer: {sorted(unhandled) or 'none'}")
    print(f"{len(todo)} cases: {len(differing)} differ, {len(known)} differ for known reasons of their own, "
          f"{len(flaky)} differed once, {time.monotonic() - started:.0f} s")
    if not args.keep:
        shutil.rmtree(differential.BASE, ignore_errors=True)


if __name__ == "__main__":
    main()
