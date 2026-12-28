#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Runs the built Android binaries on a Linux host under qemu-user.

    python3 native/test/emulate.py --abi arm64-v8a -c "hw version" -c "script list"
    python3 native/test/emulate.py --abi arm64-v8a --exec libmfkey64.so <args...>

The files are laid out the way the app lays them out on a phone.  Needs
qemu-user-static, debugfs (e2fsprogs) and an Android system image, which is
downloaded once into --cache (or pass an already extracted --sysroot).
"""

import argparse
import hashlib
import os
import shutil
import subprocess
import sys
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
        self.qemu = shutil.which(IMAGES[abi][0]) or IMAGES[abi][0].replace("-static", "")
        stamp = work / "stamp"
        key = hashlib.sha256((assets / "manifest.json").read_bytes()).hexdigest()
        self.home = work / "home"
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
            "PM3_CLIENT": self.inside(self.lib / "libpm3.so"),
            # the bundled OpenSSL has no legacy provider, this stops the warning about it
            "CRYPTOGRAPHY_OPENSSL_NO_LEGACY": "1",
        }

    def command(self, binary, args):
        """qemu command line for one of the app's binaries."""
        env = ",".join(f"{k}={v}" for k, v in self.environment().items())
        return [self.qemu, "-L", str(self.sysroot), "-E", env, str(self.lib / binary), *args]

    def run(self, binary="libpm3.so", args=(), stdin=None, timeout=300):
        return subprocess.run(self.command(binary, list(args)), input=stdin, capture_output=True, text=True,
                              errors="replace", timeout=timeout, cwd=self.home)

    def client(self, commands, timeout=300):
        """Feeds commands to the client and returns everything it printed."""
        result = self.run(stdin="".join(c + "\n" for c in commands) + "quit\n", timeout=timeout)
        return result.stdout + result.stderr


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
    sys.stdout.write(runtime.client(args.command or ["hw version"], timeout=args.timeout))


if __name__ == "__main__":
    main()
