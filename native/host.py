#!/usr/bin/env python3
"""Builds the patched client and pm3pty for this computer, for the JVM tests.

    python3 native/host.py --out app/build/pm3-host

    OUT/proxmark3        client with the app's patches (no Python, no Qt)
    OUT/proxmark3-icopyx the same client built for the iCopy-X
    OUT/pm3pty           terminal launcher
    OUT/share/           scripts and dictionaries, as the client expects them
    OUT/commands.json

Needs cmake, a C/C++ compiler, awk, git and the client's usual headers
(bzip2, lz4).
"""
import argparse
import hashlib
import os
import shutil
import subprocess
import tarfile
from pathlib import Path

from build import doc_files

ROOT = Path(__file__).resolve().parent.parent
SUBMODULE = ROOT / "third_party" / "proxmark3"
NATIVE = ROOT / "native"


def run(cmd, log, cwd=None, env=None):
    with open(log, "ab") as out:
        result = subprocess.run([str(c) for c in cmd], cwd=cwd, env=env, stdout=out, stderr=subprocess.STDOUT)
    if result.returncode != 0:
        tail = log.read_text(errors="replace").splitlines()[-40:]
        raise SystemExit("\n".join(tail) + f"\n{cmd[0]} failed, see {log}")


def prepare_source(out, log):
    """The submodule at its commit with native/patches applied, like build.py."""
    if not (SUBMODULE / "client" / "CMakeLists.txt").is_file():
        raise SystemExit("third_party/proxmark3 is empty, run: git submodule update --init --depth 1")
    commit = subprocess.check_output(["git", "-C", str(SUBMODULE), "rev-parse", "HEAD"], text=True).strip()
    patches = sorted((NATIVE / "patches").glob("*.patch"))
    key = hashlib.sha256(commit.encode() + b"".join(p.read_bytes() for p in patches)).hexdigest()
    src = out / "src"
    stamp = out / ".source"
    if stamp.is_file() and stamp.read_text() == key and src.is_dir():
        return src, commit
    shutil.rmtree(src, ignore_errors=True)
    shutil.rmtree(out / "build", ignore_errors=True)
    shutil.rmtree(out / "build-icopyx", ignore_errors=True)
    src.mkdir(parents=True)
    archive = out / "src.tar"
    run(["git", "-C", SUBMODULE, "archive", "--format=tar", "-o", archive, "HEAD"], log)
    with tarfile.open(archive) as t:
        if hasattr(tarfile, "data_filter"):
            t.extractall(src, filter="data")
        else:
            t.extractall(src)
    archive.unlink()
    # keep git from treating the copy as part of the app's repository
    env = dict(os.environ, GIT_CEILING_DIRECTORIES=str(out))
    for patch in patches:
        run(["git", "apply", "--whitespace=nowarn", "-v", patch], log, cwd=src, env=env)
    client = src / "client"
    if 'app_marker("prompt")' not in (client / "src/pm3line.c").read_text():
        raise SystemExit("patches were not applied")
    for script, data, target in [
        ("pm3_cmd_h2lua.awk", "../include/pm3_cmd.h", "lualibs/pm3_cmd.lua"),
        ("default_keys_dic2lua.awk", "dictionaries/mfc_default_keys.dic", "lualibs/mfc_default_keys.lua"),
    ]:
        (client / target).write_bytes(subprocess.check_output(["awk", "-f", script, data], cwd=client))
    stamp.write_text(key)
    return src, commit


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--out", type=Path, default=ROOT / "app/build/pm3-host")
    parser.add_argument("--jobs", type=int, default=os.cpu_count() or 4)
    args = parser.parse_args()
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    log = out / "build.log"
    log.unlink(missing_ok=True)

    src, commit = prepare_source(out, log)
    env = dict(os.environ, PM3_VERSION_STRING=f"Iceman/pocket/{commit[:8]}")
    for build, binary, platform in [("build", "proxmark3", []),
                                    ("build-icopyx", "proxmark3-icopyx", ["-DPLATFORM=PM3ICOPYX"])]:
        build = out / build
        if not (build / "CMakeCache.txt").is_file():
            run(["cmake", "-S", src / "client", "-B", build, "-DCMAKE_BUILD_TYPE=Release",
                 "-DSKIPQT=1", "-DSKIPBT=1", "-DSKIPREADLINE=1", "-DSKIPLINENOISE=1", "-DSKIPPYTHON=1",
                 "-DPM3_APP_GUI=1", *platform], log, env=env)
        run(["cmake", "--build", build, "-j", str(args.jobs)], log, env=env)
        shutil.copy2(build / "proxmark3", out / binary)
    run([os.environ.get("CC", "cc"), "-O2", "-Wall", "-o", out / "pm3pty", NATIVE / "src/pm3pty.c"], log)

    share = out / "share"
    shutil.rmtree(share, ignore_errors=True)
    share.mkdir()
    for name in ["dictionaries", "resources", "lualibs", "luascripts", "cmdscripts", "pyscripts", "traces"]:
        folder = src / "client" / name
        if not folder.is_dir():
            folder = src / name
        shutil.copytree(folder, share / name, symlinks=True)
    for name, path in doc_files(src):
        (share / name).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, share / name)
    shutil.copy2(src / "doc/commands.json", out / "commands.json")
    print(out)


if __name__ == "__main__":
    main()
