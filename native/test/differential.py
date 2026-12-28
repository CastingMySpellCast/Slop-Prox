#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Runs the same commands on the Android client and a desktop one and compares.

    python3 native/test/differential.py --desktop build-desktop/proxmark3

The desktop client is built from the same patched sources (app/build/pm3/work/src):

    cmake -S app/build/pm3/work/src/client -B build-desktop -DSKIPQT=1 -DSKIPBT=1 \\
        -DSKIPREADLINE=1 -DSKIPLINENOISE=1 -DPLATFORM=PM3RDV4
    cmake --build build-desktop -j --target proxmark3

The Android client runs with the app's environment (PM3_APP_MARKERS,
PM3_USER_DIR); the files it and the desktop client write are compared too,
wherever they land.

Both run as an unprivileged user (so --pythonpath and --python-home must be\nreadable by it), in a directory of the same name, on the same share files.  Also
compares the whole help text (--fulltext) and lists the offline commands of
doc/commands.json that no case runs.
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
import zipfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import cases  # noqa: E402
import emulate  # noqa: E402
import phone  # noqa: E402

BASE = phone.SHARED / "diff"
ANSI = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)")


class Sides:
    def __init__(self, args):
        self.out = args.out.resolve()
        self.device = phone.Phone(args.abi, self.out)
        shutil.rmtree(BASE, ignore_errors=True)
        shutil.copytree(self.out / "work/src/traces", BASE / "traces")
        with zipfile.ZipFile(self.out / "assets/pm3/share.zip") as z:
            z.extractall(BASE / "share")
        shutil.copy2(args.desktop, BASE / "proxmark3")
        self.device.share_directory()
        self.pythonpath = args.pythonpath
        self.python_home = args.python_home

    def run(self, side, number, commands, timeout):
        """One client in a new directory; returns (output, files it made, status)."""
        work = BASE / "run" / side / str(number)
        shutil.rmtree(work, ignore_errors=True)
        work.mkdir(parents=True)
        home = BASE / "home" / side / str(number)
        shutil.rmtree(home, ignore_errors=True)
        home.mkdir(parents=True)
        for path in (work, home):
            os.chown(path, phone.UID, phone.UID)
        # both clients must print the same paths, so each sees its directory as "here"
        text = "".join(c.replace("{t}", str(BASE / "traces")).replace("{share}", str(BASE / "share")) + "\n" for c in commands) + "quit\n"
        try:
            if side == "android":
                # as the app runs it: its markers on (stripped with the colours below)
                # and the user's files in a directory of their own, here the current one
                result = self.device.run(args=[], stdin=text, timeout=timeout, cwd=str(work),
                                         env={"HOME": str(home), "PM3_USER_DIR": str(work)})
            else:
                env = {"HOME": str(home), "PM3_USER_DIR": str(work), "PM3_SHARE_DIR": str(BASE / "share"),
                       "PATH": os.environ["PATH"],
                       "PYTHONPATH": self.pythonpath or "", "TMPDIR": str(home), "LANG": "C.UTF-8"}
                if self.python_home:
                    env["PYTHONHOME"] = str(self.python_home)
                    env["PATH"] = f"{self.python_home}/bin:{env['PATH']}"
                result = subprocess.run([str(BASE / "proxmark3")], input=text, capture_output=True, text=True,
                                        errors="replace", timeout=timeout, cwd=work, env=env,
                                        user=phone.UID, group=phone.UID, extra_groups=[])
            output, status = result.stdout + result.stderr, result.returncode
        except subprocess.TimeoutExpired:
            output, status = "TIMEOUT", -1
        files = {}
        written = [(p, p.relative_to(work).as_posix()) for p in sorted(work.rglob("*"))]
        # whatever went past the user's directory, save for what every run keeps there
        written += [(p, "$HOME/" + p.relative_to(home).as_posix()) for p in sorted(home.rglob("*"))
                    if not p.name.startswith("preferences.json") and not {"logs", "history.txt"} & set(p.parts)]
        for path, name in written:
            if path.is_file():
                data = path.read_bytes()
                if path.suffix == ".json":
                    data = re.sub(rb'"(Created|FileCreated)": *"[^"]*"', b"", data)
                files[name] = hashlib.sha256(data).hexdigest()[:12]
        return self.normalise(side, number, output), files, status

    def normalise(self, side, number, output, started=None):
        output = ANSI.sub("", output)
        for old, new in [
            (str(BASE / "run" / side / str(number)), "$CWD"),
            (str(BASE / "home" / side / str(number)), "$HOME"),
            (self.device.inside(self.device.share), "$SHARE"),
            (str(BASE / "share"), "$SHARE"),
            ("libpm3.so", "proxmark3"),
        ]:
            output = output.replace(old, new)
        output = mask_now(output, started if started is not None else time.time())
        output = re.sub(r"log_\d{8,14}\.txt", "log_$DATE.txt", output)
        # everything before the first prompt is the start up banner
        start = output.find("pm3 --> ")
        return (output[start:] if start >= 0 else output).rstrip()


def mask_now(output, started):
    """Replaces the times that are the clock's.  Dates decoded from card data stay, to be compared."""
    def one(match):
        try:
            stamp = time.mktime(time.strptime(match[0][:19].replace("T", " "), "%Y-%m-%d %H:%M:%S"))
        except (ValueError, OverflowError):
            return match[0]
        # a day either way covers a client that prints UTC or another zone
        return "$TIME" if abs(stamp - started) < 86400 else match[0]

    return re.sub(r"\d{4}-\d\d-\d\d[T ]\d\d:\d\d:\d\dZ?", one, output)


def verdict(a, b):
    """Whether the two sides' (output, files, status) count as the same."""
    # a command both sides never finished has compared nothing
    return a == b and a[0] != "TIMEOUT"


def first_difference(a, b, context=3, limit=30):
    import difflib
    lines = list(difflib.unified_diff(a.splitlines(), b.splitlines(), "desktop", "android", lineterm="", n=context))
    return "\n".join(lines[:limit]) + (f"\n... {len(lines) - limit} more diff lines" if len(lines) > limit else "")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--abi", default="arm64-v8a", choices=emulate.IMAGES)
    parser.add_argument("--out", type=Path, default=emulate.ROOT / "app/build/pm3")
    parser.add_argument("--desktop", type=Path, required=True, help="the desktop proxmark3 binary")
    parser.add_argument("--pythonpath", help="where the desktop finds the scripts' Python modules")
    parser.add_argument("--python-home", type=Path,
                        help="the CPython the desktop client embeds, when not the system's (best: the app's 3.11)")
    parser.add_argument("--jobs", type=int, default=os.cpu_count() or 4)
    parser.add_argument("--timeout", type=int, default=600)
    parser.add_argument("--match", help="only cases whose commands match this regular expression")
    parser.add_argument("--report", type=Path, help="write the differences here")
    args = parser.parse_args()
    sides = Sides(args)

    todo = list(enumerate(cases.cases(BASE / "share")))
    if args.match:
        todo = [(n, c) for n, c in todo if re.search(args.match, "; ".join(c))]

    def compare(item):
        number, commands = item
        a = sides.run("desktop", number, commands, args.timeout)
        b = sides.run("android", number, commands, args.timeout)
        if verdict(a, b):
            return None
        parts = [f"=== {number}: {' ; '.join(commands)}"]
        if a == b:
            parts.append("timeout on both sides")
        if a[2] != b[2]:
            parts.append(f"exit status: desktop {a[2]}, android {b[2]}")
        if a[1] != b[1]:
            parts.append(f"files: desktop {a[1]}\n       android {b[1]}")
        if a[0] != b[0]:
            parts.append(first_difference(a[0], b[0]))
        return "\n".join(parts)

    with ThreadPoolExecutor(max_workers=args.jobs) as pool:
        differences = [d for d in pool.map(compare, todo) if d]

    if not args.match:
        help_a = subprocess.run([str(BASE / "proxmark3"), "--fulltext"], capture_output=True, text=True,
                                cwd=BASE, env={**os.environ, "HOME": str(BASE)}).stdout
        help_b = sides.device.run(args=["--fulltext"]).stdout
        help_a, help_b = (ANSI.sub("", h).replace("libpm3.so", "proxmark3") for h in (help_a, help_b))
        if help_a != help_b:
            differences.append("=== --fulltext\n" + first_difference(help_a, help_b, 1, 60))
        offline = json.loads((sides.out / "assets/pm3/commands.json").read_text())["commands"]
        ran = [c for case in cases.cases(BASE / "share") for c in case]
        missed = [name for name, entry in offline.items() if entry.get("offline")
                  and not any(c == name or c.startswith(name + " ") for c in ran)]
        print(f"offline commands no case runs: {missed or 'none'}")

    report = "\n\n".join(differences)
    if args.report:
        args.report.write_text(report + "\n")
    else:
        print(report)
    print(f"{len(todo)} cases, {len(differences)} differ")


if __name__ == "__main__":
    main()
