#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Runs the host client (native/host.py) against the simulator and records its output.

    python3 native/test/capture.py --hf mfc1k "hf search" "hf mf info"
    python3 native/test/capture.py --hf mfc1k -o app/src/test/resources/pm3sim/mfc.txt "hf mf info"

Each command runs in the same interactive client on a pseudo terminal, started
like the app starts it.  The output is the client's own, colours included.  With
--split DIR every command goes to its own file DIR/<command>.txt.  Saved dumps
and keys land in --workdir, which is kept together with sim.log, or in a temporary folder.
"""

import argparse
import os
import re
import select
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
HOST = ROOT / "app/build/pm3-host"
ANSI = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)")
# events the client writes for the app (PM3_APP_MARKERS); status;N ends every command
MARKER = re.compile(r"\x1b\]5113;([^\x07\x1b]*)(?:\x07|\x1b\\)")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("commands", nargs="+")
    parser.add_argument("--hf")
    parser.add_argument("--lf")
    parser.add_argument("-o", "--out", type=Path)
    parser.add_argument("--split", type=Path)
    parser.add_argument("--workdir", type=Path)
    parser.add_argument("--timeout", type=float, default=60)
    parser.add_argument("--plain", action="store_true", help="print without colours")
    args = parser.parse_args()

    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
    work = args.workdir or Path(tempfile.mkdtemp(prefix="pm3sim-"))
    work.mkdir(parents=True, exist_ok=True)
    fake = [sys.executable, "-I", str(ROOT / "native/test/fake_pm3.py"), "--tcp", str(port)]
    for band in ("hf", "lf"):
        if getattr(args, band):
            fake += [f"--{band}", getattr(args, band)]
    log = open(work / "sim.log", "w")
    reader = subprocess.Popen(fake, stderr=log, stdout=log)
    try:
        for _ in range(100):
            if "listening" in (work / "sim.log").read_text():
                break
            if reader.poll() is not None:
                raise SystemExit((work / "sim.log").read_text())
            time.sleep(0.05)
        text = run(args, port, work)
    finally:
        reader.terminate()
        reader.wait()
        log.close()

    for command, output in text:
        if args.split:
            args.split.mkdir(parents=True, exist_ok=True)
            name = re.sub(r"[^A-Za-z0-9]+", "_", command).strip("_")
            (args.split / f"{name}.txt").write_text(output)
    joined = "".join(f"$ {command}\n{output}" for command, output in text)
    if args.out:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(joined)
    print(ANSI.sub("", joined) if args.plain else joined)
    if not args.workdir:
        shutil.rmtree(work, ignore_errors=True)


def run(args, port, work):
    env = dict(os.environ, HOME=str(work), PM3_SHARE_DIR=str(HOST / "share"), PM3_USER_DIR=str(work),
               PM3_GUI_DIR=str(work / "gui"), PM3_APP_MARKERS="1", TERM="xterm-256color")
    (work / "gui").mkdir(exist_ok=True)
    command = [str(HOST / "pm3pty"), "-n", "-c", "120", "--", str(HOST / "proxmark3"), "-p", f"tcp:127.0.0.1:{port}"]
    client = subprocess.Popen(command, cwd=work, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    buffer = b""

    def until_prompt():
        nonlocal buffer
        deadline = time.monotonic() + args.timeout
        while True:
            text = buffer.decode(errors="replace")
            for marker in MARKER.finditer(text):
                if marker.group(1).startswith("status;"):
                    buffer = text[marker.end():].encode()
                    return text[:marker.start()], int(marker.group(1).split(";")[1])
            if time.monotonic() > deadline:
                client.kill()
                raise SystemExit(f"timeout, client said:\n{ANSI.sub('', text)}")
            if select.select([client.stdout], [], [], 0.2)[0]:
                chunk = os.read(client.stdout.fileno(), 65536)
                if not chunk:
                    raise SystemExit(f"client exited:\n{ANSI.sub('', text)}")
                buffer += chunk

    results = []
    try:
        client.stdin.write(b"rem start\n")
        client.stdin.flush()
        until_prompt()
        for line in args.commands:
            client.stdin.write((line + "\n").encode())
            client.stdin.flush()
            output, status = until_prompt()
            if status:
                print(f"[{line}: status {status}]", file=sys.stderr)
            results.append((line, MARKER.sub("", output).replace("\r\n", "\n")))
    finally:
        client.kill()
        client.wait()
    return results


if __name__ == "__main__":
    main()
