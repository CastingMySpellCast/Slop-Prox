#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Checks a build made by native/build.py, one ABI at a time.

    python3 native/test/verify.py --abi armeabi-v7a [--only client,scripts,tools,hitag2,hardnested,align,sizes]

The binaries run under qemu-user, see emulate.py.  The expected answers are the
ones of tools/pm3_tests.sh in the Iceman submodule.  `align` and `sizes` only
read the build output.  Exits with 1 when a check fails.
"""

import argparse
import os
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path

import emulate

ROOT = Path(__file__).resolve().parents[2]
UPSTREAM = ROOT / "third_party/proxmark3"
CHECKS = ["client", "scripts", "tools", "hitag2", "hardnested", "align", "sizes"]

LUA_TEST = """\
local cmds = require('pm3_cmd')
assert(cmds.CMD_PING, 'pm3_cmd')
assert(bit32.bxor(0xff, 0x0f) == 0xf0, 'bit32')
core.console('hw version')
-- the emulator cannot start /system/bin/sh, so only that popen is there
assert(io.popen('true')):close()
local name = os.tmpname()
assert(io.open(name, 'w')):close()
os.remove(name)
print('LUA-RESULT ok')
"""

PYTHON_TEST = r"""
import traceback

def check(name):
    def run(function):
        try:
            function()
            print('PY-RESULT ok ' + name)
        except Exception:
            traceback.print_exc()
            print('PY-RESULT FAIL ' + name)
    return run

@check('pm3')
def _():
    import pm3
    # offline no device is open, which the SWIG layer has to say
    try:
        pm3.pm3()
    except OSError as error:
        assert 'no Proxmark3 device is open' in str(error)
    else:
        raise AssertionError('pm3.pm3() worked without a device')

@check('ssl')
def _():
    import ssl, certifi
    context = ssl.create_default_context(cafile=certifi.where())
    assert context.cert_store_stats()['x509_ca'] > 50

@check('sqlite3')
def _():
    import sqlite3
    database = sqlite3.connect(':memory:')
    assert database.execute('select 6 * 7').fetchone() == (42,)

@check('ctypes')
def _():
    import ctypes
    libc = ctypes.CDLL(None)
    assert libc.strlen(b'proxmark') == 8
    compare_type = ctypes.CFUNCTYPE(ctypes.c_int, ctypes.POINTER(ctypes.c_int), ctypes.POINTER(ctypes.c_int))
    values = (ctypes.c_int * 3)(3, 1, 2)
    libc.qsort(values, 3, 4, compare_type(lambda a, b: a[0] - b[0]))
    assert list(values) == [1, 2, 3]
    libc.llabs.restype = ctypes.c_longlong
    libc.llabs.argtypes = [ctypes.c_longlong]
    assert libc.llabs(-(1 << 40)) == 1 << 40

@check('cryptography')
def _():
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives import hashes
    encryptor = Cipher(algorithms.AES(bytes(range(16))), modes.ECB()).encryptor()
    sealed = encryptor.update(bytes.fromhex('00112233445566778899aabbccddeeff'))
    assert sealed.hex() == '69c4e0d86a7b0430d8cdb78070b4c55a', sealed.hex()
    gcm = AESGCM(bytes(16))
    assert gcm.decrypt(bytes(12), gcm.encrypt(bytes(12), b'data' * 100, None), None) == b'data' * 100
    key = ec.generate_private_key(ec.SECP256R1())
    signature = key.sign(b'message', ec.ECDSA(hashes.SHA256()))
    key.public_key().verify(signature, b'message', ec.ECDSA(hashes.SHA256()))

@check('Cryptodome')
def _():
    from Cryptodome.Cipher import AES, DES3
    from Cryptodome.Hash import CMAC, SHA256
    from Cryptodome.PublicKey import ECC
    sealed = AES.new(bytes(range(16)), AES.MODE_ECB).encrypt(bytes.fromhex('00112233445566778899aabbccddeeff'))
    assert sealed.hex() == '69c4e0d86a7b0430d8cdb78070b4c55a', sealed.hex()
    nonce = bytes(12)
    text, tag = AES.new(bytes(16), AES.MODE_GCM, nonce=nonce).encrypt_and_digest(b'data' * 100)
    assert AES.new(bytes(16), AES.MODE_GCM, nonce=nonce).decrypt_and_verify(text, tag) == b'data' * 100
    des = DES3.new(bytes(range(1, 17)), DES3.MODE_CBC, iv=bytes(8))
    assert len(des.encrypt(bytes(16))) == 16
    CMAC.new(bytes(16), ciphermod=AES).update(b'x').digest()
    assert SHA256.new(b'abc').hexdigest().startswith('ba7816bf')
    point = ECC.generate(curve='P-256').pointQ
    assert (point * 2) == (point + point)

@check('bitarray')
def _():
    from bitarray import bitarray
    from bitarray.util import ba2int
    bits = bitarray('10110')
    assert ba2int(bits) == 22 and bits.count() == 3

@check('cffi')
def _():
    from cffi import FFI
    ffi = FFI()
    ffi.cdef('size_t strlen(const char *s); long long llabs(long long v); double strtod(const char *s, char **end);'
             'void qsort(void *base, size_t n, size_t size, int (*compare)(const void *, const void *));')
    libc = ffi.dlopen(None)
    assert libc.strlen(b'proxmark') == 8
    assert libc.llabs(-(1 << 40)) == 1 << 40
    assert libc.strtod(b'2.5', ffi.NULL) == 2.5

    @ffi.callback('int(const void *, const void *)')
    def compare(a, b):
        return ffi.cast('int *', a)[0] - ffi.cast('int *', b)[0]

    values = ffi.new('int[]', [3, 1, 2])
    libc.qsort(values, 3, 4, compare)
    assert list(values) == [1, 2, 3]

@check('requests')
def _():
    import requests
    request = requests.Request('GET', 'https://example.com/a', params={'b': 'c d'}).prepare()
    assert request.url == 'https://example.com/a?b=c+d'

@check('amiibo')
def _():
    from amiibo import AmiiboDump, AmiiboMasterKey

@check('https')
def _():
    # the app sets SSL_CERT_FILE, scripts must not need to name a certificate file
    import ssl
    context = ssl.create_default_context()
    assert context.verify_mode == ssl.CERT_REQUIRED and context.check_hostname
    assert context.cert_store_stats()['x509_ca'] > 50

@check('bitstring')
def _():
    from bitstring import BitArray
    assert BitArray(hex='0f').bin == '00001111'

@check('sslcrypto')
def _():
    import sslcrypto
    assert 'openssl' in repr(sslcrypto.ecc._backend)
    curve = sslcrypto.ecc.get_curve('secp128r1')
    private = curve.new_private_key()
    signature = curve.sign(b'data', private, recoverable=True)
    assert curve.recover(signature, b'data') == curve.private_to_public(private)

@check('pexpect')
def _():
    import pexpect

@check('colors')
def _():
    from colors import color
    assert color('x', fg='red') == '\x1b[31mx\x1b[0m'
"""
PYTHON_MODULES = ["pm3", "ssl", "sqlite3", "ctypes", "cryptography", "Cryptodome", "bitarray", "cffi",
                  "requests", "amiibo", "https", "bitstring", "sslcrypto", "pexpect", "colors"]

# run by the client after `hw connect` to the simulated reader
STREAM_TEST = r"""
import pm3
values = []
pm3.pm3().console_stream('hf tune --value -n 3', lambda text: values.append(text.strip()))
readings = [line for line in values if line.endswith('Vmax')]
print('STREAM-RESULT ' + ('ok' if len(readings) >= 3 else 'FAIL %r' % values))
"""

# (tool, arguments, regex the output must match)
TOOL_TESTS = [
    ("mfkey32v2", "12345678 1AD8DF2B 1D316024 620EF048 30D6CB07 C52077E2 837AC61A", r"Found Key: \[a0a1a2a3a4a5\]"),
    ("mfkey32nested", "5C467F63 4bbf8a12 abb30bd1 46033966 adc18162", r"Found Key: \[059e2905bfcc\]"),
    ("mfkey64", "9c599b32 82a4166c a1e458ce 6eea41e0 5cadf439", r"Found Key: \[ffffffffffff\]"),
    ("mfkey64", "14579f69 ce844261 f8049ccb 0525c84f 9431cc40 7093df99 9972428ce2e8523f456b99c831e769dced09 "
                "8ca6827b ab797fd369e8b93a86776b40dae3ef686efd c3c381ba 49e2c9def4868d1777670e584c27230286f4 "
                "fbdcd7c1 4abd964b07d3563aa066ed0a2eac7f6312bf 9f9149ea", r"Found Key: \[091e639cb715\]"),
    ("nonce2key", "e9cadd9c a8bf4a12 a020a8285858b090 050f010607060e07 5693be6c00000000",
     r"key recovered: fc00018778f7"),
    ("mf_nonce_brute", "9c599b32 5a920d85 1011 98d76b77 d6c6e870 0000 ca7e0b63 0111 3e709c8a",
     r"Key found \[.*ffffffffffff.*\]"),
    ("mf_nonce_brute", "96519578 d7e3c6ac 0011 cd311951 9da49e49 0010 2bb22e00 0100 a4f7f398",
     r"Key found \[.*3b7e4fd575ad.*\]"),
    ("staticnested_1nt", "5c467f63 0 456ace4e da53428d 1001", r"found 19823 keys"),
    ("staticnested_1nt", "5c467f63 0 e56f9fa2 7a9616b6 1110", r"found 34531 keys"),
    ("staticnested_2nt", "461dce03 7eef3586 7fa28c7e 322bc14d 7f62b3d6", r"\[ 2 \].*ffffffffff40.*"),
    # the next two work on the files the staticnested_1nt runs left behind
    ("staticnested_2x1nt_rf08s", "keys_5c467f63_00_456ace4e.dic keys_5c467f63_00_e56f9fa2.dic", None),
    ("staticnested_2x1nt_rf08s_1key", "456ace4e fffffffffff1 keys_5c467f63_00_e56f9fa2_filtered.dic",
     r"MATCH: key2=fffffffffff2"),
    ("mfd_aes_brute", "1629394800 bb6aea729414a5b1eff7b16328ce37fd "
                      "82f5f498dbc29f7570102397a2e5ef2b6dc14a864f665b3c54d11765af81e95c",
     r"261C07A23F2BC8262F69F10A5BDF3764"),
    ("mfd_aes_brute", "1546300800 3fda933e2953ca5e6cfbbf95d1b51ddf "
                      "97fe4b5de24188458d102959b888938c988e96fb98469ce7426f50f108eaa583",
     r"E757178E13516A4F3171BC6EA85E165A"),
    ("mfulc_des_brute", "-c F35C740106ECED87 E9E0DC67B35919FC 00000000000000000000000000000000 2 4",
     r"00000000404452420000000000000000"),
    ("mfulc_des_brute", "-c 49C1603621CCAA72 8122262EF5FA8DEB 48444C4A4044524200000000544E5846 3 4",
     r"48444C4A40445242204E4042544E5846"),
    ("mfulc_des_brute", "-r EC9C5CF763244367 2283BFE8DEBE1780922327794D0706EF 48444C4A4044524200000000544E5846 3 4",
     r"48444C4A40445242204E4042544E5846"),
    ("sma_multi", "ffffffffffffffff 1234567812345678 88c9d4466a501a87 dec2ee1b1c9276e9",
     r"key found \[.*4f794a463ff81d81.*\]"),
]

# forced hardnested cores, the client picks the best one by itself without a flag
SIMD = {
    "arm64-v8a": [("auto", ""), ("none", "--in")],
    "armeabi-v7a": [("auto", ""), ("neon", "--ie"), ("none", "--in")],
    "x86_64": [("auto", ""), ("avx2", "--i2"), ("avx", "--ia"), ("sse2", "--is"), ("mmx", "--im"), ("none", "--in")],
}

failures = []


def report(ok, name, detail="", started=None):
    took = f" ({time.time() - started:.0f}s)" if started else ""
    print(f"{'PASS' if ok else 'FAIL'}  {name}{took}", flush=True)
    if not ok:
        failures.append(name)
        print("\n".join("      " + line for line in detail.strip().splitlines()[-25:]), flush=True)


def plain(text):
    return re.sub(r"\x1b\[[0-9;]*m|\x1b\][^\x07]*\x07", "", text)


def execute(runtime, tool, arguments, timeout):
    """Returns the exit code and the output of one of the app's tools."""
    try:
        result = runtime.run(f"lib{tool}.so", arguments, timeout=timeout)
    except subprocess.TimeoutExpired:
        return None, f"no answer within {timeout}s"
    return result.returncode, plain(result.stdout + result.stderr)


def expect(runtime, name, tool, arguments, pattern, timeout):
    started = time.time()
    code, output = execute(runtime, tool, arguments, timeout)
    ok = re.search(pattern, output) is not None if pattern else code == 0
    report(ok, name, f"exit code {code}\n{output}", started)


def check_client(runtime, args):
    started = time.time()
    output = plain(runtime.client(["hw version"], timeout=args.timeout))
    wanted = ["Python script support..... present", "Lua script support........ present",
              "Python SWIG support....... present", "Lua SWIG support.......... present"]
    report(all(w in output for w in wanted), "client hw version", output, started)

    code, output = execute(runtime, "pm3icopyx", ["-c", "hw version"], args.timeout)
    report(all(w in output for w in wanted), "iCopy-X client hw version", f"exit code {code}\n{output}")

    # The launcher execs its program without the emulator, so it is given qemu itself. Its
    # input stays open until the client has left, closing it ends the session, as in the app.
    command = runtime.command("libpm3pty.so", ["-n", "--", *runtime.command("libpm3.so", [])])
    with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                          cwd=runtime.home) as process:
        watchdog = threading.Timer(args.timeout, process.kill)
        watchdog.start()
        process.stdin.write(b"rem pty-works\nquit\n")
        process.stdin.flush()
        output = process.stdout.read().decode(errors="replace")
        code = process.wait()
        watchdog.cancel()
    report(code == 0 and "remark: pty-works" in plain(output), "client on the terminal launcher",
           f"exit code {code}\n{output}")


def check_scripts(runtime, args):
    for directory, name, text in [("luascripts", "verify_test.lua", LUA_TEST),
                                  ("pyscripts", "verify_test.py", PYTHON_TEST)]:
        target = runtime.home / ".proxmark3" / directory
        target.mkdir(parents=True, exist_ok=True)
        (target / name).write_text(text)
    started = time.time()
    output = plain(runtime.client(["script run verify_test.lua"], timeout=args.timeout))
    report("LUA-RESULT ok" in output and "Compiler" in output, "Lua script", output, started)
    started = time.time()
    output = plain(runtime.client(["script run verify_test.py"], timeout=args.timeout))
    for module in PYTHON_MODULES:
        report(f"PY-RESULT ok {module}\n" in output, f"Python {module}", output, started)
    check_python3(runtime, args)
    check_connect(runtime, args)


def check_python3(runtime, args):
    # a path of the desktop source tree, resolved to the installed tools
    (runtime.home / "bits.txt").write_text("a5a5")
    code, output = execute(runtime, "pm3python", ["-Wignore::DeprecationWarning", "tools/rfidtest.py", "bits.txt", "a5"],
                           args.timeout)
    report(code == 0 and "Found" in output, "python3 runs tools/ scripts", f"exit code {code}\n{output}")
    code, output = execute(runtime, "pm3python", ["tools/pm3_edit_trace.py", "--help"], args.timeout)
    report(code == 0 and "trace" in output, "trace editor starts", f"exit code {code}\n{output}")


def check_connect(runtime, args):
    """`hw connect` as the app does it, and readings of `hf tune` reaching a script."""
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
    (runtime.home / ".proxmark3/pyscripts/verify_stream.py").write_text(STREAM_TEST)
    fake = subprocess.Popen([sys.executable, "-I", ROOT / "native/test/fake_pm3.py", "--tcp", str(port)],
                            stderr=subprocess.PIPE, stdout=subprocess.DEVNULL, text=True)
    try:
        fake.stderr.readline()
        threading.Thread(target=fake.stderr.read, daemon=True).start()
        started = time.time()
        output = plain(runtime.client([f"hw connect -p tcp:127.0.0.1:{port}", "script run verify_stream.py"],
                                      timeout=args.timeout))
    finally:
        fake.kill()
        fake.wait()
    report("OS........ Iceman/fake" in output, "hw connect shows the versions", output, started)
    report("STREAM-RESULT ok" in output, "hf tune readings reach a script", output)


def check_tools(runtime, args):
    for stale in runtime.home.glob("keys_*.dic"):
        stale.unlink()
    for number, (tool, arguments, pattern) in enumerate(TOOL_TESTS, 1):
        expect(runtime, f"{tool} (vector {number})", tool, arguments.split(), pattern, args.timeout)
        if tool == "staticnested_2x1nt_rf08s":
            filtered = runtime.home / "keys_5c467f63_00_456ace4e_filtered.dic"
            report(filtered.is_file() and "fffffffffff1" in filtered.read_text(), f"{tool} filtered keys")


def nrar_file(runtime, key, uid):
    """Reader authentications made by the upstream generator, which runs on the host."""
    path = runtime.home / f"hitag2_{uid}_nrar.txt"
    generator = UPSTREAM / "tools/hitag2crack/hitag2_gen_nRaR.py"
    path.write_bytes(subprocess.check_output([sys.executable, "-I", generator, key, uid, "32"]))
    return path.name


def check_hitag2(runtime, args):
    # ht2crack2: the full table needs over a terabyte, so as upstream only run up to the search
    for stale in runtime.home.glob("keystream*"):
        stale.unlink()
    code, output = execute(runtime, "ht2crack2gentest", ["1"], args.timeout)
    generated = sorted(runtime.home.glob("keystream*"))
    report(bool(generated), "ht2crack2gentest", f"exit code {code}\n{output}")
    if generated:
        match = re.match(r"keystream\.key-\w+\.uid-(\w+)\.nR-(\w+)", generated[0].name)
        expect(runtime, "ht2crack2search", "ht2crack2search", [generated[0].name, *match.groups()],
               r"searching on bit", args.timeout)

    name = nrar_file(runtime, "000102030405", "AABBCCDD")
    started = time.time()
    code, output = execute(runtime, "ht2crack3test", [name, "000102030405", "AABBCCDD"], args.timeout)
    report(code is not None and ("SUCCESS" in output or not output.strip()), "ht2crack3test",
           f"exit code {code}\n{output}", started)
    expect(runtime, "ht2crack3", "ht2crack3", ["AABBCCDD", name], r"key = 000102030405", args.timeout)

    name = nrar_file(runtime, "AABBCCDDEEFF", "12345678")
    arguments = ["-u", "12345678", "-n", name, "-N", "16", "-t", "500000"]
    # a statistical attack, upstream also retries it and ignores a miss
    for attempt in range(3):
        code, output = execute(runtime, "ht2crack4", arguments, args.timeout)
        if re.search(r"key = AABBCCDDEEFF", output):
            break
    report(re.search(r"key = AABBCCDDEEFF", output) is not None, "ht2crack4", f"exit code {code}\n{output}")

    expect(runtime, "ht2crack5", "ht2crack5", ["12345678", "71DA20AA", "7EFDF3FA", "2A4265F9", "59653B07"],
           r"Key: AABBCCDDEEFF", args.timeout)


def check_hardnested(runtime, args):
    for label, flag in SIMD[runtime.abi]:
        if args.simd and label not in args.simd.split(","):
            continue
        started = time.time()
        try:
            output = plain(runtime.client([f"hf mf hardnested -t --tk 000000000000 {flag}".strip()],
                                          timeout=args.timeout))
        except subprocess.TimeoutExpired:
            output = f"no answer within {args.timeout}s"
        core = re.search(r"threads and (\S+) SIMD core", output)
        report("found:" in output, f"hardnested {label}" + (f" [{core.group(1)} core]" if core else ""),
               output, started)


def check_align(args):
    """Every loadable segment of the 64-bit libraries, those inside the Python zip too, needs 16 KB."""
    import tempfile
    import zipfile
    readelf = next(args.ndk.glob("toolchains/llvm/prebuilt/*/bin/llvm-readelf"))
    with tempfile.TemporaryDirectory() as scratch:
        with zipfile.ZipFile(args.out / "assets/pm3" / f"python-{args.abi}.zip") as z:
            z.extractall(scratch, [n for n in z.namelist() if n.endswith(".so")])
        files = [*(args.out / "jniLibs" / args.abi).glob("*.so"), *Path(scratch).rglob("*.so")]
        bad = []
        for path in sorted(files):
            headers = subprocess.check_output([str(readelf), "-lW", str(path)], text=True)
            aligns = [int(line.split()[-1], 16) for line in headers.splitlines() if line.strip().startswith("LOAD")]
            if not aligns or min(aligns) < 0x4000:
                bad.append(f"{path.name}: {[hex(a) for a in aligns]}")
        required = args.abi != "armeabi-v7a"
        label = f"16 KB alignment, {len(files) - len(bad)} of {len(files)} libraries"
        if required:
            report(not bad, label, "\n".join(bad))
        else:
            print(f"INFO  {label} (not required for 32-bit)")


def check_sizes(args):
    import zipfile

    def mib(size):
        return f"{size / 1048576:8.1f} MiB"

    libraries = [p.stat().st_size for p in (args.out / "jniLibs" / args.abi).glob("*.so")]
    assets = args.out / "assets/pm3"
    python = (assets / f"python-{args.abi}.zip").stat().st_size
    shared = sum(p.stat().st_size for p in assets.rglob("*")
                 if p.is_file() and "firmware" not in p.parts and not p.name.startswith("python-"))
    stdlib = (assets / "python-stdlib.zip").stat().st_size
    with zipfile.ZipFile(assets / f"python-{args.abi}.zip") as z:
        unpacked = sum(i.file_size for i in z.infolist())
    print(f"INFO  jniLibs        {mib(sum(libraries))} in {len(libraries)} files")
    print(f"INFO  python-{args.abi}.zip {mib(python)} ({mib(unpacked).strip()} unpacked)")
    print(f"INFO  assets shared by all ABIs, without firmware {mib(shared + stdlib)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--abi", required=True, choices=emulate.IMAGES)
    parser.add_argument("--only", default=",".join(CHECKS), help="comma separated: " + ", ".join(CHECKS))
    parser.add_argument("--simd", help="hardnested cores to try, comma separated, default all")
    parser.add_argument("--out", type=Path, default=ROOT / "app/build/pm3")
    parser.add_argument("--cache", type=Path,
                        default=Path(os.environ.get("PM3_CACHE", Path.home() / ".cache/pm3-android")))
    parser.add_argument("--ndk", type=Path, help="default: $ANDROID_HOME/ndk/<version>")
    parser.add_argument("--timeout", type=int, default=3600, help="seconds per program run")
    args = parser.parse_args()
    args.out = args.out.resolve()
    only = args.only.split(",")
    unknown = set(only) - set(CHECKS)
    if unknown:
        parser.error(f"unknown check {sorted(unknown)}")
    if "align" in only and not args.ndk:
        sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or "/opt/android-sdk"
        args.ndk = Path(sdk) / "ndk/28.2.13676358"

    print(f"== {args.abi}")
    if set(only) - {"align", "sizes"}:
        # a directory of its own, so a run never sees another's files
        work = args.out / "verify" / args.abi
        shutil.rmtree(work, ignore_errors=True)
        runtime = emulate.Runtime(args.abi, args.out, work, emulate.sysroot(args.abi, args.cache))
        for name, check in [("client", check_client), ("scripts", check_scripts), ("tools", check_tools),
                            ("hitag2", check_hitag2), ("hardnested", check_hardnested)]:
            if name in only:
                check(runtime, args)
    if "align" in only:
        check_align(args)
    if "sizes" in only:
        check_sizes(args)
    if failures:
        print(f"{len(failures)} failed: {', '.join(failures)}")
        raise SystemExit(1)
    print("all checks passed")


if __name__ == "__main__":
    main()
