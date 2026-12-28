#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Runs the built Android binaries on a Linux host under qemu-user.

    python3 native/test/emulate.py --abi arm64-v8a -c "hw version" -c "script list"
    python3 native/test/emulate.py --abi arm64-v8a --exec libmfkey64.so <args...>

The files, environment and working directory are the ones the app uses on a phone
(app/src/main/java/dev/proxmark/pocket/nativebridge/Pm3Runtime.kt), and client
commands go through the terminal launcher at the prompt, as Pm3Client.kt sends
them.  Needs qemu-user-static, debugfs (e2fsprogs) and an Android system image,
which is downloaded once into --cache (or pass an already extracted --sysroot).
"""

import argparse
import hashlib
import os
import re
import secrets
import shutil
import subprocess
import sys
import threading
import time
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

# abi: (qemu, image zip, sha1)
IMAGES = {
    "arm64-v8a": ("qemu-aarch64-static", "arm64-v8a-26_r02.zip", "12353141d08dd302fbebc03872f0e1ca7357c55f"),
    "x86_64": ("qemu-x86_64-static", "x86_64-26_r01.zip", "432f149c048bffce7f9de526ec65b336daf7a0a3"),
    # there is no API 26 ARMv7 image, so API 24 stands in for it
    "armeabi-v7a": ("qemu-arm-static", "armeabi-v7a-24_r07.zip", "3454546b4eed2d6c3dd06d47757d6da9f4176033"),
}
IMAGE_URL = "https://dl.google.com/android/repository/sys-img/android/"


def sysroot(abi, cache):
    """Extracts /system from the emulator image."""
    qemu, name, sha1 = IMAGES[abi]
    root = cache / f"sysroot-{abi}"
    if (root / "system/bin/linker64").exists() or (root / "system/bin/linker").exists():
        return root
    cache.mkdir(parents=True, exist_ok=True)
    archive = cache / name
    if not archive.is_file():
        print(f"downloading {name}", file=sys.stderr)
        urllib.request.urlretrieve(IMAGE_URL + name, archive)
    if hashlib.sha1(archive.read_bytes()).hexdigest() != sha1:
        archive.unlink()
        raise SystemExit(f"{name}: checksum mismatch")
    unpacked = cache / f"unpacked-{abi}"
    with zipfile.ZipFile(archive) as z:
        member = next(n for n in z.namelist() if n.endswith("/system.img"))
        z.extract(member, unpacked)
    image = unpacked / member
    data = image.open("rb")
    data.seek(510)
    if data.read(2) == b"\x55\xaa" and data.read(8) == b"EFI PART":
        # partitioned disk: take the first partition that holds an ext4 file system
        data.seek(512 + 72)
        lba, count, size = (int.from_bytes(data.read(n), "little") for n in (8, 4, 4))
        data.seek(lba * 512)
        entries = [data.read(size) for _ in range(count)]
        for entry in entries:
            first, last = int.from_bytes(entry[32:40], "little"), int.from_bytes(entry[40:48], "little")
            if first == 0:
                continue
            data.seek(first * 512 + 1080)
            if data.read(2) == b"\x53\xef":
                part = unpacked / "system.ext4"
                data.seek(first * 512)
                with part.open("wb") as out:
                    remaining = (last - first + 1) * 512
                    while remaining:
                        chunk = data.read(min(remaining, 1 << 22))
                        out.write(chunk)
                        remaining -= len(chunk)
                image = part
                break
    data.close()
    target = root / "system"
    target.mkdir(parents=True, exist_ok=True)
    for directory in ["bin", "lib", "lib64", "etc", "usr"]:
        subprocess.run(["debugfs", "-R", f"rdump /{directory} {target}", str(image)],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
    shutil.rmtree(unpacked)
    linker = "linker64" if abi != "armeabi-v7a" else "linker"
    if not (target / "bin" / linker).exists():
        raise SystemExit("could not extract the system image (is e2fsprogs' debugfs installed?)")
    return root


def link(path, target):
    """A relative link, so that it also resolves inside phone.py's root."""
    path.symlink_to(os.path.relpath(target, path.parent))


class Runtime:
    """The app's run time directory layout, made from the build output."""

    def __init__(self, abi, out, work, root, lib=None):
        self.abi = abi
        self.lib = lib or out / "jniLibs" / abi
        assets = out / "assets/pm3"
        self.work = work
        self.sysroot = root
        # the terminal launcher starts this with execv(), which searches no PATH
        static = IMAGES[abi][0]
        self.qemu = shutil.which(static) or shutil.which(static.replace("-static", "")) or static
        stamp = work / "stamp"
        key = hashlib.sha256((assets / "manifest.json").read_bytes()).hexdigest()
        self.home = work / "home"
        self.user = self.home / ".proxmark3"
        self.share = work / "share"
        self.python = work / "python"
        self.bin = work / "bin"
        self.tmp = work / "tmp"
        self.gui = work / "gui"
        if not stamp.is_file() or stamp.read_text() != key:
            shutil.rmtree(work, ignore_errors=True)
            for directory in [self.home, self.share, self.python, self.bin, self.tmp, self.gui]:
                directory.mkdir(parents=True)
            with zipfile.ZipFile(assets / "share.zip") as z:
                z.extractall(self.share)
            stdlib = self.python / "lib"
            (stdlib / "python3.11").mkdir(parents=True)
            shutil.copy2(assets / "python-stdlib.zip", stdlib / "python311.zip")
            with zipfile.ZipFile(assets / f"python-{abi}.zip") as z:
                z.extractall(stdlib / "python3.11")
            for tool in self.lib.glob("lib*.so"):
                name = tool.name[3:-3]
                if not name.startswith(("python", "crypto_python", "ssl_python", "sqlite3_python", "pm3")):
                    link(self.bin / name, tool)
            for name in ["pm3", "proxmark3", "dir"]:
                link(self.bin / name, self.lib / "libpm3pty.so")
            for name in ["python3", "python"]:
                link(self.bin / name, self.lib / "libpm3python.so")
            self.user.mkdir()
            client = self.home / "proxmark3/client"
            client.mkdir(parents=True)
            for name in ["dictionaries", "resources"]:
                link(client / name, self.share / name)
            stamp.write_text(key)

    def inside(self, path):
        """The path as the emulated program sees it."""
        return str(path)

    def environment(self):
        return {
            "HOME": self.inside(self.home),
            "PM3_SHARE_DIR": self.inside(self.share),
            "PM3_USER_DIR": self.inside(self.user),
            "PYTHONHOME": self.inside(self.python),
            "LD_LIBRARY_PATH": self.inside(self.lib),
            "SSL_CERT_FILE": self.inside(self.python / "lib/python3.11/site-packages/certifi/cacert.pem"),
            "TMPDIR": self.inside(self.tmp),
            "PATH": f"{self.inside(self.bin)}:/system/bin",
            "PM3_GUI_DIR": self.inside(self.gui),
            # set in every app process, without them bionic complains about the time zone data
            "ANDROID_ROOT": "/system",
            "ANDROID_DATA": "/data",
            "PM3_APP_MARKERS": "1",
            "TERM": "xterm-256color",
            "PM3_CLIENT": self.inside(self.lib / "libpm3.so"),
            # the bundled OpenSSL has no legacy provider, this stops the warning about it
            "CRYPTOGRAPHY_OPENSSL_NO_LEGACY": "1",
        }

    def command(self, binary, args, argv0=None, env=None):
        """qemu command line for one of the app's binaries."""
        env = ",".join(f"{k}={v}" for k, v in {**self.environment(), **(env or {})}.items())
        name = ["-0", argv0] if argv0 else []
        return [self.qemu, "-L", str(self.sysroot), "-E", env, *name, str(self.lib / binary), *args]

    def launched(self, binary, args, env=None):
        """The arguments with which the terminal launcher starts one of the app's binaries."""
        return self.command(binary, args, env=env)

    def popen_arguments(self, binary, args, env=None):
        """subprocess arguments that run one of the app's binaries."""
        return {"args": self.command(binary, args, env=env), "cwd": self.user}

    def run(self, binary="libpm3.so", args=(), stdin=None, timeout=300, env=None):
        return subprocess.run(self.command(binary, list(args), env=env), input=stdin, capture_output=True,
                              text=True, errors="replace", timeout=timeout, cwd=self.user)

    def client(self, commands, timeout=300):
        """Types the commands into the client on its terminal and returns everything it wrote."""
        return self.session(commands, timeout)[0]

    def session(self, commands, timeout=300):
        """Types the commands into the client on its terminal, each at the prompt, then quits.

        Returns everything it wrote and its exit code, None when a command did not come back to
        the prompt within the timeout or the client had ended."""
        terminal = Terminal(self, timeout=timeout)
        try:
            answers = [terminal.answer(command=False)]
            for line in commands:
                if not answers[-1].complete:
                    break
                answers.append(terminal.run(line))
            output = "".join(answer.raw for answer in answers)
            if not answers[-1].complete:
                return output + answers[-1].note, None
            rest, code = terminal.quit()
            return output + rest, code
        finally:
            terminal.kill()


def plain(text):
    """Output without colors, hyperlinks, app markers and carriage returns."""
    # an OSC sequence ends in BEL (the app markers) or ESC \\ (the hyperlinks of the banner)
    return re.sub(r"\x1b\[[0-9;]*[A-Za-z]|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)|[\x01\x02\r]", "", text)


class Answer:
    """What the client wrote up to its prompt, read the way the app's Pm3Client reads it: events
    are only those which carry the secret of this launch."""

    def __init__(self, data, secret, note=""):
        self.raw = data.decode(errors="replace")
        self.complete = not note
        self.note = note
        self.text = plain(self.raw) + note
        self.markers = re.findall(rf"\x1b\]5113;{secret};([^\x07]*)\x07", self.raw)
        statuses = [int(m.split(";")[1]) for m in self.markers if m.startswith("status;")]
        # a line of several commands reports each of them, the first failure counts
        self.status = next((s for s in statuses if s), 0) if statuses and self.complete else None
        self.device = dict(item.split("=") for m in self.markers if m.startswith("device;")
                           for item in m.split(";", 1)[1].split(","))
        # the app's own expression for colors: what it leaves in the prompt is what the app sees
        after = re.sub(r"\x1b\[[0-9;]*[A-Za-z]|\r", "", self.raw.rpartition(f"\x1b]5113;{secret};prompt\x07")[2])
        prompted = self.complete and " --> " in after
        self.prompt = after.split(" --> ")[0].strip().rpartition("\n")[2].strip() if prompted else ""

    def __str__(self):
        return f"status {self.status}, prompt {self.prompt!r}, markers {self.markers}\n{self.text}"


class Terminal:
    """The client on the terminal launcher, driven the way the app drives it: one line at a
    time, the next one when the prompt is back."""

    def __init__(self, runtime, arguments=(), timeout=300, columns=80):
        self.secret = secrets.token_hex(8)
        env = {"PM3_APP_SECRET": self.secret}
        client = runtime.launched("libpm3.so", list(arguments), env)
        launch = runtime.popen_arguments("libpm3pty.so", ["-n", "-c", str(columns), "--", *client], env=env)
        self.process = subprocess.Popen(**launch, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                        stderr=subprocess.STDOUT)
        self.timeout = timeout
        self.data = b""
        self.ended = False
        self.changed = threading.Condition()
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()

    def _read(self):
        while True:
            chunk = os.read(self.process.stdout.fileno(), 65536)
            with self.changed:
                self.data += chunk
                self.ended = not chunk
                self.changed.notify_all()
            if not chunk:
                return

    def _complete(self, command):
        """True when the prompt is there, for a command the one after its status."""
        marker = f"\x1b]5113;{self.secret};".encode()
        start = self.data.find(marker + b"status;") if command else 0
        prompt = self.data.find(marker + b"prompt\x07", start) if start >= 0 else -1
        return prompt >= 0 and b" --> " in self.data[prompt:]

    def answer(self, command=True):
        """Output up to the next prompt, for a command line the one after its status."""
        deadline = time.time() + self.timeout
        with self.changed:
            while not self._complete(command) and not self.ended and time.time() < deadline:
                self.changed.wait(max(0.1, deadline - time.time()))
            if self._complete(command):
                note = ""
            else:
                note = "\n(the client ended)" if self.ended else f"\n(no prompt within {self.timeout}s)"
            data, self.data = self.data, b""
        return Answer(data, self.secret, note)

    def run(self, line):
        try:
            self.process.stdin.write((line + "\n").encode())
            self.process.stdin.flush()
        except OSError:
            pass  # the client is gone, the answer says so
        return self.answer()

    def quit(self):
        """What the client wrote while quitting and its exit code, None if it had to be killed."""
        try:
            self.process.stdin.write(b"quit\n")
            self.process.stdin.flush()
            code = self.process.wait(timeout=self.timeout)
        except (OSError, subprocess.TimeoutExpired):
            code = None
        self.kill()
        self.reader.join(timeout=10)
        with self.changed:
            data, self.data = self.data, b""
        return data.decode(errors="replace"), code

    def kill(self):
        if self.process.poll() is None:
            # the launcher passes SIGTERM on to the client, SIGKILL would leave that running
            self.process.terminate()
            try:
                self.process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait()
        try:
            self.process.stdin.close()
        except OSError:
            pass  # what the client no longer read is lost with it


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--abi", default="arm64-v8a", choices=IMAGES)
    parser.add_argument("--out", type=Path, default=ROOT / "app/build/pm3")
    parser.add_argument("--work", type=Path, help="run time directory, default <out>/emulate/<abi>")
    parser.add_argument("--cache", type=Path, default=Path(os.environ.get("PM3_CACHE", Path.home() / ".cache/pm3-android")))
    parser.add_argument("--sysroot", type=Path, help="extracted system image (directory containing system/)")
    parser.add_argument("--timeout", type=int, default=300)
    parser.add_argument("-c", "--command", action="append", default=[], help="client command, repeatable")
    parser.add_argument("--exec", nargs=argparse.REMAINDER, help="run another binary, e.g. libmfkey64.so ...")
    args = parser.parse_args()
    root = args.sysroot.resolve() if args.sysroot else sysroot(args.abi, args.cache)
    work = (args.work or args.out / "emulate" / args.abi).resolve()
    runtime = Runtime(args.abi, args.out.resolve(), work, root)
    if args.exec:
        result = runtime.run(args.exec[0], args.exec[1:], timeout=args.timeout)
        sys.stdout.write(result.stdout)
        sys.stderr.write(result.stderr)
        raise SystemExit(result.returncode)
    output, code = runtime.session(args.command or ["hw version"], timeout=args.timeout)
    sys.stdout.write(output)
    raise SystemExit(1 if code is None else code)


if __name__ == "__main__":
    main()
