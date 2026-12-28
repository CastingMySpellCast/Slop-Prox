#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Runs the built Android binaries inside a root directory that looks like a phone.

    python3 native/test/phone.py -c "script run parity.py 10 1234"
    python3 native/test/phone.py --exec libmfkey64.so <args...>

emulate.py runs a single binary under qemu-user on top of the host's files, so
a program that uses /tmp or /bin/sh, or starts a host program, still works
there.  Here the root holds only what a phone has: /system from the Android
image and the app's own files.  Child processes are emulated too, through
binfmt_misc.

The mounts live in a private mount namespace, so they end with the process and
never show up on the host (deleting the build directory stays safe).

Needs root on Linux, plus what emulate.py needs.
"""

import argparse
import ctypes
import os
import shutil
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import emulate  # noqa: E402

UID = 10123  # an app's user id
APP = "data/data/dev.proxmark.pocket"
# a directory the host and the phone see under the same name, for tests
# (set PM3_TEST_SHARED to run two test suites side by side)
SHARED = Path(os.environ.get("PM3_TEST_SHARED") or "/data/pm3test")
BINFMT = Path("/proc/sys/fs/binfmt_misc")
# e_machine of the ABI's ELF files
ELF = {"arm64-v8a": (2, 0xB7), "x86_64": None, "armeabi-v7a": (1, 0x28)}


def private_mounts():
    """Mounts made from here on are seen by this process and its children only."""
    if ctypes.CDLL(None, use_errno=True).unshare(0x00020000):  # CLONE_NEWNS
        raise OSError(ctypes.get_errno(), "unshare(CLONE_NEWNS) failed")
    subprocess.run(["mount", "--make-rprivate", "/"], check=True)


def mounted(path):
    wanted = str(path)
    return any(line.split()[1] == wanted for line in Path("/proc/mounts").read_text().splitlines())


def mount(*args, at):
    if not mounted(at):
        at.mkdir(parents=True, exist_ok=True)
        subprocess.run(["mount", *args, str(at)], check=True)


def register_binfmt(abi):
    """Lets the kernel hand the ABI's programs to qemu, inside the root too (flag F)."""
    if ELF[abi] is None:
        return  # runs natively
    mount("-t", "binfmt_misc", "binfmt_misc", at=BINFMT)
    name = f"pm3-{abi}"
    if (BINFMT / name).exists():
        return
    bits, machine = ELF[abi]
    qemu = shutil.which(emulate.IMAGES[abi][0])
    if not qemu:
        raise SystemExit(f"{emulate.IMAGES[abi][0]} not found (apt-get install qemu-user-static)")
    magic = bytes([0x7F, 0x45, 0x4C, 0x46, bits, 1, 1] + [0] * 9 + [2, 0, machine, 0])
    mask = bytes([0xFF] * 7 + [0] + [0xFF] * 8 + [0xFE, 0xFF, 0xFF, 0xFF])

    def escape(data):
        return "".join(f"\\x{b:02x}" for b in data)

    (BINFMT / "register").write_text(f":{name}:M::{escape(magic)}:{escape(mask)}:{qemu}:PF")


class Phone(emulate.Runtime):
    def __init__(self, abi="arm64-v8a", out=emulate.ROOT / "app/build/pm3", cache=None, root=None):
        cache = cache or Path(os.environ.get("PM3_CACHE", Path.home() / ".cache/pm3-android"))
        if os.geteuid() != 0:
            raise SystemExit("phone.py needs root for chroot, use emulate.py instead")
        out = Path(out).resolve()
        self.root = Path(root or out / "phone" / abi).resolve()
        private_mounts()
        register_binfmt(abi)
        if not (self.root / "system/bin/sh").exists():
            image = emulate.sysroot(abi, cache)
            self.root.mkdir(parents=True, exist_ok=True)
            subprocess.run(["cp", "-a", str(image / "system"), str(self.root)], check=True)
            for path in (self.root / "system/bin").iterdir():
                if not path.is_symlink():
                    path.chmod(0o755)
        self._devices()
        app = self.root / APP
        lib = app / "lib"
        manifest = out / "assets/pm3/manifest.json"
        built = max(p.stat().st_mtime for p in [manifest, *(out / "jniLibs" / abi).iterdir()])
        marker = app / "installed"
        if not marker.is_file() or marker.read_text() != str(built):
            shutil.rmtree(app, ignore_errors=True)
            app.mkdir(parents=True)
            shutil.copytree(out / "jniLibs" / abi, lib)
            for path in lib.iterdir():
                path.chmod(0o755)
            marker.write_text(str(built))
        files = app / "files"
        fresh = not (files / "stamp").is_file()
        super().__init__(abi, out, files, self.root, lib=lib)
        if fresh:
            subprocess.run(["chown", "-R", f"{UID}:{UID}", str(files)], check=True)

    def _devices(self):
        root = self.root
        dev = root / "dev"
        dev.mkdir(parents=True, exist_ok=True)
        for name, minor in [("null", 3), ("zero", 5), ("random", 8), ("urandom", 9)]:
            node = dev / name
            if not node.exists():
                os.mknod(node, 0o666 | 0o020000, os.makedev(1, minor))
                node.chmod(0o666)
        if not (dev / "tty").exists():
            os.mknod(dev / "tty", 0o666 | 0o020000, os.makedev(5, 0))
            (dev / "tty").chmod(0o666)
        mount("-t", "devpts", "-o", "newinstance,ptmxmode=0666,mode=0620", "devpts", at=dev / "pts")
        for name, target in [("fd", "/proc/self/fd"), ("stdin", "fd/0"), ("stdout", "fd/1"), ("stderr", "fd/2")]:
            if not (dev / name).is_symlink():
                (dev / name).symlink_to(target)
        if not (dev / "ptmx").is_symlink():
            (dev / "ptmx").symlink_to("pts/ptmx")
        mount("-t", "proc", "proc", at=root / "proc")
        mount("-t", "sysfs", "-o", "ro", "sysfs", at=root / "sys")  # the number of CPUs is read there
        if not (root / "etc").is_symlink():
            (root / "etc").symlink_to("/system/etc")

    def inside(self, path):
        path = Path(path)
        return "/" + path.relative_to(self.root).as_posix() if path.is_relative_to(self.root) else str(path)

    def share_directory(self, host=SHARED):
        """Makes a host directory visible in the phone under the same path."""
        host.mkdir(parents=True, exist_ok=True)
        mount("--bind", str(host), at=self.root / host.relative_to("/"))

    def program(self, name):
        """The path inside the phone of one of the app's binaries or tools."""
        if name.startswith("/"):
            return name
        if (self.lib / name).exists():
            return self.inside(self.lib / name)
        return self.inside(self.bin / name)

    def launched(self, binary, args, env=None):
        return [self.program(binary), *args]

    def popen_arguments(self, binary, args, cwd=None, env=None):
        environment = self.environment()
        environment.update(env or {})
        environment = {k: v for k, v in environment.items() if v is not None}  # None removes one
        root, directory = str(self.root), cwd or self.inside(self.home)

        def enter():
            os.chroot(root)
            os.chdir(directory)
            os.setgroups([])
            os.setgid(UID)
            os.setuid(UID)

        # the program path is resolved after preexec_fn, so inside the root
        return {"args": [self.program(binary), *args], "env": environment, "preexec_fn": enter}

    def run(self, binary="libpm3.so", args=(), stdin=None, timeout=300, cwd=None, env=None):
        return subprocess.run(**self.popen_arguments(binary, list(args), cwd, env), input=stdin,
                              capture_output=True, text=True, errors="replace", timeout=timeout,
                              stdin=subprocess.DEVNULL if stdin is None else None)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--abi", default="arm64-v8a", choices=emulate.IMAGES)
    parser.add_argument("--out", type=Path, default=emulate.ROOT / "app/build/pm3")
    parser.add_argument("--cwd", help="directory inside the phone, default the app's home")
    parser.add_argument("--no-markers", action="store_true", help="output as on a desktop, without the app's markers")
    parser.add_argument("--timeout", type=int, default=300)
    parser.add_argument("-c", "--command", action="append", default=[], help="client command, repeatable")
    parser.add_argument("--exec", nargs=argparse.REMAINDER, help="run a binary with this process's stdio")
    args = parser.parse_args()
    phone = Phone(args.abi, args.out)
    if SHARED.is_dir():
        phone.share_directory()
    if args.exec:
        env = {"PM3_APP_MARKERS": None} if args.no_markers else None
        run = phone.popen_arguments(args.exec[0], args.exec[1:], args.cwd, env)
        raise SystemExit(subprocess.run(**run).returncode)
    sys.stdout.write(phone.client(args.command or ["hw version"], timeout=args.timeout))


if __name__ == "__main__":
    main()
