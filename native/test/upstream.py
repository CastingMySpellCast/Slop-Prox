#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Runs upstream's tools/pm3_tests.sh against the Android binaries in phone.py's root.

    python3 native/test/upstream.py [--long] [section ...]

The test script runs on the host.  Every binary it names is replaced by a
wrapper that runs the Android one inside the phone, on a copy of the patched
sources both see under the same path.  Its Python tools run with the
phone's `python3`.

Unlike upstream it goes on after a failed test.  Firmware, recovery image and
build tool (fpga_compress, mkversion.sh) tests do not concern the app.
"""

import argparse
import os
import re
import shlex
import shutil
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import emulate  # noqa: E402
import phone  # noqa: E402

SECTIONS = ["common", "mfkey", "staticnested", "nonce2key", "mf_nonce_brute", "mfd_aes_brute",
            "mfulc_des_brute", "cryptorf", "hitag2crack", "client"]


def wrapper(path, command):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(f"#!/bin/sh\n{command}\n")
    path.chmod(0o755)


def prepare(args):
    tree = phone.SHARED / "tree"
    shutil.rmtree(tree, ignore_errors=True)
    phone.SHARED.mkdir(parents=True, exist_ok=True)
    shutil.copytree(args.out / "work/src", tree, symlinks=True)
    (phone.SHARED / "tmp").mkdir(exist_ok=True)

    here = Path(__file__).resolve().parent
    # the test script's own mktemp and redirections run as root, the app does not
    run = (f"chown -R {phone.UID}:{phone.UID} {phone.SHARED}\nexec {shlex.quote(sys.executable)} {shlex.quote(str(here / 'phone.py'))} --abi {args.abi} "
           f"--out {shlex.quote(str(args.out))} --cwd \"$PWD\" --no-markers --exec")

    client = phone.SHARED / "bin/proxmark3"
    wrapper(client, f'{run} libpm3.so "$@"')

    # as on the desktop, only it is the phone's own python3
    wrapper(phone.SHARED / "bin/python3", f'{run} python3 "$@"')

    tools = {
        "MFKEY32V2BIN": "mfkey32v2", "MFKEY32NESTEDBIN": "mfkey32nested", "MFKEY64BIN": "mfkey64",
        "STATICNESTED0NTBIN": "staticnested_0nt", "STATICNESTED1NTBIN": "staticnested_1nt",
        "STATICNESTED2NTBIN": "staticnested_2nt", "STATICNESTED2X1NTBIN": "staticnested_2x1nt_rf08s",
        "STATICNESTED2X11KNTBIN": "staticnested_2x1nt_rf08s_1key", "NONCE2KEYBIN": "nonce2key",
        "MFNONCEBRUTEBIN": "mf_nonce_brute", "MFDASEBRUTEBIN": "mfd_aes_brute",
        "MFULCDESBRUTEBIN": "mfulc_des_brute", "CRYPTRFBRUTEBIN": "sma", "CRYPTRF_MULTI_BRUTEBIN": "sma_multi",
    }
    env = {"CLIENTBIN": str(client), "SKIPUV": "1", "TMPDIR": str(phone.SHARED / "tmp")}
    for variable, name in tools.items():
        path = phone.SHARED / "bin" / name
        wrapper(path, f'{run} lib{name}.so "$@"')
        env[variable] = str(path)
    for number, names in [(2, ["buildtable", "gentest", "search", "search_multi"]), (3, ["", "test"]),
                          (4, [""]), (5, [""])]:
        directory = tree / f"tools/hitag2crack/crack{number}"
        for suffix in names:
            name = f"ht2crack{number}{suffix}"
            wrapper(directory / name, f'{run} lib{name}.so "$@"')

    script = (tree / "tools/pm3_tests.sh").read_text()
    for old, new in [("PYTHON=python3\n", f"PYTHON={phone.SHARED}/bin/python3\n"),
                     ("then break; fi", "then FAILED=1; fi")]:
        if old not in script:
            raise SystemExit(f"tools/pm3_tests.sh no longer has {old!r}")
        script = script.replace(old, new)
    # this one compiles firmware code, and a phone has no C compiler
    script = re.sub(r'(?m)^( *)if ! CheckExecute "PM5 RTC tick test".*$',
                    r'\1echo "PM5 RTC tick test skipped: it needs a C compiler"', script)
    (tree / "tools/pm3_tests_android.sh").write_text(script)
    subprocess.run(["chown", "-R", f"{phone.UID}:{phone.UID}", str(phone.SHARED)], check=True)
    return tree, env


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--abi", default="arm64-v8a", choices=emulate.IMAGES)
    parser.add_argument("--out", type=Path, default=emulate.ROOT / "app/build/pm3")
    parser.add_argument("--long", action="store_true", help="include upstream's slow tests")
    parser.add_argument("sections", nargs="*", default=SECTIONS)
    args = parser.parse_args()
    args.out = args.out.resolve()
    device = phone.Phone(args.abi, args.out)  # builds the root once, before the wrappers need it
    tree, env = prepare(args)
    device.share_directory()
    failed, ignored = [], []
    for section in args.sections:
        command = ["bash", "tools/pm3_tests_android.sh", section] + (["--long"] if args.long else [])
        process = subprocess.Popen(command, cwd=tree, env={**os.environ, **env}, stdout=subprocess.PIPE,
                                   stderr=subprocess.STDOUT, text=True, errors="replace")
        before = len(failed)
        for line in process.stdout:
            sys.stdout.write(line)
            sys.stdout.flush()
            if "\u274c" in line:
                failed.append(f"{section}: {line.split('[')[0].strip()}")
            elif "IGNORED" in line:
                ignored.append(f"{section}: {line.split('[')[0].strip()}")
        # failed tests leave the status at 0 (see prepare), so any other means the script did not run
        if process.wait() and len(failed) == before:
            failed.append(f"{section}: the test script exited with status {process.returncode}")
    for title, names in [("ignored", ignored), ("failed", failed)]:
        print(f"\n{len(names)} {title}")
        for name in names:
            print("  " + name)
    raise SystemExit(1 if failed else 0)


if __name__ == "__main__":
    main()
