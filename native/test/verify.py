#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Checks a build made by native/build.py, one ABI at a time.

    python3 native/test/verify.py --abi armeabi-v7a [--only client,reader,scripts,...]

The binaries run under qemu-user, see emulate.py.  The expected answers are the
ones of tools/pm3_tests.sh in the Iceman submodule, others are marked below.
`reader` talks to the simulated reader of fake_pm3.py.  `bundle`, `align` and
`sizes` only read the build output.  Exits with 1 when a check fails.
"""

import argparse
import base64
import binascii
import json
import os
import re
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import zipfile
import zlib
from pathlib import Path

import emulate
from emulate import Terminal, plain

ROOT = Path(__file__).resolve().parents[2]
UPSTREAM = ROOT / "third_party/proxmark3"
sys.path.insert(0, str(ROOT / "native"))
import build  # noqa: E402  the list of tools

CHECKS = ["client", "reader", "scripts", "tools", "hitag2", "hardnested", "bundle", "align", "sizes"]
STATIC = {"bundle", "align", "sizes"}
FAKE_READER = Path(__file__).resolve().parent / "fake_pm3.py"
PING = "Ping response received"
CMD_QUIT_SESSION = 0x0113
CMD_VERSION = 0x0107
CMD_PING = 0x0109
CMD_LF_SAMPLING_GET_CONFIG = 0x0228
CMD_HF_MIFARE_WRITEBL_EX = 0x0629

LUA_TEST = """\
local cmds = require('pm3_cmd')
assert(cmds.CMD_PING, 'pm3_cmd')
-- a "pm3 ..." started from here must not write app events into the client's terminal
assert(os.getenv('PM3_APP_MARKERS') == nil and os.getenv('PM3_APP_SECRET') == nil, 'app events inherited')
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

@check('colors')
def _():
    from colors import color
    assert color('x', fg='red') == '\x1b[31mx\x1b[0m'

@check('https')
def _():
    # the app sets SSL_CERT_FILE, scripts must not need to name a certificate file
    import ssl
    context = ssl.create_default_context()
    assert context.verify_mode == ssl.CERT_REQUIRED and context.check_hostname
    assert context.cert_store_stats()['x509_ca'] > 50

@check('sslcrypto')
def _():
    import sslcrypto
    from sslcrypto.openssl import library
    assert 'openssl' in repr(sslcrypto.ecc._backend)
    # the app's OpenSSL, not whichever libcrypto the phone has
    assert library.lib._name == 'libcrypto_python.so', library.lib._name
    curve = sslcrypto.ecc.get_curve('secp256k1')
    private = curve.new_private_key()
    signature = curve.sign(b'message', private, recoverable=True)
    assert curve.recover(signature, b'message') == curve.private_to_public(private)

@check('bitstring')
def _():
    from bitstring import BitArray
    assert BitArray(hex='ff0').bin == '111111110000'

@check('pexpect')
def _():
    import pexpect, ptyprocess
    assert pexpect.__version__ == '4.8.0'

@check('pyaudio')
def _():
    import ctypes, pyaudio
    try:
        ctypes.CDLL('libaaudio.so')
    except OSError:
        return  # AAudio starts with Android 8, the ARMv7 system image is older
    pyaudio._aaudio()

@check('every module')
def _():
    import ctypes, importlib, importlib.util, os, pkgutil
    import Cryptodome
    dynload = os.path.join(os.environ['PYTHONHOME'], 'lib', 'python3.11', 'lib-dynload')
    names = [f.split('.')[0] for f in os.listdir(dynload) if f.endswith('.so')]
    assert len(names) > 40, names
    # pycryptodome's shared objects are plain libraries for ctypes, loaded below, not Python modules.
    # _IntegerGMP is its optional backend for libgmp, which Android does not have.
    names += [m.name for m in pkgutil.walk_packages(Cryptodome.__path__, 'Cryptodome.')
              if 'SelfTest' not in m.name and m.name != 'Cryptodome.Math._IntegerGMP'
              and not importlib.util.find_spec(m.name).origin.endswith('.so')]
    names += ['charset_normalizer', 'certifi', 'idna', 'urllib3', 'pycparser', 'pyaes', 'base58']
    for name in names:
        importlib.import_module(name)
    for folder, _, files in os.walk(os.path.dirname(Cryptodome.__file__)):
        for f in files:
            if f.endswith('.so'):
                ctypes.CDLL(os.path.join(folder, f))
"""
PYTHON_MODULES = ["pm3", "ssl", "sqlite3", "ctypes", "cryptography", "Cryptodome", "bitarray", "cffi",
                  "requests", "amiibo", "colors", "https", "sslcrypto", "bitstring", "pexpect", "pyaudio",
                  "every module"]

# upstream's tests of its Python tools, run by the python3 launcher as pm3_tests.sh runs them:
# (arguments of `python3`, regex the output must match)
SCRIPT_TESTS = [
    ("tools/xorcheck.py 04 00 80 64 ba", r"final LRC XOR byte value: 5A"),
    ("tools/findbits.py 73 0110010101110011", r"Match at bit 9: 011001010"),
    ("tools/findbits_test.py", r"(?m)^OK\s*$"),
    ("tools/dfc_converter_test.py", r"(?m)^OK\s*$"),
    ("tools/mfc/pm3_eml_mfd_test.py", r"(?m)^OK\s*$"),
    ("tools/recover_pk.py selftests", r"Tests:\s+\(\s*ok\s*\)"),
]

# run by the client after `hw connect` to the simulated reader
STREAM_TEST = """\
import pm3
values = []
pm3.pm3().console_stream('hf tune --value -n 3', lambda text: values.append(text.strip()))
readings = [line for line in values if line.endswith('Vmax')]
print('STREAM-RESULT ' + ('ok' if len(readings) >= 3 else 'FAIL %r' % values))
"""

# a PBM of one line of a specimen passport's machine readable zone, zlib and base64
MRZ_TEXT = "L898902C36UTO7408122F1204159ZE184226B<<<<<10"
MRZ_IMAGE = "eNrt1jGO4zYUBuDHcBEGW4RbbhNzjzBFkGwAR7pCjpAbpEjjBbgWBRdT+ko05gBzhOVigEw5NFKECwhi/kdJHsmTFCkDiIUxQ8v8yMf3SP3y/ev3739898PNa1rb2ta2trWtbW1r+48tkQy0J+VFIkMKH8F4akSsmuz3lHvSTjsRqXY6ih4doqPG4UfoDzq7mpp8yEkHDCUiBsgkk+4XiPEYYOQ0nnAmyp4ab/ARmyhyy9wpO3DG1UF1AgN3ijs0/g74kXENc40vXBMwgIyml9nrDv1zLnvVTZzBz32dVKYcDD5ik+TA3WVfuCbqnrlecQdz0XQTl8PIYQBwWWIUcH7JTctNVGNCocETLUbJGKrBKmZc7XLi/gVXcz9z+NHIgVYDV2OwsOSwjpGrKvkQrNXH9hzfmkO6+bXTHhw24pG3tXYpGSPu3U39tQqJvrWiTVWF/t+DJnGOZLCT+PsIDgPIuH+lbxfcozdm4rYbdQq7rVHgSB/iG7KcG8zdBbLIi5Q2GpmBVJLg0EXMcb5o9CCLwOFvhWQi/qnFMIFeETl6Q4LonbriInN3GIufW3AdIbD2BWcN8mvgEJ+JM3NuS8oROkgE5Svt/pHjKCRTFU63Ed8//Qv3dOHsxH03cF8ic5xMEksnteCqCpy1I6c8ac6YCyeYQyzw/IakHzj0iMIl5rqBO7qfh8WgCm+95PJEdDMqec6ZDlydwP2Bf5hDPbQjJ5K4b/+0mqudKpwGuQOHeH1C7oDomUPhRMmF8FMsEchcCAa9hPLouep89Zu7lDk4E8E9YanXXJT37V8dqhQc9sQVToaPWRYug8MzzKHMP8RxShqS10lgaXx+gMsz7oG5I3Nb5pI5nkZORnW8cDuEauD8x6yOhTuck7xwSG1OkG6P/r6A5cBacFzmkcucg2nBUWfUhQtKI5ioUnB8qhZOeftJaXDfmDZj+wqHMv8cSwRShcESNYgT4VTyNA/mdoOnd1s8wdvA3H7OaT1lpuBQlVTRzhqtyzl9yvjJmJnt51imBO7w4EswUAkbonmq7DQOpbhRzKHWwFXPnMKkz9FuUcI8uh04Q+B4RbxRqXwjw0aecF2UKVWIyNXqZhx9AScfwSF2Ycn5Zw4zSQNXzTi74IYpMXe1d3MOJ9GGT4IhLjMu6BlXwlk4O+NE5NyfuGFK4OJVZr7kcGZiojgzKz1wKHzmYkqFK8MWjs+GgdPgqhlXprRjbll3z2emNV/hoK+QZGeeaLrxPQ6IZMuNgEkh0zBdcFxSheMNqohj+Na0uAAGzlxWiuvlEFE7HEgsELfzhcsdF4LnQsAlXfP9xVWKcubq9Ya54R7smoxrDHWaH3KquRCbjPNgul7xJVZW59uhquL8zMy96eecwxNYNTjHHM6jJg0c8bAvOTNxeBN4wdWJr9fZjYAgXzjTIch4AkeqB9dEbAo4nF+4wQtXB355WHDIucLxS8XIYY4jZxK/PMzuO6RQN3Eq4t1KB8XHKzgT6nJ5BOwQrnIqb2IyXXHlTQxEQmGNHEYZOS7WxZtYqce1rW1ta1vb2tb2/29/Ax9gN1k="

# (tool, arguments, regex the output must match, exit code).  Vectors upstream does not have:
# mfkey32 is a second authentication of mfkey32v2's first nonce, made with Crypto1; sm computes
# what sma_multi recovers; mf_trace_brute's was made with crapto1, the upper bits 0007 because
# upstream only tries some; brute_key searches what mfd_aes_brute does.  Without a vector a tool
# has to start and explain itself.
TOOL_TESTS = [
    ("mfkey32", "12345678 1AD8DF2B 1D316024 620EF048 2963F723 5A9DB6F9", r"Found Key: \[a0a1a2a3a4a5\]", 0),
    ("mfkey32v2", "12345678 1AD8DF2B 1D316024 620EF048 30D6CB07 C52077E2 837AC61A", r"Found Key: \[a0a1a2a3a4a5\]", 0),
    ("mfkey32nested", "5C467F63 4bbf8a12 abb30bd1 46033966 adc18162", r"Found Key: \[059e2905bfcc\]", 0),
    ("mfkey64", "9c599b32 82a4166c a1e458ce 6eea41e0 5cadf439", r"Found Key: \[ffffffffffff\]", 0),
    ("mfkey64", "14579f69 ce844261 f8049ccb 0525c84f 9431cc40 7093df99 9972428ce2e8523f456b99c831e769dced09 "
                "8ca6827b ab797fd369e8b93a86776b40dae3ef686efd c3c381ba 49e2c9def4868d1777670e584c27230286f4 "
                "fbdcd7c1 4abd964b07d3563aa066ed0a2eac7f6312bf 9f9149ea", r"Found Key: \[091e639cb715\]", 0),
    ("nonce2key", "e9cadd9c a8bf4a12 a020a8285858b090 050f010607060e07 5693be6c00000000",
     r"key recovered: fc00018778f7", 0),
    ("mf_nonce_brute", "9c599b32 5a920d85 1011 98d76b77 d6c6e870 0000 ca7e0b63 0111 3e709c8a",
     r"Key found \[.*ffffffffffff.*\]", 0),
    ("mf_nonce_brute", "96519578 d7e3c6ac 0011 cd311951 9da49e49 0010 2bb22e00 0100 a4f7f398",
     r"Key found \[.*3b7e4fd575ad.*\]", 0),
    ("mf_trace_brute", "9c599b32 12345678 bdcc3854 0987591d 479d0a3a", r"Valid Key found \[ 000712345678 \]", 0),
    ("staticnested_0nt", "", r"Usage:", 1),
    ("staticnested_1nt", "5c467f63 0 456ace4e da53428d 1001", r"found 19823 keys", 0),
    ("staticnested_1nt", "5c467f63 0 e56f9fa2 7a9616b6 1110", r"found 34531 keys", 0),
    ("staticnested_2nt", "461dce03 7eef3586 7fa28c7e 322bc14d 7f62b3d6", r"\[ 2 \].*ffffffffff40.*", 0),
    # the next two work on the files the staticnested_1nt runs left behind
    ("staticnested_2x1nt_rf08s", "keys_5c467f63_00_456ace4e.dic keys_5c467f63_00_e56f9fa2.dic", None, 0),
    ("staticnested_2x1nt_rf08s_1key", "456ace4e fffffffffff1 keys_5c467f63_00_e56f9fa2_filtered.dic",
     r"MATCH: key2=fffffffffff2", 0),
    ("brute_key", "1629394800 bb6aea729414a5b1eff7b16328ce37fd "
                  "82f5f498dbc29f7570102397a2e5ef2b6dc14a864f665b3c54d11765af81e95c",
     r"key: 261c07a23f2bc8262f69f10a5bdf3764", 0),
    ("mfd_aes_brute", "1629394800 bb6aea729414a5b1eff7b16328ce37fd "
                      "82f5f498dbc29f7570102397a2e5ef2b6dc14a864f665b3c54d11765af81e95c",
     r"261C07A23F2BC8262F69F10A5BDF3764", 0),
    ("mfd_aes_brute", "1546300800 3fda933e2953ca5e6cfbbf95d1b51ddf "
                      "97fe4b5de24188458d102959b888938c988e96fb98469ce7426f50f108eaa583",
     r"E757178E13516A4F3171BC6EA85E165A", 0),
    ("mfd_multi_brute", "", r"Multi Brute tool", 1),
    ("mfulc_des_brute", "-c F35C740106ECED87 E9E0DC67B35919FC 00000000000000000000000000000000 2 4",
     r"00000000404452420000000000000000", 0),
    ("mfulc_des_brute", "-c 49C1603621CCAA72 8122262EF5FA8DEB 48444C4A4044524200000000544E5846 3 4",
     r"48444C4A40445242204E4042544E5846", 0),
    ("mfulc_des_brute", "-r EC9C5CF763244367 2283BFE8DEBE1780922327794D0706EF 48444C4A4044524200000000544E5846 3 4",
     r"48444C4A40445242204E4042544E5846", 0),
    ("cm", "", r"syntax: cm", 1),
    ("sm", "4f794a463ff81d81 ffffffffffffffff 1234567812345678",
     r"Ch: 88 c9 d4 46 6a 50 1a 87\s+Ci\+1: de c2 ee 1b 1c 92 76 e9", 0),
    ("sma", "", r"syntax: sma simulate", 1),
    ("sma_multi", "ffffffffffffffff 1234567812345678 88c9d4466a501a87 dec2ee1b1c9276e9",
     r"key found \[.*4f794a463ff81d81.*\]", 0),
]
HITAG2_TOOLS = {"ht2crack2gentest", "ht2crack2search", "ht2crack2search_multi", "ht2crack3test", "ht2crack3",
                "ht2crack4", "ht2crack5"}
# not run: it writes a table of over a terabyte and takes no arguments
UNRUN_TOOLS = {"ht2crack2buildtable"}

# forced hardnested cores, the client picks the best one by itself without a flag
SIMD = {
    "arm64-v8a": [("auto", ""), ("neon", "--ie"), ("none", "--in")],
    "armeabi-v7a": [("auto", ""), ("neon", "--ie"), ("none", "--in")],
    "x86_64": [("auto", ""), ("avx2", "--i2"), ("avx", "--ia"), ("sse2", "--is"), ("mmx", "--im"), ("none", "--in")],
}
CORE_NAMES = {"neon": "NEON", "none": "no", "avx2": "AVX2", "avx": "AVX", "sse2": "SSE2", "mmx": "MMX"}

failures = []


def report(ok, name, detail="", started=None):
    took = f" ({time.time() - started:.0f}s)" if started else ""
    print(f"{'PASS' if ok else 'FAIL'}  {name}{took}", flush=True)
    if not ok:
        failures.append(name)
        print("\n".join("      " + line for line in detail.strip().splitlines()[-25:]), flush=True)


def execute(runtime, tool, arguments, timeout, env=None):
    """Returns the exit code and the output of one of the app's tools."""
    try:
        result = runtime.run(f"lib{tool}.so", arguments, timeout=timeout, env=env)
    except subprocess.TimeoutExpired:
        return None, f"no answer within {timeout}s"
    return result.returncode, plain(result.stdout + result.stderr)


def expect(runtime, name, tool, arguments, pattern, code_wanted, timeout, env=None):
    started = time.time()
    code, output = execute(runtime, tool, arguments, timeout, env)
    ok = code == code_wanted and (pattern is None or re.search(pattern, output) is not None)
    report(ok, name, f"exit code {code}\n{output}", started)


def plot_problem(data, samples):
    """What keeps the app's Pm3Graph from reading this graph.bin, None when nothing does."""
    if len(data) < 112:
        return f"{len(data)} bytes, shorter than the header"
    magic, version, _, flags, length, demod = struct.unpack_from("<6I", data)
    markers = struct.unpack_from("<I", data, 108)[0]
    expected = 112 + 36 * markers + 4 * length * (2 if flags & 1 else 1) + demod
    if (magic, version) != (0x47334D50, 1):
        return f"magic {magic:#x}, version {version}"
    if length != samples or not samples:
        return f"{length} samples, the trace has {samples}"
    if len(data) != expected:
        return f"{len(data)} bytes, the header describes {expected}"
    return None


def newer_libc(runtime, args):
    """What to preload so that bash loads on the ARMv7 image, None on the others.

    The app needs API 26 and there is no ARMv7 image newer than 25. The one used here, API 24,
    lacks the API 26 versions of a few functions bash imports; empty ones stand in for them."""
    if args.abi != "armeabi-v7a":
        return None
    source = runtime.tmp / "newer-libc.c"
    source.write_text(OLD_IMAGE_STUB)
    library = runtime.tmp / "newer-libc.so"
    clang = next(args.ndk.glob("toolchains/llvm/prebuilt/*/bin/armv7a-linux-androideabi24-clang"))
    subprocess.run([str(clang), "-shared", "-fPIC", "-fno-builtin", "-o", str(library), str(source)], check=True)
    return {"LD_PRELOAD": str(library)}


def check_shell(runtime, args):
    """bash and awk, which the scripts of the tools directory need."""
    expect(runtime, "bash", "bash", ["-c", "x=6; echo $((x * 7)) ${BASH_VERSION%%.*}"], r"(?m)^42 5$", 0,
           args.timeout, newer_libc(runtime, args))
    expect(runtime, "awk", "awk", ['BEGIN { printf "%d %s\\n", 6 * 7, toupper("ok") }'], r"(?m)^42 OK$", 0,
           args.timeout)


OLD_IMAGE_STUB = """
#include <stddef.h>
void *getpwent(void) { return 0; }
void setpwent(void) {}
void endpwent(void) {}
void *getgrent(void) { return 0; }
void setgrent(void) {}
void endgrent(void) {}
int mblen(const char *s, size_t n) { return s && n && *s; }
char *nl_langinfo(int item) { return item == 1 /* CODESET */ ? "UTF-8" : ""; }
"""


def check_ocr(runtime, args):
    """Tesseract as the app runs it on a photo of a passport (MrzCamera.kt)."""
    image = runtime.tmp / "strip.pbm"
    image.write_bytes(zlib.decompress(base64.b64decode(MRZ_IMAGE)))
    base = runtime.tmp / "strip"
    arguments = [str(image), str(base), "--psm", "6", "-c",
                 "tessedit_char_whitelist=0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ<"]
    command = runtime.command("libtesseract.so", arguments, env={"TESSDATA_PREFIX": str(runtime.share / "tessdata")})
    started = time.time()
    result = subprocess.run(command, capture_output=True, text=True, timeout=args.timeout, cwd=runtime.user)
    text = base.with_suffix(".txt")
    read = "".join(text.read_text().split()) if text.is_file() else ""
    # this picture's font is not the OCR-B of passports and its O may be read as 0; the app takes a
    # read only when the check digits validate
    alike = str.maketrans("O", "0")
    report(result.returncode == 0 and read.translate(alike) == MRZ_TEXT.translate(alike),
           "OCR of a machine readable zone",
           f"exit code {result.returncode}, read {read!r}\n{result.stdout}{result.stderr}", started)


def check_client(runtime, args):
    started = time.time()
    output, code = runtime.session(["hw version"], timeout=args.timeout)
    output = plain(output)
    wanted = ["Python script support..... present", "Lua script support........ present",
              "Python SWIG support....... present", "Lua SWIG support.......... present"]
    report(code == 0 and all(w in output for w in wanted), "client hw version", output, started)

    # the plot file the app's oscilloscope reads
    trace = runtime.share / "traces/lf_EM4102-1.pm3"
    plot = runtime.gui / "graph.bin"
    plot.unlink(missing_ok=True)
    output, code = runtime.session([f"data load -f {trace}", "data gui export"], timeout=args.timeout)
    problem = plot_problem(plot.read_bytes() if plot.is_file() else b"", len(trace.read_text().split()))
    report(code == 0 and not problem, "data gui export writes the plot file", f"{problem}\n{plain(output)}")

    # the app builds its command list and completion from commands.json
    code, output = execute(runtime, "pm3", ["--fulltext"], args.timeout)
    listed = re.findall(r"^(\S.*?)[ \t]*\navailable offline:", output, re.M)
    known = json.loads((args.out / "assets/pm3/commands.json").read_text())["commands"]
    missing = [c for c in listed if c not in known and not c.endswith("help")]
    report(code == 0 and len(listed) > 900 and not missing, "commands.json lists every command of the client",
           f"exit code {code}, {len(listed)} commands, missing: {missing}")

    code, output = execute(runtime, "pm3icopyx", ["-c", "hw version"], args.timeout)
    # the iCopy-X build leaves EM4x50 out of `lf search`, the other build does not
    builds = [b"EM4x50 ID" in (runtime.lib / name).read_bytes() for name in ("libpm3.so", "libpm3icopyx.so")]
    report(code == 0 and builds == [True, False] and all(w in output for w in wanted), "iCopy-X client hw version",
           f"exit code {code}, EM4x50 in libpm3.so and libpm3icopyx.so: {builds}\n{output}")

    check_terminal(runtime, args)
    check_ocr(runtime, args)
    check_shell(runtime, args)


def check_terminal(runtime, args):
    """The launcher gives the client a terminal of the asked width that echoes nothing, since the
    app shows what it sends itself."""
    script = runtime.user / "pyscripts/verify_tty.py"
    script.parent.mkdir(parents=True, exist_ok=True)
    script.write_text("import os, sys\nprint('TTY', sys.stdin.isatty(), os.get_terminal_size().columns)\n")
    terminal = Terminal(runtime, timeout=args.timeout, columns=123)
    try:
        terminal.answer(command=False)
        size = terminal.run("script run verify_tty.py")
        remark = terminal.run("rem MARKER")
        _, code = terminal.quit()
    finally:
        terminal.kill()
    report(code == 0 and "TTY True 123" in size.text and remark.text.count("MARKER") == 1,
           "client on the terminal launcher", f"exit code {code}\n{size}\n{remark}")


PYTHON_READER_TEST = """\
import pm3
device = pm3.pm3()
device.console('hw ping -l 32', capture=True, quiet=True)
if 'content ( ok )' in device.grabbed_output:
    print('PY-RESULT ok reader')
else:
    print(repr(device.grabbed_output))
"""

LUA_READER_TEST = """\
local cmds = require('pm3_cmd')
core.clearCommandBuffer()
assert(core.SendCommandNG(cmds.CMD_PING, 'c0ffee00deadbeef'))
local response = assert(core.WaitForResponseTimeout(cmds.CMD_PING, 2000))
assert(response:find(string.char(0xc0, 0xff, 0xee, 0x00, 0xde, 0xad, 0xbe, 0xef), 1, true), 'ping payload')
print('LUA-RESULT ok reader')
"""

LUA_UNVERIFIED_TEST = """\
core.SendCommandNG(require('pm3_cmd').CMD_VERSION, '')
print('LUA-RESULT sent')
"""


class FakeReader:
    """fake_pm3.py as a process of its own, so that stopping it drops the link."""

    def __init__(self, *arguments):
        self.process = subprocess.Popen([sys.executable, "-B", str(FAKE_READER), *map(str, arguments)],
                                        stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
        first = self.process.stderr.readline()
        if "listening" not in first:
            self.stop()
            raise SystemExit(f"the simulated reader did not start: {first}{self.process.stderr.read()}")
        self.log = []
        self.collector = threading.Thread(target=lambda: self.log.extend(self.process.stderr), daemon=True)
        self.collector.start()

    def requests(self, command=None):
        """How often a command arrived, or any command."""
        wanted = "cmd 0x" if command is None else f"cmd 0x{command:04x} "
        return sum(wanted in line for line in list(self.log))

    def stop(self):
        self.process.kill()
        self.process.wait()

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.stop()


class SilentHost:
    """A TCP address that no longer answers: a listener whose queue is full, so the kernel drops
    further connection requests, as the network does for a host that is gone."""

    def __init__(self, port):
        self.server = socket.socket()
        self.server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.server.bind(("127.0.0.1", port))
        self.server.listen(0)
        self.fillers = []
        for _ in range(3):
            filler = socket.socket()
            filler.setblocking(False)
            filler.connect_ex(("127.0.0.1", port))
            self.fillers.append(filler)
        time.sleep(0.3)

    def close(self):
        for connection in [self.server, *self.fillers]:
            connection.close()


def free_port():
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


def check_session(runtime, args, name):
    """One run of the client from connecting over losing the link to quitting."""
    reader = FakeReader("--socket", name)
    terminal = Terminal(runtime, timeout=min(args.timeout, 120))

    def ping(line="hw ping"):
        answer = terminal.run(line)
        return answer, answer.status == 0 and PING in answer.text and answer.prompt.startswith("[usb]")

    try:
        answer = terminal.answer(command=False)
        report(answer.prompt.startswith("[offline"), "reader: the client starts offline", str(answer))
        answer = terminal.run("data load -f no-such-trace.pm3")
        report(answer.status not in (0, None), "reader: a failed command is reported", str(answer))

        answer = terminal.run(f"hw connect -p socket:{name}")
        wanted = {"pm5": "0", "rdv4": "1", "flash": "1", "smartcard": "1", "lf": "1", "hf14a": "1"}
        report(answer.status == 0 and wanted.items() <= answer.device.items() and answer.prompt.startswith("[usb]"),
               "reader: hw connect", str(answer))

        answer, ok = ping()
        report(ok, "reader: hw ping", str(answer))
        answer, ok = ping("hw ping -l 512")
        report(ok and "content ( ok )" in answer.text, "reader: hw ping with 512 bytes", str(answer))
        answer = terminal.run("hw version")
        report("Iceman/fake" in answer.text, "reader: hw version", str(answer))

        answer = terminal.run("hw disconnect")
        time.sleep(0.5)
        report(answer.status == 0 and "Disconnected" in answer.text and answer.prompt.startswith("[offline")
               and reader.requests(CMD_QUIT_SESSION) == 1, "reader: hw disconnect", f"{answer}\n{''.join(reader.log)}")
        answer = terminal.run("hw disconnect")
        report(answer.status == 0 and "Disconnected" not in answer.text,
               "reader: hw disconnect while offline", str(answer))

        connect = terminal.run("hw connect")
        answer, ok = ping()
        report(connect.status == 0 and ok, "reader: hw connect goes back to the last port", f"{connect}\n{answer}")

        # the reader drops the link on a reset, the client notices and reconnects by itself
        seen = f"{terminal.run('hw reset')}\n"
        for _ in range(10):
            time.sleep(1)
            answer, ok = ping()
            seen += f"{answer}\n"
            if ok:
                break
        report("OFFLINE" in seen and ok, "reader: a lost link comes back by itself", seen)

        # the reader is gone: disconnecting has to end the reconnecting
        connected = ok
        reader.stop()
        time.sleep(0.5)
        lost = terminal.run("rem gone")
        time.sleep(1)
        answer = terminal.run("hw disconnect")
        stopped = (connected and "OFFLINE" in lost.text and answer.status == 0
                   and answer.prompt.startswith("[offline"))
        report(stopped, "reader: hw disconnect while reconnecting", f"{lost}\n{answer}")
        reader = FakeReader("--socket", name)
        time.sleep(2)
        answer = terminal.run("rem back")
        report(stopped and reader.requests() == 0 and answer.prompt.startswith("[offline"),
               "reader: no reconnect after hw disconnect", f"{answer}\n{''.join(reader.log)}")
        connect = terminal.run("hw connect")
        answer, ok = ping()
        report(connect.status == 0 and ok, "reader: hw connect after that", f"{connect}\n{answer}")

        # hw connect while the background attempt is in the middle of its handshake
        reader.stop()
        time.sleep(0.5)
        lost = terminal.run("rem gone")
        reader = FakeReader("--socket", name, "--slow", "0.6")
        time.sleep(0.4)
        connect = terminal.run(f"hw connect -p socket:{name}")
        answer, ok = ping()
        report("OFFLINE" in lost.text and connect.status == 0 and ok, "reader: hw connect while reconnecting",
               f"{lost}\n{connect}\n{answer}")

        _, code = terminal.quit()
        report(ok and code == 0, "reader: quit while connected", f"exit code {code}")
    finally:
        terminal.kill()
        reader.stop()


def check_lost_link(runtime, args, name):
    """A link that drops while the client is idle, and one that comes back broken."""
    reader = FakeReader("--socket", name)
    terminal = Terminal(runtime, timeout=min(args.timeout, 120))
    try:
        terminal.answer(command=False)
        connected = terminal.run(f"hw connect -p socket:{name}").status == 0
        reader.stop()
        time.sleep(0.5)
        # the client has not noticed yet: this write is queued, and has to be dropped with the link
        write = terminal.run("hf mf wrbl --blk 4 -d 000102030405060708090a0b0c0d0e0f")
        reader = FakeReader("--socket", name)
        connect = terminal.run("hw connect")
        answer = terminal.run("hw ping")
        time.sleep(0.5)
        report(connected and connect.status == 0 and PING in answer.text
               and reader.requests(CMD_HF_MIFARE_WRITEBL_EX) == 0,
               "reader: a write queued on a lost link is not sent on the next one",
               f"{write}\n{connect}\n{answer}\n{''.join(reader.log)}")

        # something that accepts and closes, such as a port forward with no reader behind it
        reader.stop()
        reader = FakeReader("--socket", name, "--refuse")
        alive = True
        for number in range(40):
            answer = terminal.run(f"rem {number}")
            alive = answer.status == 0
            if not alive:
                break
        report(alive, "reader: a reconnect that keeps failing does not crash the client", str(answer))
        reader.stop()
        reader = FakeReader("--socket", name)
        connect = terminal.run("hw connect")
        answer = terminal.run("hw ping")
        report(alive and connect.status == 0 and PING in answer.text, "reader: and it connects again afterwards",
               f"{connect}\n{answer}")
    finally:
        terminal.kill()
        reader.stop()

    # commands that do not ask whether a device is there must not use the reconnect's link either
    (runtime.user / "luascripts").mkdir(parents=True, exist_ok=True)
    (runtime.user / "luascripts/verify_unverified.lua").write_text(LUA_UNVERIFIED_TEST)
    reader = FakeReader("--socket", name)
    terminal = Terminal(runtime, timeout=min(args.timeout, 120))
    try:
        terminal.answer(command=False)
        connected = terminal.run(f"hw connect -p socket:{name}").status == 0
        reader.stop()
        reader = FakeReader("--socket", name, "--mute")
        lost = terminal.run("rem gone")
        deadline = time.time() + 30
        while not reader.requests(CMD_PING) and time.time() < deadline:
            time.sleep(0.1)
        # the handshake now waits ten seconds for an answer
        script = terminal.run("script run verify_unverified.lua")
        search = terminal.run("lf search")
        time.sleep(0.5)
        report(connected and reader.requests(CMD_PING) and "LUA-RESULT sent" in script.text
               and not reader.requests(CMD_VERSION) and not reader.requests(CMD_LF_SAMPLING_GET_CONFIG),
               "reader: only the handshake goes over a link not yet verified",
               f"{lost}\n{script}\n{search}\n{''.join(reader.log)}")
    finally:
        terminal.kill()
        reader.stop()

    port = free_port()
    reader = FakeReader("--tcp", port)
    silent = None
    terminal = Terminal(runtime, timeout=60)
    try:
        terminal.answer(command=False)
        connected = terminal.run(f"hw connect -p tcp:127.0.0.1:{port}").status == 0
        reader.stop()
        silent = SilentHost(port)
        lost = terminal.run("rem gone")
        time.sleep(1)  # the background reconnect is now inside connect()
        started = time.time()
        answer = terminal.run("hw disconnect")
        took = time.time() - started
        report(connected and "OFFLINE" in lost.text and answer.status == 0 and took < 20,
               "reader: hw disconnect does not wait for a host that is gone", f"{took:.0f}s\n{lost}\n{answer}")
    finally:
        terminal.kill()
        reader.stop()
        if silent:
            silent.close()


def check_reader(runtime, args):
    name = f"pm3-verify-{runtime.abi}-{os.getpid()}"
    check_session(runtime, args, name)
    check_lost_link(runtime, args, name)

    def client(port, commands):
        return execute(runtime, "pm3", ["-p", port, "-c", commands], args.timeout)

    with FakeReader("--socket", name):
        code, output = client(f"socket:{name}", "hw ping")
        report(code == 0 and PING in output, "reader: -p socket: on the command line", f"exit code {code}\n{output}")

        for directory, script, text in [("pyscripts", "verify_reader.py", PYTHON_READER_TEST),
                                        ("luascripts", "verify_reader.lua", LUA_READER_TEST)]:
            target = runtime.user / directory
            target.mkdir(parents=True, exist_ok=True)
            (target / script).write_text(text)
            code, output = client(f"socket:{name}", f"script run {script}")
            language = "Python" if script.endswith(".py") else "Lua"
            report(code == 0 and "RESULT ok reader" in output, f"reader: {language} script talks to the reader",
                   f"exit code {code}\n{output}")

    with FakeReader("--socket", name, "--pieces"):
        code, output = client(f"socket:{name}", "hw ping -l 512;hw version")
        report(code == 0 and "content ( ok )" in output and "Iceman/fake" in output,
               "reader: replies that arrive in pieces", f"exit code {code}\n{output}")

    # the next write fails, which must not end the client with SIGPIPE
    with FakeReader("--socket", name, "--half-close"):
        code, output = client(f"socket:{name}", "hw reset;hw ping;hw ping;rem still-alive")
        report(code == 0 and "remark: still-alive" in output, "reader: a write to a closed link",
               f"exit code {code}\n{output}")

    port = free_port()
    with FakeReader("--tcp", port):
        code, output = client(f"tcp:127.0.0.1:{port}", "hw ping;hw disconnect;hw connect;hw ping")
        report(code == 0 and output.count(PING) == 2 and "Disconnected" in output,
               "reader: tcp: port, disconnect and connect again", f"exit code {code}\n{output}")


def mfc_dump():
    """A MIFARE Classic 1K dump with transport access bits."""
    data = bytearray()
    for sector in range(16):
        for block in range(4):
            if sector == 0 and block == 0:
                data += bytes.fromhex("01020304040804006263646566676869")
            elif block == 3:
                data += bytes.fromhex("a0a1a2a3a4a5ff078069b0b1b2b3b4b5")
            else:
                data += bytes([sector * 4 + block]) * 16
    return bytes(data)


def check_scripts(runtime, args):
    for directory, name, text in [("luascripts", "verify_test.lua", LUA_TEST),
                                  ("pyscripts", "verify_test.py", PYTHON_TEST)]:
        target = runtime.user / directory
        target.mkdir(parents=True, exist_ok=True)
        (target / name).write_text(text)
    started = time.time()
    output, code = runtime.session(["script run verify_test.lua"], timeout=args.timeout)
    output = plain(output)
    report(code == 0 and "LUA-RESULT ok" in output and "Compiler" in output, "Lua script", output, started)
    started = time.time()
    output, code = runtime.session(["script run verify_test.py"], timeout=args.timeout)
    output = plain(output)
    for module in PYTHON_MODULES:
        report(code == 0 and f"PY-RESULT ok {module}\n" in output, f"Python {module}", output, started)

    # two bundled scripts in the client, against known answers
    crc = f"{binascii.crc_hqx(bytes(range(1, 10)), 0):04X}"
    terminal = Terminal(runtime, timeout=args.timeout)
    try:
        terminal.answer(command=False)
        for line, pattern in [("data_hex_crc -d 010203040506070809", rf"CRC-16/XMODEM\s*\|\s*{crc}"),
                              ("../tools/recover_pk.py selftests", r"Tests:\s+\(\s*ok\s*\)")]:
            answer = terminal.run(f"script run {line}")
            report(answer.status == 0 and re.search(pattern, answer.text) is not None,
                   f"script run {line.split()[0]}", str(answer))
    finally:
        terminal.kill()
    check_python3(runtime, args)
    check_connect(runtime, args)


def check_python3(runtime, args):
    """The python3 the app puts on PATH: upstream's tests of its tools, and a few uses of them."""
    dump = runtime.user / "verify-dump.bin"
    dump.write_bytes(mfc_dump())
    (runtime.user / "bits.txt").write_text("a5a5")
    tests = [*SCRIPT_TESTS,
             (f"tools/mfc/pm3_mfdread.py {dump}",
              r"UID:\s+01020304[\s\S]*a0a1a2a3a4a5ff078069b0b1b2b3b4b5\s*║\s*001"),
             # a path of the desktop source tree, resolved to the installed tools
             ("-Wignore::DeprecationWarning tools/rfidtest.py bits.txt a5", r"Found"),
             ("tools/pm3_edit_trace.py --help", r"trace")]
    for line, pattern in tests:
        started = time.time()
        code, output = execute(runtime, "pm3python", line.split(), args.timeout)
        script = next(word for word in line.split() if word.endswith(".py"))
        report(code == 0 and re.search(pattern, output) is not None, f"python3 {script}",
               f"exit code {code}\n{output}", started)


def check_connect(runtime, args):
    """`hw connect` as the app does it, and readings of `hf tune` reaching a script."""
    (runtime.user / "pyscripts/verify_stream.py").write_text(STREAM_TEST)
    port = free_port()
    with FakeReader("--tcp", port):
        output, code = runtime.session([f"hw connect -p tcp:127.0.0.1:{port}", "script run verify_stream.py"],
                                      timeout=args.timeout)
    output = plain(output)
    report(code == 0 and "OS........ Iceman/fake" in output, "hw connect shows the versions", output)
    report("STREAM-RESULT ok" in output, "hf tune readings reach a script", output)


def check_tools(runtime, args):
    tools = set(build._tools())
    covered = {test[0] for test in TOOL_TESTS} | HITAG2_TOOLS | UNRUN_TOOLS
    report(covered == tools, "every shipped tool has a check",
           f"without: {sorted(tools - covered)}, not shipped: {sorted(covered - tools)}")
    for stale in runtime.user.glob("keys_*.dic"):
        stale.unlink()
    for number, (tool, arguments, pattern, code) in enumerate(TOOL_TESTS, 1):
        expect(runtime, f"{tool} (vector {number})", tool, arguments.split(), pattern, code, args.timeout)
        if tool == "staticnested_2x1nt_rf08s":
            filtered = runtime.user / "keys_5c467f63_00_456ace4e_filtered.dic"
            report(filtered.is_file() and "fffffffffff1" in filtered.read_text(), f"{tool} filtered keys")


def nrar_file(runtime, key, uid):
    """Reader authentications made by the upstream generator, which runs on the host."""
    path = runtime.user / f"hitag2_{uid}_nrar.txt"
    generator = UPSTREAM / "tools/hitag2crack/hitag2_gen_nRaR.py"
    path.write_bytes(subprocess.check_output([sys.executable, "-I", generator, key, uid, "32"]))
    return path.name


def keystream(key, uid, nr):
    """The words ht2crack2gentest has to write, from upstream's Python cipher on this computer."""
    script = ("import sys; sys.path.insert(0, sys.argv[1])\n"
              "from hitag2_gen_nRaR import hitag2, hitag2_init\n"
              "stream = hitag2(hitag2_init(*(int(a, 16) for a in sys.argv[2:])), 64 + 32 * 64)\n"
              "print(*(f'{(stream >> 32 * (63 - j)) & 0xffffffff:08X}' for j in range(64)))\n")
    return subprocess.check_output([sys.executable, "-I", "-B", "-c", script, UPSTREAM / "tools/hitag2crack",
                                    key, uid, nr], text=True).split()


def check_hitag2(runtime, args):
    # ht2crack2: the full table needs over a terabyte, so as upstream only run up to the search
    for stale in runtime.user.glob("keystream*"):
        stale.unlink()
    code, output = execute(runtime, "ht2crack2gentest", ["1"], args.timeout)
    generated = sorted(runtime.user.glob("keystream*"))
    match = re.fullmatch(r"keystream\.key-(\w+)\.uid-(\w+)\.nR-(\w+)", generated[0].name) if generated else None
    right = match and generated[0].read_text().split() == keystream(*match.groups())
    report(code == 0 and len(generated) == 1 and right, "ht2crack2gentest",
           f"exit code {code}, {[f.name for f in generated]}\n{output}")
    if match:
        arguments = [generated[0].name, *match.groups()[1:]]
        expect(runtime, "ht2crack2search", "ht2crack2search", arguments, r"searching on bit", 1, args.timeout)
        expect(runtime, "ht2crack2search_multi", "ht2crack2search_multi", arguments,
               r"Bruteforce using \d+ threads[\s\S]*cannot open table file", 1, args.timeout)

    name = nrar_file(runtime, "000102030405", "AABBCCDD")
    started = time.time()
    code, output = execute(runtime, "ht2crack3test", [name, "000102030405", "AABBCCDD"], args.timeout)
    report(code == 0 and output.count("SUCCESS!") == 32 and "FAIL!" not in output, "ht2crack3test",
           f"exit code {code}\n{output}", started)
    expect(runtime, "ht2crack3", "ht2crack3", ["AABBCCDD", name], r"key = 000102030405", 0, args.timeout)

    name = nrar_file(runtime, "AABBCCDDEEFF", "12345678")
    arguments = ["-u", "12345678", "-n", name, "-N", "16", "-t", "500000"]
    # a statistical attack, upstream also retries it and ignores a miss
    for attempt in range(3):
        code, output = execute(runtime, "ht2crack4", arguments, args.timeout)
        if re.search(r"key = AABBCCDDEEFF", output):
            break
    report(code == 0 and re.search(r"key = AABBCCDDEEFF", output) is not None, "ht2crack4",
           f"exit code {code}\n{output}")

    expect(runtime, "ht2crack5", "ht2crack5", ["12345678", "71DA20AA", "7EFDF3FA", "2A4265F9", "59653B07"],
           r"Key: AABBCCDDEEFF", 0, args.timeout)


def check_hardnested(runtime, args):
    for label, flag in SIMD[runtime.abi]:
        if args.simd and label not in args.simd.split(","):
            continue
        started = time.time()
        output, code = runtime.session([f"hf mf hardnested -t --tk 000000000000 {flag}".strip()],
                                      timeout=args.timeout)
        output = plain(output)
        core = re.search(r"threads and (\S+) SIMD core", output)
        core = core.group(1) if core else "unknown"
        right = core == CORE_NAMES[label] if label in CORE_NAMES else core not in ("no", "unknown")
        found = re.search(r"Key found:\s+000000000000", output) is not None
        report(code == 0 and right and found, f"hardnested {label} [{core} core]", output, started)


def required_libraries():
    return {*(f"lib{name}.so" for name in build.SHELL_PROGRAMS),
            "libpm3.so", "libpm3icopyx.so", "libpm3pty.so", "libpm3python.so", "libtesseract.so",
            "libpython3.11.so", "libpython3.so",
            "libcrypto_python.so", "libssl_python.so", "libsqlite3_python.so",
            *(f"lib{tool}.so" for tool in build._tools())}


def check_bundle(args):
    """The build output as the APK and the app get it."""
    lib = args.out / "jniLibs" / args.abi
    assets = args.out / "assets/pm3"
    manifest = json.loads((assets / "manifest.json").read_text())
    present = {path.name for path in lib.glob("*.so")}
    wanted = required_libraries()
    report(manifest["tools"] == sorted([*build._tools(), "tesseract", *build.SHELL_PROGRAMS]) and present == wanted,
           "the libraries and the manifest's list of tools",
           f"missing {sorted(wanted - present)}, unexpected {sorted(present - wanted)}")
    stale = [name for name, sha in manifest["files"].items()
             if not (assets / name).is_file() or build.sha256_file(assets / name) != sha]
    needed = {"share.zip", "commands.json", "python-stdlib.zip", f"python-{args.abi}.zip"}
    report(not stale and needed <= manifest["files"].keys(), "the assets match the manifest",
           f"differ: {stale}, not listed: {sorted(needed - manifest['files'].keys())}")

    with zipfile.ZipFile(assets / f"python-{args.abi}.zip") as z:
        names = set(z.namelist())
        files = {name: z.read(name) for name in names if name.endswith(".so")}
    # the modules of the pinned Python archive, as the build unpacked it
    unpacked = args.out / "work" / args.abi / "python/lib-dynload" / args.abi
    modules = {f"lib-dynload/{path.name}" for path in unpacked.glob("*.so")}
    report(modules and modules <= names, f"python-{args.abi}.zip has all of Python's extension modules",
           f"{len(modules)} unpacked, missing: {sorted(modules - names)}")
    files.update({path.name: path.read_bytes() for path in lib.glob("*.so")})
    machine = {"arm64-v8a": 183, "armeabi-v7a": 40, "x86_64": 62}[args.abi]
    wrong = [name for name, data in files.items()
             if data[:4] != b"\x7fELF" or struct.unpack_from("<H", data, 18)[0] != machine]
    report(not wrong, f"{len(files)} libraries are built for {args.abi}", "\n".join(wrong))
    cargo = os.environ.get("CARGO_HOME") or Path.home() / ".cargo"
    # folders of the checkout rather than the checkout: a short one, such as /src, is in ordinary text
    folders = [args.out / "work", cargo, ROOT / "native", ROOT / "third_party", ROOT / "app"]
    paths = [f"{folder}/".encode() for folder in folders]
    leaks = [name for name, data in files.items() if any(path in data for path in paths)]
    report(not leaks, "no library holds paths of the build machine", "\n".join(leaks))
    if args.abi == "x86_64":
        # left out when pycryptodome's setup.py probes a compiler that is not for x86
        x86 = [f"site-packages/Cryptodome/{m}.abi3.so" for m in ("Cipher/_raw_aesni", "Hash/_ghash_clmul")]
        report(all(name in names for name in x86), "pycryptodome's AES-NI and CLMUL modules", str(x86))

    with zipfile.ZipFile(assets / "share.zip") as z:
        shared = set(z.namelist())
    wanted = {"lualibs/pm3_cmd.lua", "lualibs/mfc_default_keys.lua"}
    for directory in ["dictionaries", "resources", "luascripts", "lualibs", "cmdscripts", "pyscripts"]:
        base = UPSTREAM / "client" / directory
        wanted |= {f"{directory}/{p.relative_to(base).as_posix()}" for p in base.rglob("*")
                   if p.is_file() and "__pycache__" not in p.parts}
    wanted |= {f"traces/{p.relative_to(UPSTREAM / 'traces').as_posix()}"
               for p in (UPSTREAM / "traces").rglob("*") if p.is_file()}
    wanted |= {f"tools/{p.name}" for folder in ("tools", "tools/mfc") for pattern in ("*.py", "*.sh")
               for p in (UPSTREAM / folder).glob(pattern) if p.is_file()}
    wanted |= {"tessdata/eng.traineddata"}
    missing = sorted(wanted - shared)
    report(not missing, f"share.zip has the {len(wanted)} scripts, dictionaries, resources and traces",
           "\n".join(missing))


def check_align(args):
    """Every loadable segment of the 64-bit libraries, those inside the Python zip too, needs 16 KB."""
    readelf = next(args.ndk.glob("toolchains/llvm/prebuilt/*/bin/llvm-readelf"))
    with tempfile.TemporaryDirectory() as scratch:
        with zipfile.ZipFile(args.out / "assets/pm3" / f"python-{args.abi}.zip") as z:
            z.extractall(scratch, [n for n in z.namelist() if n.endswith(".so")])
        files = [*(args.out / "jniLibs" / args.abi).glob("*.so"), *Path(scratch).rglob("*.so")]
        bad = sorted(required_libraries() - {path.name for path in files})
        for path in sorted(files):
            headers = subprocess.check_output([str(readelf), "-lW", str(path)], text=True)
            aligns = [int(line.split()[-1], 16) for line in headers.splitlines() if line.strip().startswith("LOAD")]
            if not aligns or min(aligns) < 0x4000:
                bad.append(f"{path.name}: {[hex(a) for a in aligns]}")
        label = f"16 KB alignment of {len(files)} libraries"
        if args.abi != "armeabi-v7a":
            report(not bad, label, "\n".join(bad))
        else:
            print(f"INFO  {label} is not required for 32-bit, {len(bad)} are not aligned")


def check_sizes(args):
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
    cores = [label for label, _ in SIMD[args.abi]]
    if args.simd and not set(args.simd.split(",")) <= set(cores):
        parser.error(f"--simd for {args.abi} takes {', '.join(cores)}")
    if not args.ndk:
        sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or "/opt/android-sdk"
        args.ndk = Path(sdk) / "ndk" / build.NDK_VERSION

    print(f"== {args.abi}")
    if set(only) - STATIC:
        # a directory of its own, so a run never sees another's files
        work = args.out / "verify" / args.abi
        shutil.rmtree(work, ignore_errors=True)
        runtime = emulate.Runtime(args.abi, args.out, work, emulate.sysroot(args.abi, args.cache))
        for name, check in [("client", check_client), ("reader", check_reader), ("scripts", check_scripts),
                            ("tools", check_tools), ("hitag2", check_hitag2), ("hardnested", check_hardnested)]:
            if name in only:
                check(runtime, args)
    for name, check in [("bundle", check_bundle), ("align", check_align), ("sizes", check_sizes)]:
        if name in only:
            check(args)
    if failures:
        print(f"{len(failures)} failed: {', '.join(failures)}")
        raise SystemExit(1)
    print("all checks passed")


if __name__ == "__main__":
    main()
