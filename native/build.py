#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Builds everything native the app ships, from pinned sources.

    python3 native/build.py --out app/build/pm3 [options]

    OUT/jniLibs/<abi>/lib*.so   client, terminal and python3 launchers, helper tools, Python
    OUT/assets/pm3/             scripts, dictionaries, firmware, Python modules

The Iceman sources are the third_party/proxmark3 submodule with
native/patches applied to a copy.

Needs: the Android SDK with NDK 28.2.13676358 and CMake, make, git, awk, bison, a
host C compiler, Rust
with the Android targets (for the Python `cryptography` module) and, for
firmware, arm-none-eabi-gcc with newlib (ccache, if present, speeds it up).
Downloads are pinned by SHA-256 and kept in --cache.  Every packaged .py is
compiled with a CPython 3.11 of this computer, the app's version: python3.11
from PATH, else a pinned download.
"""

from __future__ import annotations

import argparse
import contextlib
import hashlib
import inspect
import json
import lzma
import os
import platform
import re
import shutil
import struct
import subprocess
import sys
import tarfile
import time
import urllib.request
import zipfile
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

NATIVE = Path(__file__).resolve().parent
ROOT = NATIVE.parent
SUBMODULE = ROOT / "third_party" / "proxmark3"

NDK_VERSION = "28.2.13676358"
CMAKE_VERSION = "3.31.6"
API = 26
# clang fuses a*b+c into one instruction on 64-bit ARM, which rounds differently from an x86 desktop
FLOATS_AS_DESKTOP = "-ffp-contract=off"
PYTHON_TAG = "3.11"
# Programs that link the bundled Python look for it beside themselves.  LD_LIBRARY_PATH is not
# enough: the ARM translation of x86 Chromebooks and emulators ignores it.
BESIDE_ITSELF = "-Wl,-rpath,$ORIGIN"

ABIS = {
    "arm64-v8a": {"clang": "aarch64-linux-android", "host": "aarch64-linux-android",
                  "rust": "aarch64-linux-android", "bits": 64},
    "armeabi-v7a": {"clang": "armv7a-linux-androideabi", "host": "arm-linux-androideabi",
                    "rust": "armv7-linux-androideabi", "bits": 32},
    "x86_64": {"clang": "x86_64-linux-android", "host": "x86_64-linux-android",
               "rust": "x86_64-linux-android", "bits": 64},
}

# name: (file, sha256, urls)
_PYPI = "https://files.pythonhosted.org/packages/"
_MAVEN = ["https://repo1.maven.org/maven2/com/chaquo/python/target/3.11.17-0/",
          "https://maven-central.storage-download.googleapis.com/maven2/com/chaquo/python/target/3.11.17-0/"]


def _chaquopy(part, sha):
    name = f"target-3.11.17-0-{part}.zip"
    return (name, sha, [base + name for base in _MAVEN])


def _pypi(path, sha):
    return (path.rsplit("/", 1)[1], sha, [_PYPI + path])


PINS = {
    "lz4": ("lz4-1.10.0.tar.gz", "537512904744b35e232912055ccf8ec66d768639ff3abe5788d90d792ec5f48b",
            ["https://github.com/lz4/lz4/releases/download/v1.10.0/lz4-1.10.0.tar.gz"]),
    "bzip2": ("bzip2-1.0.8.tar.gz", "ab5a03176ee106d3f0fa90e381da478ddae405918153cca248e682cd0c4a2269",
              ["https://archive.ubuntu.com/ubuntu/pool/main/b/bzip2/bzip2_1.0.8.orig.tar.gz",
               "https://sourceware.org/pub/bzip2/bzip2-1.0.8.tar.gz"]),
    "libpng": ("libpng-1.6.44.tar.gz", "0ef5b633d0c65f780c4fced27ff832998e71478c13b45dfb6e94f23a82f64f7c",
               ["https://codeload.github.com/pnggroup/libpng/tar.gz/refs/tags/v1.6.44"]),
    "jpeg": ("libjpeg-turbo-3.1.0.tar.gz", "9564c72b1dfd1d6fe6274c5f95a8d989b59854575d4bbee44ade7bc17aa9bc93",
             ["https://github.com/libjpeg-turbo/libjpeg-turbo/releases/download/3.1.0/libjpeg-turbo-3.1.0.tar.gz"]),
    "gd": ("libgd-2.3.3.tar.gz", "dd3f1f0bb016edcc0b2d082e8229c822ad1d02223511997c80461481759b1ed2",
           ["https://github.com/libgd/libgd/releases/download/gd-2.3.3/libgd-2.3.3.tar.gz"]),
    "ffi": ("libffi-3.4.6.tar.gz", "b0dea9df23c863a7a50e825440f3ebffabd65df1497108e5d437747843895a4e",
            ["https://github.com/libffi/libffi/releases/download/v3.4.6/libffi-3.4.6.tar.gz"]),
    # OCR for the passport screen's camera, the engine the desktop ePassport viewer uses
    "leptonica": ("leptonica-1.85.0.tar.gz", "3745ae3bf271a6801a2292eead83ac926e3a9bc1bf622e9cd4dd0f3786e17205",
                  ["https://github.com/DanBloomberg/leptonica/releases/download/1.85.0/leptonica-1.85.0.tar.gz"]),
    "tesseract": ("tesseract-5.5.0.tar.gz", "f2fb34ca035b6d087a42875a35a7a5c4155fa9979c6132365b1e5a28ebc3fc11",
                  ["https://codeload.github.com/tesseract-ocr/tesseract/tar.gz/refs/tags/5.5.0"]),
    "tessdata-eng": ("eng.traineddata", "7d4322bd2a7749724879683fc3912cb542f19906c83bcc1a52132556427170b2",
                     ["https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/4.1.0/eng.traineddata"]),
    "py-arm64-v8a": _chaquopy("arm64-v8a", "399b58d04898f2c7d5f0044e141bdf3818552e538e5f36d06d7fe0bebc298582"),
    "py-armeabi-v7a": _chaquopy("armeabi-v7a", "7516b90fcb8a5a2df70e5f9899aab7e63fa43efa0455c3ba7b846ae54d70ee2c"),
    "py-x86_64": _chaquopy("x86_64", "a479a9c74ca9e900f30b6089ffd23a10d74fe7a9f427d967bceddf8f3fe206f1"),
    "py-stdlib": _chaquopy("stdlib-pyc", "5b853d5631b8f482f4f181af3d7b8162c17f440da5eafc5e1f64b23faf53f773"),
    # for the shell helpers of the tools directory, Android has neither
    "bash": ("bash-5.2.21.tar.xz", "ec21ab4efd6bd7a6e2802fbda622b81bfc43a8095d721234d4bf075797683014",
             ["https://archive.ubuntu.com/ubuntu/pool/main/b/bash/bash_5.2.21.orig.tar.xz"]),
    "awk": ("onetrueawk-20240728.tar.gz", "2d479817f95d5997fc4348ecebb1d8a1b25c81cebedb46ca4f59434247e08543",
            ["https://codeload.github.com/onetrueawk/awk/tar.gz/refs/tags/20240728"]),
    "cffi": _pypi("9e/ef/008a1939e372c06329a3fce4279c02f328488f3526744906eeec3da7ad5f/cffi-2.1.1.tar.gz",
                  "dd31f52ea1086513bb9df30f8fcee9b8918323ae067a3d5b78bc826a000712be"),
    "cryptography": _pypi("e5/a7/3c9b78fd33e9c264b88fb9233dba784eb3516c892386b404f93e4cb5c68b/cryptography-51.0.1.tar.gz",
                          "1f763c5bcb70bd3edcf94ba085ea576de3e1f8ca77703b7c06838a67762d7483"),
    "bitarray": _pypi("59/ce/15d484298062a4e190d09099e261c56a09ad7fcbba4835c240ac29e4f523/bitarray-3.13.0.tar.gz",
                      "b022a531f1010e01f9d7336760243429684f05e2499d5c4c2ce29edb08f30e53"),
    "pyaes": _pypi("44/66/2c17bae31c906613795711fc78045c285048168919ace2220daa372c7d72/pyaes-1.6.1.tar.gz",
                   "02c1b1405c38d3c370b085fb952dd8bea3fadcee6411ad99f312cc129c536d8f"),
    "pycryptodomex": _pypi("f3/c2/f5855412372e47d635599a97c00cfcf9fc40accac9436a11bf9ded19f859/pycryptodomex-3.24.2.tar.gz",
                           "e4dbc29e2575365d15e272f769329106277649aea081e2119cf43d66950f8f8f"),
}

# pure Python wheels, unpacked as they are
WHEELS = {
    "pycparser": _pypi("b6/ae/315bbeee126a769cbde43cf4908acb4b40408d8bf8bbf334dd7368d8dadf/pycparser-3.12-py3-none-any.whl",
                       "a076f3f489b39b43ed13563a1dafe42447445bec2e294154ec5c57fcdda4c85e"),
    "pyamiibo": _pypi("e1/71/bfe582bf46b7bec226309d11f8d7c0e274ab54892e860f2780f7676dd326/pyamiibo-0.2-py2.py3-none-any.whl",
                      "f5482eaeb653c6c7677f64e2b44f3d9a0a4b4f9d36dd0fb4b8b02839716ebf03"),
    "ansicolors": _pypi("53/18/a56e2fe47b259bb52201093a3a9d4a32014f9d85071ad07e9d60600890ca/ansicolors-1.1.8-py2.py3-none-any.whl",
                        "00d2dde5a675579325902536738dd27e4fac1fd68f773fe36c21044eb559e187"),
    "requests": _pypi("a0/f4/c67b0b3f1b9245e8d266f0f112c500d50e5b4e83cb6f3b71b6528104182a/requests-2.34.2-py3-none-any.whl",
                      "2a0d60c172f83ac6ab31e4554906c0f3b3588d37b5cb939b1c061f4907e278e0"),
    "urllib3": _pypi("2a/6c/4df62db7d535c9b55abf7dfc92f86f15234eb82f7f45ce9ffc2be9f70743/urllib3-2.8.1-py3-none-any.whl",
                     "12e17a1ecf5a4b92c85b50e43c624b039033bf0ffadb98f77cd8e53fa57b0435"),
    "idna": _pypi("30/a7/caf58945e4b58d65a2e1600a58874c054186ed409c4ea39de423a0862dcb/idna-3.22-py3-none-any.whl",
                  "31a31af1332d71003834bba75d6ace36b5c68932a27e803d745d3fb0e78988e4"),
    "charset-normalizer": _pypi("d2/0d/07ab8eb9b7015274353eac2add4067bde1ab1b51912bbae505392905eedd/charset_normalizer-3.5.3-py3-none-any.whl",
                                "96e268b0cbda016ac519513294fcd17032264085b600abaac58b93049477e132"),
    "certifi": _pypi("6d/39/5eec3296860b94ac20bb8ed807725b88f6adfab3f343df592afd975f5f86/certifi-2026.11.20-py3-none-any.whl",
                     "7422df25243767b9877031a2248cb14d09ddac9beee846f4cef3d5c9191d488f"),
    # tools/requirements.txt of the upstream tree, with what those need
    "bitstring": _pypi("59/bc/bbc41ad3546f23855a2c21dc6afcd8b148ccec2e51a5af145199abfa4b9e/bitstring-4.1.2-py3-none-any.whl",
                       "bc0dbdb282099d5c6fbf995cd7261449ddeb7bbf042996e503471a35eb2efaa3"),
    "sslcrypto": _pypi("1a/16/eceaf52870133a95e20948bf37fada551d7b1f555b96362d63bb826796bc/sslcrypto-5.3-py3-none-any.whl",
                       "c26787052d361d89fb5f6362624e068f86692c41218624d601939b8a42a19f05"),
    "base58": _pypi("09/b2/21ac9591f055acc145afead895edeb73bbd69d95cf366fc5c2233f2434cb/base58-1.0.3-py3-none-any.whl",
                    "6aa0553e477478993588303c54659d15e3c17ae062508c854a8b752d07c716bd"),
    "pexpect": _pypi("39/7b/88dbb785881c28a102619d46423cb853b46dbccc70d3ac362d99773a78ce/pexpect-4.8.0-py2.py3-none-any.whl",
                     "0b48a55dcb3c05f3329815901ea4fc1537514d6ba867a152b581d69ae3710937"),
    "ptyprocess": _pypi("22/a6/858897256d0deac81a172289110f31629fc4cee19b6f01283303e18c8db3/ptyprocess-0.7.0-py2.py3-none-any.whl",
                        "4b41f3967fce3af57cc7e94b888626c18bf37a083e3651ca8feeb66d492fef35"),
}

# a CPython of the app's version for this computer, to compile the packaged scripts
_HOST_PYTHON = {
    ("Linux", "x86_64"): ("x86_64-unknown-linux-gnu",
        "6a78032cebeff06793672347bb4001ce1a065485fbc9e89d20e19dceda8f6cf7"),
    ("Linux", "aarch64"): ("aarch64-unknown-linux-gnu",
        "cfb2a8e4b79e0fb1709e6f34af0dc7b8ade468b4599c956e198ec3c04b03b11d"),
    ("Darwin", "x86_64"): ("x86_64-apple-darwin",
        "b370904cf3103c2c11b41182353573f0a3dc7e07c1a72305729d785ae9b5ff22"),
    ("Darwin", "arm64"): ("aarch64-apple-darwin",
        "e83c85e65c3d0be71c2dd971d4e2fbc70768deebd958f8438fa3de5601fde6fc"),
}


def _host_python_pin():
    entry = _HOST_PYTHON.get((platform.system(), platform.machine()))
    if entry is None:
        raise SystemExit(f"python{PYTHON_TAG} is needed on PATH to check the packaged scripts")
    target, sha = entry
    name = f"cpython-3.11.12+20250409-{target}-install_only_stripped.tar.gz"
    return (name, sha, ["https://github.com/astral-sh/python-build-standalone/releases/download/20250409/" + name])


# to edit the prebuilt libpython, a tool of this computer that is not shipped
_HOST_PATCHELF = {
    ("Linux", "x86_64"): (
        "b3/d8/b261671a4064a145ae8129c5585ac79d121d852055043d03b66ee0aa4653/patchelf-0.19.3.0-py3-none-"
        "manylinux1_x86_64.manylinux_2_5_x86_64.musllinux_1_1_x86_64.whl",
        "1668a30fcc414debbb1604cd0a361b2f28a33a0ff6e74a74bc71766ee746e21f"),
    ("Linux", "aarch64"): (
        "3e/11/ae611ffc3ccf14bdf4baf5b22ddb853617376fe5aff132fa388bde06aad9/patchelf-0.19.3.0-py3-none-"
        "manylinux2014_aarch64.manylinux_2_17_aarch64.musllinux_1_1_aarch64.whl",
        "3c1cde40c0c5769415c29bcb510c6e529a061f4e11c91d4d74c367bf566d1d0c"),
    **dict.fromkeys([("Darwin", "x86_64"), ("Darwin", "arm64")], (
        "c3/6d/336e4a458bcd9465e185ad3c78d517af50a6d493561d636603571920cae7/patchelf-0.19.3.0-py3-none-"
        "macosx_10_9_universal2.whl",
        "2629e5caaba09fae3b577603c1729e56fe191382a8563dfa916b40167ca63045")),
}


# compiles every .py of the zips it is given, run by CPython 3.11
_COMPILE_CHECK = """
import sys, warnings, zipfile
warnings.simplefilter('ignore')
failed = []
for archive in sys.argv[1:]:
    with zipfile.ZipFile(archive) as z:
        for name in z.namelist():
            if name.endswith('.py'):
                try:
                    compile(z.read(name), name, 'exec', dont_inherit=True)
                except (SyntaxError, ValueError) as error:
                    failed.append(f'{archive}: {name}:{getattr(error, "lineno", "?")}: {error}')
sys.exit('\\n'.join(failed) if failed else 0)
"""


# name: (sources, extra include dirs, libraries); paths are relative to the upstream tree
_CRAPTO = ["common/crapto1/crypto1.c", "common/crapto1/crapto1.c", "common/bucketsort.c"]
_CARD_ONLY = _CRAPTO + ["tools/mfc/card_only/nested_util.c"]
_CARD_READER = _CRAPTO + ["tools/mfc/card_reader/iso14443crc.c", "tools/mfc/card_reader/sleep.c",
                          "common/util_posix.c"]
_AES_BRUTE = ["common/util_posix.c", "tools/mfd_aes_brute/randoms.c"]
_HT2 = ["tools/hitag2crack/common/ht2crackutils.c", "tools/hitag2crack/common/hitagcrypto.c"]
_CRYPTORF = ["common/cryptorf/cryptolib.c", "tools/cryptorf/util.c"]


def _tools():
    out = {}
    for name in ["nonce2key", "staticnested_0nt", "staticnested_1nt", "staticnested_2nt",
                 "staticnested_2x1nt_rf08s", "staticnested_2x1nt_rf08s_1key"]:
        out[name] = ([f"tools/mfc/card_only/{name}.c"] + _CARD_ONLY, [], [])
    for name in ["mfkey32", "mfkey32v2", "mfkey32nested", "mfkey64", "mf_nonce_brute", "mf_trace_brute"]:
        out[name] = ([f"tools/mfc/card_reader/{name}.c"] + _CARD_READER, [], [])
    for name in ["brute_key", "mfd_aes_brute", "mfd_multi_brute"]:
        out[name] = ([f"tools/mfd_aes_brute/{name}.c"] + _AES_BRUTE, ["common/mbedtls"], ["crypto"])
    out["mfulc_des_brute"] = (["tools/mfulc_des_brute/mfulc_des_brute.c"], [], ["crypto"])
    for name, src in [("cm", "cm.c"), ("sm", "sm.c"), ("sma", "sma.cpp"), ("sma_multi", "sma_multi.cpp")]:
        out[name] = ([f"tools/cryptorf/{src}"] + _CRYPTORF, ["common/cryptorf"], ["atomic"])
    for directory, names in [("crack2", ["ht2crack2buildtable", "ht2crack2search", "ht2crack2gentest",
                                         "ht2crack2search_multi"]),
                             ("crack3", ["ht2crack3", "ht2crack3test"]),
                             ("crack4", ["ht2crack4"]),
                             ("crack5", ["ht2crack5"])]:
        for name in names:
            out[name] = ([f"tools/hitag2crack/{directory}/{name}.c"] + _HT2, ["tools/hitag2crack/common"], [])
    return out


# built by shell_programs(); found by name like the tools
SHELL_PROGRAMS = ["awk", "bash"]


# Firmware builds.  Each also gets an image for every standalone mode the board can run; the
# 256K ones have no mode in their main firmware, as upstream builds them.  "flash_kb" is the
# smallest microcontroller flash the images fit, checked below (default 512, PM5 1024).  Left
# out on purpose: PM3OTHER (upstream's deprecated alias of PM3GENERIC), FPC_USART_DEV and BTADDON
# on non-RDV4 boards (developer wiring), and the PM5's CEPLOGIC logger and NO_LOWBATT_*
# preferences.
_GENERIC = ["PLATFORM=PM3GENERIC"]
_EASY = ["PLATFORM=PM3GENERIC", "LED_ORDER=PM3EASY"]
# what upstream's tools/build_all_firmwares.sh leaves out to fit 256K
_SMALL = ["PLATFORM_SIZE=256", "PLATFORM_EXTRAS=", "STANDALONE=", "SKIP_HITAG=1", "SKIP_LEGICRF=1", "SKIP_FELICA=1",
          "SKIP_EM4x50=1", "SKIP_EM4x70=1", "SKIP_ISO14443b=1", "SKIP_NFCBARCODE=1", "SKIP_ZX8211=1", "SKIP_LF=1",
          "SKIP_DESFIRE_SIM=1"]
# the app preselects these for a reader with 256K, so say what that costs
_SMALL_WARNING = ("To fit 256K this firmware leaves out all 125 kHz (LF) support, ISO14443-B, FeliCa, "
                  "LEGIC and Hitag, and the standalone modes.")
# upstream warns that such a board without the chip may not start
_NEEDS_FLASH_CHIP = "Only for boards that have the SPI flash chip. Flash the main firmware on its own first."
# upstream builds one image for both.  The iCopy-X's own software runs its own copy of the client,
# which refuses firmware of another version
_ICOPYX_WARNING = ("For a Proxmark3 Max or an iCopy-X. On an iCopy-X the device's own menus are expected to stop "
                   "working: the factory software is incompatible, and the open-source iCopy-X firmware "
                   "(github.com/lab-401/icopy-x) needs the Proxmark firmware that matches its client. There is no "
                   "factory image here to go back to. Flashing the bootloader also replaces the factory one.")
# upstream's README
_ULTIMATE_WARNING = ("Upstream calls Proxmark3 Ultimate support experimental (unknown hardware). "
                     "Use it at your own risk.")
# upstream's Getting_Started_With_PM5.md
_PM5_PORT = "Connect by the USB-C port next to the button, not the one on the side."
# upstream clocks the card and counts the radio with the same timer (TMR2), so the SAM loses its clock
_PM5_SAM = ("Reading cards through a SAM in the smart card slot (hf iclass, seos, mf or mfdes sam) is not "
            "expected to work with this firmware.")


def _platform(name, args, flash_kb=None, warning=None):
    spec = {"name": name, "args": args, "flash_kb": flash_kb or (1024 if "PLATFORM=PM5" in args else 512)}
    if warning:
        spec["warning"] = warning
    return spec


def _modded(board, board_name, args):
    """Clone boards with the SPI flash and/or smart card modifications."""
    return {
        f"{board}-flash": _platform(f"{board_name} with added SPI flash", [*args, "PLATFORM_EXTRAS=FLASH"],
                                    warning=_NEEDS_FLASH_CHIP),
        f"{board}-smartcard": _platform(f"{board_name} with added smart card slot",
                                        [*args, "PLATFORM_EXTRAS=SMARTCARD"]),
        f"{board}-flash-smartcard": _platform(f"{board_name} with added SPI flash and smart card slot",
                                              [*args, "PLATFORM_EXTRAS=FLASH SMARTCARD"],
                                              warning=_NEEDS_FLASH_CHIP),
    }


def _pm5():
    """The Proxmark5 with every combination of its add-on modules."""
    modules = [("BWM", "Wi-Fi/Bluetooth"), ("ICSD", "iCS Decoder"), ("SMARTCARD", "smart card")]
    platforms = {}
    for bits in range(2 ** len(modules)):
        fitted = [module for i, module in enumerate(modules) if bits & (1 << i)]
        extras = [token for token, _ in fitted]
        names = [name for _, name in fitted]
        name = "Proxmark5"
        if names:
            name += f" with {', '.join(names[:-1])}{' and ' if len(names) > 1 else ''}{names[-1]}"
            name += " modules" if len(names) > 1 else " module"
        args = ["PLATFORM=PM5", *([f"PLATFORM_EXTRAS={' '.join(extras)}"] if extras else [])]
        warning = f"{_PM5_PORT} {_PM5_SAM}" if "SMARTCARD" in extras else _PM5_PORT
        platforms["-".join(["pm5", *(token.lower() for token in extras)])] = _platform(name, args, warning=warning)
    return platforms


PLATFORMS = {
    "rdv4": _platform("Proxmark3 RDV4", ["PLATFORM=PM3RDV4"]),
    "rdv4-bt": _platform("Proxmark3 RDV4 with Blueshark", ["PLATFORM=PM3RDV4", "PLATFORM_EXTRAS=BTADDON"]),
    "generic": _platform("Proxmark3 generic (RDV1, RDV2, RDV3 clones)", _GENERIC),
    **_modded("generic", "Proxmark3 generic", _GENERIC),
    "generic-256": _platform("Proxmark3 generic with 256K flash", [*_GENERIC, *_SMALL], flash_kb=256,
                             warning=_SMALL_WARNING),
    "easy": _platform("Proxmark3 Easy", _EASY),
    **_modded("easy", "Proxmark3 Easy", _EASY),
    "easy-256": _platform("Proxmark3 Easy with 256K flash", [*_EASY, *_SMALL], flash_kb=256,
                          warning=_SMALL_WARNING),
    "icopyx": _platform("iCopy-X / Proxmark3 Max", ["PLATFORM=PM3ICOPYX", "PLATFORM_EXTRAS=FLASH"],
                        warning=_ICOPYX_WARNING),
    "ultimate": _platform("Proxmark3 Ultimate", ["PLATFORM=PM3ULTIMATE"], warning=_ULTIMATE_WARNING),
    **_pm5(),
}

# what a standalone mode needs, per the STANDALONE_MODES_REQ_* lists of Makefile.hal
MODE_REQUIREMENTS = {"FLASH": ("WITH_FLASH", "needs SPI flash"),
                     "BT": ("WITH_FPC_USART_HOST", "needs the Bluetooth add-on"),
                     "SMARTCARD": ("WITH_SMARTCARD", "needs a smart card slot")}
PM5_REASONS = {"needs the Bluetooth add-on": "needs the RDV4 Bluetooth add-on, which does not fit the Proxmark5"}
# modes upstream does not declare a requirement for, but which only compile for one chip
CHIP_MODES = {"GDB_GATEWAY": ("AT32", "Proxmark5 only")}
# offered everywhere, as upstream builds them, but their sources say this about other boards
MODE_WARNINGS = {mode: "Its author reports that it only works with the RDV4's antenna."
                 for mode in ["HF_DOEGOX_AUTH0", "HF_DOEGOX_COMMIT"]}
FIRMWARE_FORMAT = 2


def check_image(path, chip, flash_kb, bootloader):
    """The rules the client's flasher applies to an ELF file (client/src/flash.c).

    Returns how many bytes of flash the image reaches, counted from its start."""
    start, boot_size, magic = {"AT91": (0x00100000, 0x2000, b"PM3V"),
                               "AT32": (0x08000000, 0x4000, b"PM5V")}[chip]
    data = path.read_bytes()
    if data[:7] != b"\x7fELF\x01\x01\x01" or struct.unpack_from("<HH", data, 16) != (2, 40):
        raise SystemExit(f"{path}: not a 32 bit ARM executable")
    offset = struct.unpack_from("<I", data, 28)[0]
    count = struct.unpack_from("<H", data, 44)[0]
    low = start if bootloader else start + boot_size
    high = start + boot_size if bootloader else start + flash_kb * 1024
    last = low
    for i in range(count):
        kind, _, vaddr, paddr, filesz, memsz, flags, _ = struct.unpack_from("<8I", data, offset + 32 * i)
        if kind != 1 or not filesz:
            continue
        if filesz != memsz or paddr < last or paddr + filesz > high or (start <= vaddr < high and flags & 2):
            raise SystemExit(f"{path}: segment at {paddr:#x} (+{filesz:#x}) cannot be flashed into "
                             f"{low:#x}-{high:#x}")
        last = paddr + filesz
    if last == low:
        raise SystemExit(f"{path}: nothing to flash")
    if magic not in data:
        raise SystemExit(f"{path}: no {chip} version information")
    return last - start


# the documentation a desktop install ships, for the app's Documentation screen.
# Paths stay those of the repository, so links between the documents keep working.
DOC_TYPES = {".md", ".png", ".jpg", ".jpeg", ".gif", ".txt"}
DOC_EXTRAS = ["README.md", "CHANGELOG.md", "AUTHORS.md", "CONTRIBUTING.md", "SECURITY.md",
              "LICENSE.txt", "armsrc/Standalone/readme.md"]


def doc_files(source):
    """(path relative to the source tree, file)."""
    found = [p for p in (source / "doc").rglob("*") if p.suffix.lower() in DOC_TYPES]
    found += [source / name for name in DOC_EXTRAS]
    return [(p.relative_to(source).as_posix(), p) for p in sorted(found) if p.is_file()]


# the firmware trees are copied without these: nothing in them can end up in an image
NOT_FIRMWARE = ["client", "doc", "traces"]


def firmware_input(relative):
    """Whether a file of the patched tree can change a firmware image."""
    if {*NOT_FIRMWARE, "__pycache__"} & set(relative.parts):
        return False
    # of the host tools, the ARM build only runs these two
    return relative.parts[0] != "tools" or relative.parts[1:2] in [("mkversion.sh",), ("fpga_compress",)]


def log(message):
    print(f"[pm3] {message}", flush=True)


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True).encode()).hexdigest()


class Builder:
    def __init__(self, args):
        self.out = args.out.resolve()
        self.work = self.out / "work"
        self.cache = args.cache.resolve()
        self.logs = self.work / "logs"
        self.jobs = args.jobs
        self.abis = args.abis
        self.firmware_mode = args.firmware
        if self.abis:  # firmware and shared assets alone need no Android tools
            self.sdk = self._find_sdk(args.sdk)
            self.ndk = args.ndk.resolve() if args.ndk else self.sdk / "ndk" / NDK_VERSION
            if not (self.ndk / "build/cmake/android.toolchain.cmake").is_file():
                raise SystemExit(f"Android NDK not found at {self.ndk} (sdkmanager 'ndk;{NDK_VERSION}')")
            self.tc = next(self.ndk.glob("toolchains/llvm/prebuilt/*/bin"))
            self.cmake, self.ninja = self._find_cmake()
        # how things are built: a change to it has to rebuild them like a change to what is built
        ndk = [str(self.ndk), (self.ndk / "source.properties").read_text()] if self.abis else []
        self.recipe = digest([sha256_file(__file__), *ndk])
        self.src = self.work / "src"
        for directory in (self.work, self.cache, self.logs):
            directory.mkdir(parents=True, exist_ok=True)

    # ----------------------------------------------------------------- helpers

    @staticmethod
    def _find_sdk(explicit):
        candidates = [explicit, os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT")]
        properties = ROOT / "local.properties"
        if properties.is_file():
            match = re.search(r"^sdk\.dir=(.*)$", properties.read_text(), re.M)
            candidates.append(match and match.group(1).strip().replace("\\:", ":"))
        candidates.append(Path.home() / "Android/Sdk")
        candidates.append("/opt/android-sdk")
        for candidate in candidates:
            if candidate and Path(candidate).is_dir():
                return Path(candidate).resolve()
        raise SystemExit("Android SDK not found, set ANDROID_HOME or pass --sdk")

    def _find_cmake(self):
        # the version the build is tested with wins over newer ones the SDK happens to have
        versions = sorted(self.sdk.glob("cmake/*/bin/cmake"), key=lambda p: (
            p.parts[-3] == CMAKE_VERSION, [int(x) for x in re.findall(r"\d+", p.parts[-3])]))
        if versions:
            return str(versions[-1]), str(versions[-1].with_name("ninja"))
        cmake, ninja = shutil.which("cmake"), shutil.which("ninja")
        if not cmake or not ninja:
            raise SystemExit(f"cmake and ninja are needed (sdkmanager 'cmake;{CMAKE_VERSION}')")
        return cmake, ninja

    def run(self, cmd, name, cwd=None, env=None, quiet_failure=False, inherit=True):
        path = self.logs / f"{name}.log"
        full_env = dict(os.environ) if inherit else {}
        full_env.update(env or {})
        with open(path, "ab") as out:
            out.write(f"$ {' '.join(map(str, cmd))}\n".encode())
            out.flush()
            result = subprocess.run([str(c) for c in cmd], cwd=cwd, env=full_env, stdout=out,
                                    stderr=subprocess.STDOUT)
        if result.returncode != 0:
            if quiet_failure:
                return False
            tail = path.read_text(errors="replace").splitlines()[-60:]
            raise SystemExit("\n".join(tail) + f"\n[pm3] {name} failed, full log: {path}")
        return True

    def step(self, name, inputs, outputs, action):
        """Runs action unless it already ran with the same inputs and recipe."""
        stamp = self.work / "stamps" / name
        # not for the source, which the patches alone decide, nor the firmware, whose options are inputs
        key = digest([name, inputs] if name in ("source", "firmware") else [name, inputs, self.recipe])
        if stamp.is_file() and stamp.read_text() == key and all(Path(o).exists() for o in outputs):
            return key
        log(name)
        started = time.time()
        stamp.unlink(missing_ok=True)
        (self.logs / f"{name}.log").unlink(missing_ok=True)
        action()
        stamp.parent.mkdir(parents=True, exist_ok=True)
        stamp.write_text(key)
        log(f"{name} done in {time.time() - started:.0f}s")
        return key

    def fetch(self, pin):
        name, sha, urls = pin if isinstance(pin, tuple) else (PINS.get(pin) or WHEELS[pin])
        path = self.cache / name
        if path.is_file() and sha256_file(path) == sha:
            return path
        errors = []
        for attempt in range(3):
            for url in urls:
                try:
                    log(f"download {url}")
                    partial = path.with_suffix(path.suffix + ".part")
                    request = urllib.request.Request(url, headers={"User-Agent": "pm3-android-build"})
                    with urllib.request.urlopen(request, timeout=120) as response, open(partial, "wb") as f:
                        shutil.copyfileobj(response, f)
                    if sha256_file(partial) != sha:
                        raise ValueError("checksum mismatch")
                    partial.replace(path)
                    return path
                except Exception as error:  # try the next mirror
                    errors.append(f"{url}: {error}")
            time.sleep(10 * (attempt + 1))
        raise SystemExit("download failed:\n  " + "\n  ".join(errors))

    def unpack(self, pin, destination):
        """Unpacks an archive, dropping its single top level directory."""
        archive = self.fetch(pin)
        shutil.rmtree(destination, ignore_errors=True)
        staging = destination.with_name(destination.name + ".unpack")
        shutil.rmtree(staging, ignore_errors=True)
        staging.mkdir(parents=True)
        if archive.name.endswith((".zip", ".whl")):
            with zipfile.ZipFile(archive) as z:
                z.extractall(staging)
        else:
            with tarfile.open(archive) as t:
                if hasattr(tarfile, "data_filter"):
                    t.extractall(staging, filter="data")
                else:
                    t.extractall(staging)
        entries = list(staging.iterdir())
        if len(entries) == 1 and entries[0].is_dir() and not archive.name.endswith((".zip", ".whl")):
            entries[0].rename(destination)
            staging.rmdir()
        else:
            staging.rename(destination)
        return destination

    def cc(self, abi, cxx=False):
        return self.tc / f"{ABIS[abi]['clang']}{API}-clang{'++' if cxx else ''}"

    def prefix(self, abi):
        return self.work / abi / "prefix"

    # ------------------------------------------------------------------ source

    def source(self):
        if not (SUBMODULE / "client" / "CMakeLists.txt").is_file():
            raise SystemExit("third_party/proxmark3 is empty, run: git submodule update --init --depth 1")
        commit = subprocess.check_output(["git", "-C", str(SUBMODULE), "rev-parse", "HEAD"], text=True).strip()
        date = subprocess.check_output(["git", "-C", str(SUBMODULE), "log", "-1", "--format=%cd",
                                        "--date=format:%Y-%m-%d %H:%M:%S"], text=True).strip()
        patches = sorted((NATIVE / "patches").glob("*.patch"))
        inputs = [commit, [sha256_file(p) for p in patches]]

        def prepare():
            shutil.rmtree(self.src, ignore_errors=True)
            self.src.mkdir(parents=True)
            archive = self.work / "src.tar"
            self.run(["git", "-C", SUBMODULE, "archive", "--format=tar", "-o", archive, "HEAD"], "source")
            with tarfile.open(archive) as t:
                if hasattr(tarfile, "data_filter"):
                    t.extractall(self.src, filter="data")
                else:
                    t.extractall(self.src)
            archive.unlink()
            # keep git from treating the copy as part of the app's repository
            env = {"GIT_CEILING_DIRECTORIES": str(self.src.parent)}
            for patch in patches:
                self.run(["git", "apply", "--whitespace=nowarn", "-v", patch], "source", cwd=self.src, env=env)
            if 'app_marker("prompt")' not in (self.src / "client/src/pm3line.c").read_text():
                raise SystemExit("patches were not applied")
            # Lua libraries CMake declares but never builds
            client = self.src / "client"
            for script, data, target in [
                ("pm3_cmd_h2lua.awk", "../include/pm3_cmd.h", "lualibs/pm3_cmd.lua"),
                ("default_keys_dic2lua.awk", "dictionaries/mfc_default_keys.dic", "lualibs/mfc_default_keys.lua"),
            ]:
                text = subprocess.check_output(["awk", "-f", script, data], cwd=client)
                (client / target).write_bytes(text)

        key = self.step("source", inputs, [self.src / "client/lualibs/pm3_cmd.lua"], prepare)
        self.commit = commit
        self.version = f"Iceman/pocket/{commit[:8]}"
        self.version_env = {"PM3_VERSION_STRING": self.version, "PM3_VERSION_DATE": date}
        self.source_key = key

    # ------------------------------------------------------------ dependencies

    def archive_library(self, abi, name, source_dir, sources, headers, flags=()):
        build = self.work / abi / "build" / name
        shutil.rmtree(build, ignore_errors=True)
        build.mkdir(parents=True)
        objects = []
        for source in sources:
            obj = build / (Path(source).stem + ".o")
            self.run([self.cc(abi), "-O3", "-fPIC", *flags, "-c", source_dir / source, "-o", obj], f"{abi}-{name}")
            objects.append(obj)
        prefix = self.prefix(abi)
        (prefix / "lib").mkdir(parents=True, exist_ok=True)
        (prefix / "include").mkdir(parents=True, exist_ok=True)
        self.run([self.tc / "llvm-ar", "rcs", prefix / "lib" / f"lib{name}.a", *objects], f"{abi}-{name}")
        for header in headers:
            shutil.copy2(source_dir / header, prefix / "include")

    def cmake_install(self, abi, name, source_dir, args):
        build = self.work / abi / "build" / name
        shutil.rmtree(build, ignore_errors=True)
        self.run([self.cmake, "-S", source_dir, "-B", build, "-G", "Ninja",
                  f"-DCMAKE_MAKE_PROGRAM={self.ninja}",
                  f"-DCMAKE_TOOLCHAIN_FILE={self.ndk}/build/cmake/android.toolchain.cmake",
                  f"-DANDROID_ABI={abi}", f"-DANDROID_PLATFORM=android-{API}",
                  "-DCMAKE_BUILD_TYPE=Release", "-DCMAKE_POSITION_INDEPENDENT_CODE=ON",
                  "-DCMAKE_POLICY_VERSION_MINIMUM=3.5",
                  f"-DCMAKE_INSTALL_PREFIX={self.prefix(abi)}", "-DCMAKE_INSTALL_LIBDIR=lib",
                  # asserts hold __FILE__; the toolchain puts its own flags before these
                  *[f'-DCMAKE_{language}_FLAGS="-ffile-prefix-map={self.work}=pm3" {FLOATS_AS_DESKTOP}'
                    for language in ("C", "CXX")],
                  *args], f"{abi}-{name}")
        self.run([self.cmake, "--build", build, "--parallel", str(self.jobs)], f"{abi}-{name}")
        self.run([self.cmake, "--install", build], f"{abi}-{name}")

    def dependencies(self, abi):
        prefix = self.prefix(abi)
        sources = self.work / "deps"

        def lz4():
            src = self.unpack("lz4", sources / f"lz4-{abi}") / "lib"
            self.archive_library(abi, "lz4", src, ["lz4.c", "lz4hc.c", "lz4frame.c", "xxhash.c"],
                                 ["lz4.h", "lz4hc.h", "lz4frame.h"])

        def bzip2():
            src = self.unpack("bzip2", sources / f"bzip2-{abi}")
            self.archive_library(abi, "bz2", src, ["blocksort.c", "huffman.c", "crctable.c", "randtable.c",
                                                   "compress.c", "decompress.c", "bzlib.c"],
                                 ["bzlib.h"], ["-D_FILE_OFFSET_BITS=64"])

        def images():
            png = self.unpack("libpng", sources / f"libpng-{abi}")
            # libpng leaves NEON off on 32-bit ARM, the rest of the build takes it for granted
            neon = ["-DPNG_ARM_NEON=on"] if abi == "armeabi-v7a" else []
            self.cmake_install(abi, "png", png, ["-DPNG_SHARED=OFF", "-DPNG_STATIC=ON", "-DPNG_TESTS=OFF",
                                                 "-DPNG_TOOLS=OFF", *neon])
            jpeg = self.unpack("jpeg", sources / f"jpeg-{abi}")
            # x86_64 is assembled by the NDK's yasm; without SIMD the build fails, not just slows down
            self.cmake_install(abi, "jpeg", jpeg, ["-DENABLE_SHARED=OFF", "-DENABLE_STATIC=ON",
                                                   "-DWITH_TURBOJPEG=OFF", "-DREQUIRE_SIMD=ON"])
            gd = self.unpack("gd", sources / f"gd-{abi}")
            self.cmake_install(abi, "gd", gd, [
                "-DBUILD_SHARED_LIBS=OFF", "-DBUILD_STATIC_LIBS=ON", "-DENABLE_CPP=OFF", "-DBUILD_TEST=OFF",
                "-DENABLE_PNG=ON", "-DENABLE_JPEG=ON",
                f"-DPNG_LIBRARY={prefix}/lib/libpng16.a", f"-DPNG_PNG_INCLUDE_DIR={prefix}/include",
                f"-DJPEG_LIBRARY={prefix}/lib/libjpeg.a", f"-DJPEG_INCLUDE_DIR={prefix}/include",
                "-DCMAKE_FIND_ROOT_PATH_MODE_INCLUDE=BOTH", "-DCMAKE_FIND_ROOT_PATH_MODE_LIBRARY=BOTH"])
            config = (self.work / abi / "build/gd/src/config.h")
            text = config.read_text() if config.is_file() else ""
            if "#define HAVE_LIBPNG" not in text or "#define HAVE_LIBJPEG" not in text:
                raise SystemExit("libgd was built without PNG or JPEG support")
            (prefix / "lib/pkgconfig").mkdir(parents=True, exist_ok=True)
            (prefix / "lib/pkgconfig/gdlib.pc").write_text(
                f"libdir={prefix}/lib\nincludedir={prefix}/include\n\n"
                "Name: gd\nDescription: libgd\nVersion: 2.3.3\n"
                "Libs: -L${libdir} -lgd -lpng16 -ljpeg -lz\nCflags: -I${includedir}\n")

        def ffi():
            src = self.unpack("ffi", sources / f"ffi-{abi}")
            build = self.work / abi / "build/ffi"
            shutil.rmtree(build, ignore_errors=True)
            build.mkdir(parents=True)
            env = {"CC": str(self.cc(abi)), "CXX": str(self.cc(abi, True)), "AR": str(self.tc / "llvm-ar"),
                   "RANLIB": str(self.tc / "llvm-ranlib"), "STRIP": str(self.tc / "llvm-strip")}
            self.run([src / "configure", f"--host={ABIS[abi]['host']}", "--disable-shared", "--enable-static",
                      "--with-pic", "--disable-docs", f"--prefix={prefix}"], f"{abi}-ffi", cwd=build, env=env)
            self.run(["make", f"-j{self.jobs}", "install"], f"{abi}-ffi", cwd=build, env=env)

        def python():
            root = self.unpack(f"py-{abi}", self.work / abi / "python")
            (prefix / "lib/pkgconfig").mkdir(parents=True, exist_ok=True)
            (prefix / "lib/pkgconfig/python3-embed.pc").write_text(
                f"libdir={root}/jniLibs/{abi}\nincludedir={root}/include\n\n"
                f"Name: Python\nDescription: CPython embed\nVersion: {PYTHON_TAG}\n"
                f"Libs: -L${{libdir}} -lpython{PYTHON_TAG}\nCflags: -I${{includedir}}/python{PYTHON_TAG}\n")

        keys = [
            self.step(f"{abi}-lz4", PINS["lz4"][1], [prefix / "lib/liblz4.a"], lz4),
            self.step(f"{abi}-bzip2", PINS["bzip2"][1], [prefix / "lib/libbz2.a"], bzip2),
            self.step(f"{abi}-images", [PINS["libpng"][1], PINS["jpeg"][1], PINS["gd"][1], FLOATS_AS_DESKTOP],
                      [prefix / "lib/libgd.a", prefix / "lib/pkgconfig/gdlib.pc"], images),
            self.step(f"{abi}-ffi", PINS["ffi"][1], [prefix / "lib/libffi.a"], ffi),
            self.step(f"{abi}-python", PINS[f"py-{abi}"][1], [prefix / "lib/pkgconfig/python3-embed.pc"], python),
        ]
        return digest(keys)

    # ------------------------------------------------------------------ client

    def client(self, abi, variant, deps_key):
        build = self.work / abi / f"client-{variant}"
        binary = build / "proxmark3"
        prefix = self.prefix(abi)
        platform = "PM3ICOPYX" if variant == "icopyx" else "PM3RDV4"

        def compile_client():
            env = {"PKG_CONFIG_LIBDIR": str(prefix / "lib/pkgconfig"), "PKG_CONFIG_PATH": "",
                   "PKG_CONFIG_SYSROOT_DIR": "", **self.version_env}
            shutil.rmtree(build, ignore_errors=True)
            self.run([self.cmake, "-S", self.src / "client", "-B", build, "-G", "Ninja",
                      f"-DCMAKE_MAKE_PROGRAM={self.ninja}",
                      f"-DCMAKE_TOOLCHAIN_FILE={self.ndk}/build/cmake/android.toolchain.cmake",
                      f"-DANDROID_ABI={abi}", f"-DANDROID_PLATFORM=android-{API}",
                      "-DANDROID_STL=c++_static", "-DCMAKE_BUILD_TYPE=Release", f"-DPLATFORM={platform}",
                      "-DPM3_PREBUILT_DEPS=1", "-DPM3_APP_GUI=1", "-DSKIPQT=1", "-DSKIPBT=1",
                      "-DSKIPREADLINE=1", "-DSKIPLINENOISE=1", "-DSKIPPTHREAD=1",
                      "-DSKIPJANSSONSYSTEM=1", "-DSKIPWHEREAMISYSTEM=1",
                      f"-DBZIP2_INCLUDE_DIR={prefix}/include", f"-DBZIP2_LIBRARY_RELEASE={prefix}/lib/libbz2.a",
                      f"-DLZ4_INCLUDE_DIRS={prefix}/include", f"-DLZ4_LIBRARIES={prefix}/lib/liblz4.a",
                      # char is signed as on x86 desktops, the client relies on it in places
                      f"-DCMAKE_C_FLAGS=-fsigned-char {FLOATS_AS_DESKTOP} -Wno-error=unused-but-set-variable",
                      f"-DCMAKE_CXX_FLAGS=-fsigned-char {FLOATS_AS_DESKTOP}",
                      # quoted for the shell ninja starts, which would expand $ORIGIN to nothing
                      f"-DCMAKE_EXE_LINKER_FLAGS=-Wl,-z,max-page-size=16384 '{BESIDE_ITSELF}'"],
                     f"{abi}-client-{variant}", env=env)
            self.run([self.cmake, "--build", build, "--parallel", str(self.jobs), "--target", "proxmark3"],
                     f"{abi}-client-{variant}", env=env)
            summary = (self.logs / f"{abi}-client-{variant}.log").read_text(errors="replace")
            for feature in ["GD library", "Python3 library", "Lua SWIG", "Python SWIG"]:
                if re.search(rf"{feature}:\s*.*(not found|disabled|skipped)", summary, re.I):
                    raise SystemExit(f"client built without {feature}, see the {abi}-client-{variant} log")

        return self.step(f"{abi}-client-{variant}",
                         [self.source_key, deps_key, platform, "signed-char", FLOATS_AS_DESKTOP],
                         [binary], compile_client)

    # ---------------------------------------------------------- launcher, tools

    def launcher(self, abi):
        binary = self.work / abi / "pm3pty"
        source = NATIVE / "src/pm3pty.c"

        def compile_launcher():
            self.run([self.cc(abi), "-O2", "-Wall", "-Wextra", "-Werror", "-fPIE", "-pie",
                      "-Wl,-z,max-page-size=16384", source, "-o", binary], f"{abi}-pm3pty")

        return self.step(f"{abi}-pm3pty", sha256_file(source), [binary], compile_launcher)

    def tools(self, abi, deps_key):
        out = self.work / abi / "tools"
        tools = _tools()
        python = self.work / abi / "python"

        def compile_tools():
            shutil.rmtree(out, ignore_errors=True)
            out.mkdir(parents=True)
            for name, (sources, includes, libraries) in tools.items():
                cxx = any(s.endswith(".cpp") for s in sources)
                flags = ["-O3", "-D_GNU_SOURCE", "-fsigned-char", FLOATS_AS_DESKTOP, "-fPIE", "-pie",
                         "-Wl,-z,max-page-size=16384"]
                for directory in ["include", "common", "common/mbedtls", "tools/mfc/card_only",
                                  "tools/mfc/card_reader", "tools/mfd_aes_brute", *includes]:
                    flags.append(f"-I{self.src / directory}")
                libs = ["-lm"]
                if "crypto" in libraries:
                    flags.append(f"-I{python / 'include'}")
                    libs += [f"-L{python}/jniLibs/{abi}", "-lcrypto_python", "-Wno-deprecated-declarations"]
                if "atomic" in libraries:
                    libs.append("-latomic")
                if cxx:
                    libs.append("-static-libstdc++")
                objects = []
                for source in sources:
                    obj = out / f"{name}-{Path(source).stem}.o"
                    compiler = self.cc(abi, source.endswith(".cpp"))
                    compile_flags = [f for f in flags if f != "-pie" and not f.startswith("-Wl,")]
                    self.run([compiler, *compile_flags, "-c", self.src / source, "-o", obj], f"{abi}-tools")
                    objects.append(obj)
                self.run([self.cc(abi, cxx), "-fPIE", "-pie", "-Wl,-z,max-page-size=16384", *objects, *libs,
                          "-o", out / name], f"{abi}-tools")
                for obj in objects:
                    obj.unlink()

        inputs = [self.source_key, deps_key, {k: v for k, v in tools.items()}, "signed-char", FLOATS_AS_DESKTOP]
        return self.step(f"{abi}-tools", inputs, [out / n for n in tools], compile_tools)

    def shell_programs(self, abi):
        """bash and awk, which the desktop has and the tools directory's scripts use."""
        out = self.work / abi / "shell"
        sources = self.work / "deps"

        def compile_programs():
            shutil.rmtree(out, ignore_errors=True)
            out.mkdir(parents=True)

            awk = self.unpack("awk", sources / f"awk-{abi}")
            host = os.environ.get("HOSTCC", "cc")
            self.run(["bison", "-d", "-o", "awkgram.tab.c", "awkgram.y"], f"{abi}-shell", cwd=awk)
            self.run([host, "-O2", "maketab.c", "-o", "maketab"], f"{abi}-shell", cwd=awk)
            table = subprocess.check_output([str(awk / "maketab"), "awkgram.tab.h"], cwd=awk)
            (awk / "proctab.c").write_bytes(table)
            files = ["awkgram.tab.c", "b.c", "lex.c", "lib.c", "main.c", "parse.c", "proctab.c", "run.c", "tran.c"]
            self.run([self.cc(abi), "-O2", "-fPIE", "-pie", "-Wl,-z,max-page-size=16384", "-I.", *files,
                      "-lm", "-o", out / "awk"], f"{abi}-shell", cwd=awk)

            bash = self.unpack("bash", sources / f"bash-{abi}")
            build = self.work / abi / "build/bash"
            shutil.rmtree(build, ignore_errors=True)
            build.mkdir(parents=True)
            # written for older compilers
            quiet = "-O2 -std=gnu89 -w"
            env = {"CC": str(self.cc(abi)), "AR": str(self.tc / "llvm-ar"), "RANLIB": str(self.tc / "llvm-ranlib"),
                   "CC_FOR_BUILD": host, "CFLAGS_FOR_BUILD": quiet,
                   "CFLAGS": f"{quiet} -Wno-implicit-function-declaration -Wno-int-conversion",
                   "LDFLAGS": "-Wl,-z,max-page-size=16384",
                   # what configure cannot find out when cross compiling; its guess for getcwd
                   # makes bash walk the parent directories, which an app may not read
                   "bash_cv_getcwd_malloc": "yes", "bash_cv_job_control_missing": "present",
                   "bash_cv_sys_named_pipes": "present", "bash_cv_func_sigsetjmp": "present",
                   "bash_cv_dev_fd": "standard", "bash_cv_dev_stdin": "present"}
            self.run([bash / "configure", f"--host={ABIS[abi]['host']}", "--without-bash-malloc", "--disable-nls"],
                     f"{abi}-shell", cwd=build, env=env)
            self.run(["make", f"-j{self.jobs}"], f"{abi}-shell", cwd=build, env=env)
            shutil.copy2(build / "bash", out / "bash")

        # the flags and configure answers are in the function, so its text stands for them
        return self.step(f"{abi}-shell",
                         [PINS["bash"][1], PINS["awk"][1], NDK_VERSION, inspect.getsource(compile_programs)],
                         [out / n for n in SHELL_PROGRAMS], compile_programs)

    def python_launcher(self, abi, deps_key):
        binary = self.work / abi / "python3"
        source = NATIVE / "src/python3.c"
        python = self.work / abi / "python"

        def compile_launcher():
            self.run([self.cc(abi), "-O2", "-Wall", "-Wextra", "-Werror", "-fPIE", "-pie",
                      "-Wl,-z,max-page-size=16384", f"-I{python}/include/python{PYTHON_TAG}", source,
                      f"-L{python}/jniLibs/{abi}", f"-lpython{PYTHON_TAG}", BESIDE_ITSELF, "-o", binary],
                     f"{abi}-python3")

        return self.step(f"{abi}-python3", [sha256_file(source), deps_key], [binary], compile_launcher)

    # --------------------------------------------------------------------- OCR

    def ocr(self, abi):
        """Tesseract as one more bundled program. It reads PGM files, so it needs no image libraries."""
        binary = self.work / abi / "build/tesseract/bin/tesseract"

        def compile_ocr():
            sources = self.work / "deps"
            leptonica = self.unpack("leptonica", sources / f"leptonica-{abi}")
            without = [f"-DENABLE_{name}=OFF" for name in ["ZLIB", "PNG", "GIF", "JPEG", "TIFF", "WEBP", "OPENJPEG"]]
            self.cmake_install(abi, "leptonica", leptonica,
                               ["-DBUILD_SHARED_LIBS=OFF", "-DBUILD_PROG=OFF", "-DSW_BUILD=OFF", *without])
            tesseract = self.unpack("tesseract", sources / f"tesseract-{abi}")
            # it asks for Google's cpu_features package, the NDK's own cpu-features.c does the same
            features = self.ndk / "sources/android/cpufeatures"
            listing = tesseract / "CMakeLists.txt"
            text, count = re.subn(r"find_package\(CpuFeaturesNdkCompat REQUIRED\).*?CpuFeatures::ndk_compat\)",
                                  "enable_language(C)\n  target_sources(libtesseract PRIVATE "
                                  f"{features}/cpu-features.c)\n"
                                  f"  target_include_directories(libtesseract PRIVATE {features})",
                                  listing.read_text(), flags=re.S)
            if count != 1:
                raise SystemExit("tesseract's CMakeLists changed, check the cpufeatures replacement")
            listing.write_text(text)
            self.cmake_install(abi, "tesseract", tesseract,
                               ["-DBUILD_SHARED_LIBS=OFF", "-DBUILD_TRAINING_TOOLS=OFF", "-DBUILD_TESTS=OFF",
                                "-DSW_BUILD=OFF", "-DOPENMP_BUILD=OFF", "-DGRAPHICS_DISABLED=ON",
                                "-DDISABLE_CURL=ON", "-DDISABLE_ARCHIVE=ON", "-DDISABLE_TIFF=ON",
                                # its probe for TIFF cannot run when cross compiling; there is none
                                "-DLEPT_TIFF_RESULT=1", "-DLEPT_TIFF_RESULT__TRYRUN_OUTPUT=",
                                "-DANDROID_STL=c++_static", "-DCMAKE_EXE_LINKER_FLAGS=-Wl,-z,max-page-size=16384",
                                f"-DLeptonica_DIR={self.prefix(abi)}/lib/cmake/leptonica"])
            if not binary.is_file():
                raise SystemExit(f"tesseract was not built at {binary}")

        return self.step(f"{abi}-ocr", [PINS["leptonica"][1], PINS["tesseract"][1]], [binary], compile_ocr)

    # ----------------------------------------------------------- Python modules

    def extension(self, abi, sources, output, includes=(), defines=(), flags=(), libraries=()):
        python = self.work / abi / "python"
        output.parent.mkdir(parents=True, exist_ok=True)
        self.run([self.cc(abi), "-shared", "-fPIC", "-O3", "-DNDEBUG", f"-ffile-prefix-map={self.work}=pm3",
                  f"-I{python}/include/python{PYTHON_TAG}",
                  *[f"-I{i}" for i in includes], *[f"-D{d}" for d in defines], *flags, *sources,
                  "-Wl,-z,max-page-size=16384", f"-L{python}/jniLibs/{abi}", f"-lpython{PYTHON_TAG}",
                  *libraries, "-o", output], f"{abi}-modules")

    def host_venv(self):
        """A venv of this computer's Python with what cryptography's build script imports."""
        venv = self.work / "hostvenv"
        packages = ["cffi==2.1.1", "pycparser==3.12", "setuptools==84.2.1"]
        # written last: a venv whose pip install failed or was interrupted is made again
        stamp = venv / ".ready"
        if not stamp.is_file() or stamp.read_text() != " ".join(packages):
            shutil.rmtree(venv, ignore_errors=True)
            self.run([sys.executable, "-m", "venv", venv], "hostvenv")
            self.run([venv / "bin/pip", "install", "-q", *packages], "hostvenv")
            stamp.write_text(" ".join(packages))
        return venv

    def rust_module(self, abi, sources):
        python = self.work / abi / "python"
        venv = self.host_venv()
        rust = ABIS[abi]["rust"]
        if shutil.which("cargo") is None:
            raise SystemExit("Rust is needed for the Python cryptography module (rustup target add ...)")
        fake = self.work / abi / "pyo3"
        (fake / "lib" / f"python{PYTHON_TAG}").mkdir(parents=True, exist_ok=True)
        include = fake / "include" / f"python{PYTHON_TAG}"
        include.parent.mkdir(parents=True, exist_ok=True)
        if include.is_symlink() or include.exists():
            include.unlink()
        include.symlink_to(python / "include" / f"python{PYTHON_TAG}")
        config = fake / "pyo3-config.txt"
        config.write_text(f"implementation=CPython\nversion={PYTHON_TAG}\nshared=true\nabi3=false\n"
                          f"lib_name=python{PYTHON_TAG}\nlib_dir={python}/jniLibs/{abi}\n"
                          f"pointer_width={ABIS[abi]['bits']}\nbuild_flags=\n"
                          "suppress_build_script_link_lines=false\n")
        upper = rust.upper().replace("-", "_")
        env = {
            "PYO3_CONFIG_FILE": str(config),
            "PYO3_CROSS_LIB_DIR": str(fake / "lib" / f"python{PYTHON_TAG}"),
            "PYO3_PYTHON": str(venv / "bin/python"),
            "OPENSSL_LIB_DIR": f"{python}/jniLibs/{abi}",
            "OPENSSL_INCLUDE_DIR": f"{python}/include",
            "OPENSSL_LIBS": "ssl_python:crypto_python",
            f"CARGO_TARGET_{upper}_LINKER": str(self.cc(abi)),
            # separated by 0x1f, so that paths may hold spaces; keeps the build machine's paths out
            "CARGO_ENCODED_RUSTFLAGS": "\x1f".join([
                "-Clink-arg=-Wl,-z,max-page-size=16384",
                f"--remap-path-prefix={Path(os.environ.get('CARGO_HOME') or Path.home() / '.cargo')}=cargo",
                f"--remap-path-prefix={self.work}=pm3"]),
            f"CC_{rust.replace('-', '_')}": str(self.cc(abi)),
            f"AR_{rust.replace('-', '_')}": str(self.tc / "llvm-ar"),
        }
        target = self.work / "cargo-target"
        self.run(["cargo", "build", "--release", "--locked", "--manifest-path", sources / "src/rust/Cargo.toml",
                  "--target", rust, "--target-dir", target], f"{abi}-modules", cwd=self.work, env=env)
        return target / rust / "release/libcryptography_rust.so"

    def modules(self, abi, deps_key):
        site = self.work / abi / "site-packages"
        sources = self.work / "deps"
        python = self.work / abi / "python"
        x86 = abi == "x86_64"

        def build_modules():
            shutil.rmtree(site, ignore_errors=True)
            site.mkdir(parents=True)

            for pin in WHEELS:
                with zipfile.ZipFile(self.fetch(pin)) as z:
                    z.extractall(site)
            shutil.rmtree(site / "test", ignore_errors=True)  # sslcrypto's own tests
            (site / "bitstring/plugin_test.py").unlink()  # a test, and not valid Python
            # sslcrypto needs it, there is only a source distribution
            shutil.copytree(self.unpack("pyaes", sources / f"pyaes-{abi}") / "pyaes", site / "pyaes")
            shutil.copy2(NATIVE / "python/sslcrypto_discovery.py", site / "sslcrypto/openssl/discovery.py")

            cffi = self.unpack("cffi", sources / f"cffi-{abi}")
            shutil.copytree(cffi / "src/cffi", site / "cffi")
            self.extension(abi, [cffi / "src/c/_cffi_backend.c"], site / f"_cffi_backend.cpython-311.so",
                           includes=[self.prefix(abi) / "include"],
                           defines=["USE__THREAD", "HAVE_SYNC_SYNCHRONIZE", "FFI_BUILDING=1"],
                           libraries=[self.prefix(abi) / "lib/libffi.a"])

            crypto = self.unpack("cryptography", sources / f"cryptography-{abi}")
            module = self.rust_module(abi, crypto)
            shutil.copytree(crypto / "src/cryptography", site / "cryptography")
            shutil.copy2(module, site / "cryptography/hazmat/bindings/_rust.abi3.so")

            bitarray = self.unpack("bitarray", sources / f"bitarray-{abi}") / "bitarray"
            shutil.copytree(bitarray, site / "bitarray",
                            ignore=shutil.ignore_patterns("*.c", "*.h", "test*", "__pycache__"))
            for name in ["_bitarray", "_util"]:
                self.extension(abi, [bitarray / f"{name}.c"], site / "bitarray" / f"{name}.cpython-311.so",
                               includes=[bitarray])

            dome = self.unpack("pycryptodomex", sources / f"pycryptodomex-{abi}")
            shutil.copytree(dome / "lib/Cryptodome", site / "Cryptodome",
                            ignore=shutil.ignore_patterns("SelfTest", "*.c", "__pycache__"))
            for module_name, files, includes, extra, cflags in self.cryptodome_extensions(dome, abi):
                out = site / Path(*module_name.split("."))
                self.extension(abi, [dome / f for f in files], out.with_name(out.name + ".abi3.so"),
                               includes=[dome / i for i in includes], defines=extra, flags=cflags)

            shutil.copy2(NATIVE / "python/pyaudio.py", site / "pyaudio.py")

            if abi == "x86_64":
                for name in ["Cipher/_raw_aesni", "Hash/_ghash_clmul"]:
                    if not (site / "Cryptodome" / f"{name}.abi3.so").is_file():
                        raise SystemExit(f"pycryptodome was built without {name}")
            # the symbol tables are most of the Rust module's size
            for module in site.rglob("*.so"):
                self.run([self.tc / "llvm-strip", "--strip-unneeded", module], f"{abi}-modules")

        rustc = subprocess.run(["rustc", "-V"], capture_output=True, text=True).stdout if shutil.which("rustc") else ""
        inputs = [deps_key, [p[1] for p in PINS.values()], [p[1] for p in WHEELS.values()],
                  sha256_file(NATIVE / "python/pyaudio.py"),
                  sha256_file(NATIVE / "python/sslcrypto_discovery.py"), rustc]
        return self.step(f"{abi}-modules", inputs,
                         [site / "cryptography/hazmat/bindings/_rust.abi3.so",
                          site / "Cryptodome/Cipher/_raw_aes.abi3.so", site / "pyaudio.py"], build_modules)

    def cryptodome_extensions(self, source, abi):
        """pycryptodomex's module list, read from its setup.py, with flags for the target."""
        script = ("import json, os, runpy, sys, setuptools\n"
                  "captured = {}\n"
                  "setuptools.setup = lambda **kw: captured.update(kw)\n"
                  "os.chdir(sys.argv[1]); sys.path.insert(0, '.'); sys.argv = ['setup.py', 'build_ext']\n"
                  # setup.py drops modules whose probes fail with this machine's compiler
                  "import compiler_opt; compiler_opt.set_compiler_options = lambda *a: None\n"
                  "runpy.run_path('setup.py', run_name='__main__')\n"
                  "print(json.dumps([[e.name, e.sources, e.include_dirs] for e in captured['ext_modules']]))\n")
        venv = self.work / "hostvenv/bin/python"
        output = subprocess.check_output([str(venv), "-c", script, str(source)], text=True)
        modules = json.loads(output.strip().splitlines()[-1])
        defines = ["HAVE_STDINT_H", "PYCRYPTO_LITTLE_ENDIAN", "LTC_NO_ASM", "HAVE_POSIX_MEMALIGN",
                   f"SYS_BITS={ABIS[abi]['bits']}"]
        if ABIS[abi]["bits"] == 64:
            defines.append("HAVE_UINT128")
        out = []
        for name, files, includes in modules:
            # setup.py's own macros and flags describe this machine, not the target
            extra, flags = list(defines), []
            if abi == "x86_64":
                extra += ["HAVE_CPUID_H", "HAVE_X86INTRIN_H", "USE_SSE2"]
                flags.append("-msse2")
                if name.endswith("_raw_aesni"):
                    flags.append("-maes")
                if name.endswith("_ghash_clmul"):
                    extra += ["HAVE_WMMINTRIN_H", "HAVE_TMMINTRIN_H"]
                    flags += ["-mpclmul", "-mssse3"]
            elif name.endswith(("_raw_aesni", "_ghash_clmul")):
                continue  # x86 only, pycryptodome checks the CPU before loading them
            out.append((name, files, includes, extra, flags))
        return out

    # ----------------------------------------------------------------- jniLibs

    def patchelf(self):
        entry = _HOST_PATCHELF.get((platform.system(), platform.machine()))
        if entry is None:
            raise SystemExit("no pinned patchelf for this computer")
        path, sha = entry
        root = self.work / "patchelf"
        self.unpack((path.rsplit("/", 1)[1], sha, [_PYPI + path]), root)
        binary = next(root.glob("*.data/scripts/patchelf"))
        binary.chmod(0o755)
        return binary

    def name_python(self, library):
        """Chaquopy's libpython has no SONAME, so Android's linker does not count it as loaded
        when an extension module needs it.  It was found through LD_LIBRARY_PATH, which ARM
        translation ignores.  The libraries the modules need are loaded with it, for the same
        reason."""
        needed = [arg for name in ("libcrypto_python.so", "libssl_python.so", "libsqlite3_python.so")
                  for arg in ("--add-needed", name)]
        self.run([self.patchelf(), "--page-size", "16384", "--set-soname", library.name,
                  "--set-rpath", "$ORIGIN", *needed, library], "patchelf")

    def jni_libs(self, abi, keys):
        destination = self.out / "jniLibs" / abi
        python = self.work / abi / "python/jniLibs" / abi
        binaries = {
            "libpm3.so": self.work / abi / "client-rdv4/proxmark3",
            "libpm3icopyx.so": self.work / abi / "client-icopyx/proxmark3",
            "libpm3pty.so": self.work / abi / "pm3pty",
            "libpm3python.so": self.work / abi / "python3",
            "libtesseract.so": self.work / abi / "build/tesseract/bin/tesseract",
        }
        for name in _tools():
            binaries[f"lib{name}.so"] = self.work / abi / "tools" / name
        for name in SHELL_PROGRAMS:
            binaries[f"lib{name}.so"] = self.work / abi / "shell" / name
        libraries = ["libpython3.11.so", "libpython3.so", "libcrypto_python.so", "libssl_python.so",
                     "libsqlite3_python.so"]

        def assemble():
            shutil.rmtree(destination, ignore_errors=True)
            destination.mkdir(parents=True)
            for name, source in binaries.items():
                self.run([self.tc / "llvm-strip", "--strip-unneeded", "-o", destination / name, source],
                         f"{abi}-jnilibs")
            for name in libraries:
                shutil.copy2(python / name, destination / name)
            self.name_python(destination / f"libpython{PYTHON_TAG}.so")

        self.step(f"{abi}-jnilibs", keys, [destination / n for n in [*binaries, *libraries]], assemble)

    # ---------------------------------------------------------------- firmware

    def standalone_modes(self):
        text = (self.src / "armsrc/Standalone/Makefile.hal").read_text()
        modes = []
        for line in re.findall(r"^STANDALONE_MODES \+?:?= (.*)$", text, re.M):
            modes += line.split()
        table = re.search(r"define KNOWN_STANDALONE_DEFINITIONS(.*?)endef", text, re.S)
        descriptions = {}
        current = None
        for row in (table.group(1) if table else "").splitlines():
            cells = row.split("|")
            if len(cells) < 4:
                current = None
                continue
            name, description = cells[1].strip(), cells[2].strip()
            if name.startswith(("LF_", "HF_", "DANKARMULTI", "GDB_")):
                current = name
                descriptions[current] = description
            elif current and description and not name.startswith("("):
                descriptions[current] += " " + description
        return [(m, descriptions.get(m, "")) for m in modes]

    def arm_env(self):
        """make reads its options from the environment too (PLATFORM_EXTRAS, SKIP_LF,
        PLATFORM_FILE, ...), so the ARM builds get only what they need from it."""
        kept = {name: value for name, value in os.environ.items()
                if name in ("PATH", "HOME", "TMPDIR", "LANG") or name.startswith("LC_")}
        return {**kept, **self.version_env}

    def firmware_env(self):
        env = self.arm_env()
        ccache = shutil.which("ccache")
        if ccache:
            # standalone images differ in a file or two: with a compiler cache the rest is not rebuilt
            wrappers = self.work / "ccache-bin"
            wrappers.mkdir(parents=True, exist_ok=True)
            for tool in ["arm-none-eabi-gcc", "arm-none-eabi-g++"]:
                (wrappers / tool).unlink(missing_ok=True)
                (wrappers / tool).symlink_to(ccache)
            env.update({"PATH": f"{wrappers}{os.pathsep}{os.environ['PATH']}", "CCACHE_NOHASHDIR": "1",
                        "CCACHE_DIR": str(self.cache / "ccache"), "CCACHE_MAXSIZE": "500M"})
        return env

    def firmware_tree(self, name, spec):
        """A private copy of the sources and the make command to build one platform in it."""
        tree = self.work / "firmware" / name
        shutil.rmtree(tree, ignore_errors=True)
        shutil.copytree(self.src, tree, symlinks=True, ignore=shutil.ignore_patterns(*NOT_FIRMWARE))
        # switching to or from the iCopy-X makes upstream's Makefile clean the client as well
        (tree / "client").mkdir()
        (tree / "client/Makefile").write_text("clean:\n\t@true\n")
        return tree, ["make", "-j2", "-C", tree, *spec["args"]]

    def platform_defines(self, spec):
        args = [a for a in spec["args"] if not a.startswith("STANDALONE=")]
        output = subprocess.check_output(
            ["make", "-s", "-f", "common_arm/Makefile.hal", "--eval=pm3defs: ; @echo $(PLATFORM_FPGA) $(PLATFORM_DEFS)",
             "pm3defs", *args, "STANDALONE="], cwd=self.src, env=self.arm_env(), text=True)
        fpga, *defines = output.strip().splitlines()[-1].split()
        return fpga, {d.removeprefix("-D") for d in defines}

    def mode_requirements(self):
        text = (self.src / "armsrc/Standalone/Makefile.hal").read_text()
        requirements = {}
        for kind, names in re.findall(r"^STANDALONE_MODES_REQ_(\w+) :?=(.*)$", text, re.M):
            for mode in names.split():
                requirements.setdefault(mode, []).append(MODE_REQUIREMENTS[kind])
        # upstream lists none for this: an LF mode links without LF support, but its FPGA image
        # is then missing, and the multi-mode contains such a mode
        for mode, _ in self.standalone_modes():
            if mode.startswith("LF_") or mode == "DANKARMULTI":
                requirements.setdefault(mode, []).append(("WITH_LF", "needs LF, which the 256K build leaves out"))
        return requirements

    def build_base(self, key, spec, out, env):
        tree, make = self.firmware_tree(key, spec)
        self.run([*make, "bootrom", "fullimage"], f"firmware-{key}", env=env, inherit=False)
        out.mkdir(parents=True, exist_ok=True)
        shutil.copy2(tree / "bootrom/obj/bootrom.elf", out / "bootrom.elf")
        shutil.copy2(tree / "armsrc/obj/fullimage.elf", out / "fullimage.elf")
        shutil.rmtree(tree)

    def build_modes(self, key, spec, modes, part, staging, env):
        name = f"{key}-modes{part}"
        tree, make = self.firmware_tree(name, spec)
        for mode in modes:
            self.run([*make, f"STANDALONE={mode}", "fullimage"], f"firmware-{name}", env=env, inherit=False)
            shutil.copy2(tree / "armsrc/obj/fullimage.elf", staging / f"{mode}.elf")
        shutil.rmtree(tree)

    def source_checksum(self):
        """The checksum of the ARM sources that the client compares a firmware's against."""
        path = self.work / "version_pm3.c"
        self.run(["sh", "tools/mkversion.sh", "--force", path], "firmware-version", cwd=self.src,
                 env=self.arm_env(), inherit=False)
        return re.findall(r'"([0-9a-f]{9})"', path.read_text())[-1]

    def firmware_key(self):
        """One digest of what the images and manifest.json are made from.  It stamps the firmware
        step and is CI's cache key, so a change to the client or the app alone keeps the images."""
        if shutil.which("arm-none-eabi-gcc") is None:
            raise SystemExit("arm-none-eabi-gcc is needed for the firmware (or pass --firmware none)")
        tree = []
        for path in sorted(self.src.rglob("*")):
            relative = path.relative_to(self.src)
            if firmware_input(relative) and (path.is_symlink() or path.is_file()):
                content = os.readlink(path) if path.is_symlink() else sha256_file(path)
                tree.append([relative.as_posix(), content, os.access(path, os.X_OK)])
        # an edit of the code that builds or checks the images rebuilds them, as does another
        # compiler, linker or C library
        code = [inspect.getsource(f) for f in [
            check_image, firmware_input, Builder.run, Builder.standalone_modes, Builder.arm_env, Builder.firmware_env,
            Builder.firmware_tree, Builder.platform_defines, Builder.mode_requirements, Builder.build_base,
            Builder.build_modes, Builder.source_checksum, Builder.firmware]]
        toolchain = [subprocess.check_output([f"arm-none-eabi-{tool}", "--version"], text=True).splitlines()[0]
                     for tool in ["gcc", "ld"]]
        macros = subprocess.check_output(["arm-none-eabi-gcc", "-E", "-dM", "-include", "_newlib_version.h",
                                          "-x", "c", os.devnull], text=True)
        toolchain.append(re.search(r'_NEWLIB_VERSION "([^"]+)"', macros)[1])
        return digest([tree, code, toolchain, self.commit, self.version_env, self.firmware_mode, NOT_FIRMWARE,
                       list(PLATFORMS.items()), MODE_REQUIREMENTS, PM5_REASONS, CHIP_MODES, MODE_WARNINGS,
                       FIRMWARE_FORMAT])

    def firmware(self, key):
        destination = self.out / "assets/pm3/firmware"
        if self.firmware_mode == "none":
            shutil.rmtree(destination, ignore_errors=True)
            return

        def build():
            shutil.rmtree(destination, ignore_errors=True)
            env = self.firmware_env()
            modes = self.standalone_modes()
            requirements = self.mode_requirements()
            staging = self.work / "firmware-standalone"
            shutil.rmtree(staging, ignore_errors=True)
            platforms, jobs = {}, []
            for key, spec in PLATFORMS.items():
                fpga, defines = self.platform_defines(spec)
                chip = "AT32" if "PM5" in defines else "AT91"
                entry = {"id": key, "name": spec["name"], "chip": chip, "fpga": fpga, "min_flash_kb": spec["flash_kb"],
                         "rdv4": "RDV4" in defines, "spi_flash": "WITH_FLASH" in defines,
                         "smartcard": "WITH_SMARTCARD" in defines, "bluetooth": "WITH_FPC_USART_HOST" in defines,
                         "bwm": "WITH_BWM_FORWARD" in defines,
                         "features": sorted(d.removeprefix("WITH_") for d in defines if d.startswith("WITH_")),
                         "bootrom": "bootrom.elf", "fullimage": "fullimage.elf",
                         "default_standalone": None if "STANDALONE=" in spec["args"] else "LF_SAMYRUN",
                         "standalone": [], "standalone_unavailable": []}
                if "warning" in spec:
                    entry["warning"] = spec["warning"]
                platforms[key] = entry
                jobs.append((self.build_base, key, spec, destination / key, env))
                if self.firmware_mode != "all":
                    continue
                wanted = []
                for mode, description in modes:
                    reasons = [why for define, why in requirements.get(mode, []) if define not in defines]
                    needed_chip, why = CHIP_MODES.get(mode, (chip, ""))
                    if needed_chip != chip:
                        reasons.append(why)
                    if reasons:
                        if chip == "AT32":
                            reasons = [PM5_REASONS.get(reason, reason) for reason in reasons]
                        entry["standalone_unavailable"].append({"mode": mode, "reason": ", ".join(reasons)})
                    else:
                        offered = {"mode": mode, "description": description}
                        if mode in MODE_WARNINGS and "RDV4" not in defines:
                            offered["warning"] = MODE_WARNINGS[mode]
                        entry["standalone"].append(offered)
                        wanted.append(mode)
                (staging / key).mkdir(parents=True)
                # two trees per platform keep every core busy to the end
                jobs += [(self.build_modes, key, spec, wanted[part::2], part, staging / key, env)
                         for part in range(2)]

            with ThreadPoolExecutor(max_workers=max(1, self.jobs)) as pool:
                futures = [pool.submit(*job) for job in jobs]
                try:
                    for done, future in enumerate(as_completed(futures), 1):
                        future.result()
                        log(f"firmware job {done}/{len(futures)} done")
                except BaseException:
                    pool.shutdown(cancel_futures=True)
                    raise

            checksum = self.source_checksum().encode()
            for key, entry in platforms.items():
                out, chip, flash = destination / key, entry["chip"], entry["min_flash_kb"]
                check_image(out / "bootrom.elf", chip, flash, bootloader=True)
                entry["fullimage_bytes"] = check_image(out / "fullimage.elf", chip, flash, bootloader=False)
                images = [out / "fullimage.elf"]
                for mode in entry["standalone"]:
                    image = staging / key / f"{mode['mode']}.elf"
                    mode["file"] = image.name
                    mode["bytes"] = check_image(image, chip, flash, bootloader=False)
                    images.append(image)
                for image in images:
                    if checksum not in image.read_bytes():
                        raise SystemExit(f"{image}: built from other sources than the client")
                if entry["standalone"]:
                    entry["standalone_archive"] = "standalone.tar.xz"
                    # a 16 MiB dictionary, not preset 9's 64: unpacking needs that much memory
                    filters = [{"id": lzma.FILTER_LZMA2, "preset": 9, "dict_size": 1 << 24}]
                    with lzma.open(out / "standalone.tar.xz", "wb", filters=filters) as xz, \
                            tarfile.open(fileobj=xz, mode="w|") as t:
                        for mode in entry["standalone"]:
                            data = staging / key / mode["file"]
                            info = tarfile.TarInfo(mode["file"])
                            info.size = data.stat().st_size
                            with open(data, "rb") as f:
                                t.addfile(info, f)
            shutil.rmtree(staging, ignore_errors=True)
            (destination / "manifest.json").write_text(json.dumps(
                {"format": FIRMWARE_FORMAT, "version": self.version, "upstream": self.commit,
                 "standalone_images": self.firmware_mode == "all", "platforms": list(platforms.values())}, indent=1))

        self.step("firmware", key, [destination / "manifest.json"], build)

    # ------------------------------------------------------------------ assets

    def zip_tree(self, destination, entries):
        """entries: (path in zip, file)."""
        destination.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(destination, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
            for name, path in sorted(entries):
                info = zipfile.ZipInfo(name, date_time=(2020, 1, 1, 0, 0, 0))
                info.compress_type = zipfile.ZIP_DEFLATED
                info.external_attr = 0o644 << 16
                z.writestr(info, path.read_bytes())

    @staticmethod
    def files_under(base, prefix, skip=("__pycache__",)):
        for path in base.rglob("*"):
            if path.is_file() and not any(part in skip for part in path.relative_to(base).parts):
                yield f"{prefix}/{path.relative_to(base).as_posix()}", path

    def assets(self, keys):
        assets = self.out / "assets/pm3"
        client = self.src / "client"

        def share():
            entries = []
            for directory in ["dictionaries", "resources", "luascripts", "lualibs", "cmdscripts", "pyscripts"]:
                entries += self.files_under(client / directory, directory)
            entries += self.files_under(self.src / "traces", "traces")
            entries += doc_files(self.src)
            entries.append(("tessdata/eng.traineddata", self.fetch("tessdata-eng")))
            # the helper scripts of the tools directory, installed flat like on the desktop
            for directory in [self.src / "tools", self.src / "tools/mfc"]:
                # no *.pl: there is no Perl, native/patches ports those scripts to Python
                for pattern in ["*.py", "*.sh"]:
                    entries += [(f"tools/{path.name}", path) for path in directory.glob(pattern) if path.is_file()]
            self.zip_tree(assets / "share.zip", entries)
            shutil.copy2(self.src / "doc/commands.json", assets / "commands.json")
            shutil.copy2(self.fetch("py-stdlib"), assets / "python-stdlib.zip")

        self.step("assets-share", [self.source_key, PINS["py-stdlib"][1], sorted(DOC_TYPES), DOC_EXTRAS,
                                   PINS["tessdata-eng"][1]],
                  [assets / "share.zip", assets / "commands.json", assets / "python-stdlib.zip"], share)

        for abi in self.abis:
            def python_zip(abi=abi):
                root = self.work / abi
                entries = list(self.files_under(root / "python/lib-dynload" / abi, "lib-dynload"))
                entries += self.files_under(root / "site-packages", "site-packages")
                self.zip_tree(assets / f"python-{abi}.zip", entries)

            self.step(f"assets-python-{abi}", keys[abi], [assets / f"python-{abi}.zip"], python_zip)

        for stale in assets.glob("python-*.zip"):
            abi = stale.stem.removeprefix("python-")
            # without ABIs (firmware and shared assets only) an existing app build is left alone
            if self.abis and abi != "stdlib" and abi not in self.abis:
                stale.unlink()

        self.check_scripts([assets / "share.zip", *(assets / f"python-{abi}.zip" for abi in self.abis)])

        manifest_path = assets / "manifest.json"
        files = {p.relative_to(assets).as_posix(): sha256_file(p)
                 for p in sorted(assets.rglob("*")) if p.is_file() and p != manifest_path}
        manifest = {
            "upstream": self.commit,
            "version": self.version,
            # OUT/jniLibs/<abi>/lib<name>.so, to be found on PATH as <name>
            "tools": sorted([*_tools(), "tesseract", *SHELL_PROGRAMS]),
            "files": files,
        }
        manifest_path.write_text(json.dumps(manifest, indent=1, sort_keys=True))

    def host_python(self):
        """A CPython of the app's version that runs on this computer."""
        probe = "import sys; print('%d.%d' % sys.version_info[:2])"
        found = shutil.which(f"python{PYTHON_TAG}")
        if found:
            result = subprocess.run([found, "-I", "-c", probe], capture_output=True, text=True)
            if result.stdout.strip() == PYTHON_TAG:
                return found
        directory = self.work / "hostpython"
        binary = directory / "bin" / f"python{PYTHON_TAG}"
        pin = _host_python_pin()
        self.step("hostpython", pin[1], [binary], lambda: self.unpack(pin, directory))
        return binary

    def check_scripts(self, archives):
        """A script the app's Python cannot compile fails the build, not the user."""
        result = subprocess.run([str(self.host_python()), "-I", "-c", _COMPILE_CHECK, *map(str, archives)],
                                capture_output=True, text=True)
        if result.returncode != 0:
            raise SystemExit(f"{result.stderr}[pm3] scripts do not compile with Python {PYTHON_TAG}")

    # -------------------------------------------------------------------- main

    def build(self):
        self.source()
        # now, before anything else can touch the tree; a missing toolchain also shows up at once
        firmware_key = None if self.firmware_mode == "none" else self.firmware_key()
        python_keys = {}
        for abi in self.abis:
            deps = self.dependencies(abi)
            keys = [
                self.client(abi, "rdv4", deps),
                self.client(abi, "icopyx", deps),
                self.launcher(abi),
                self.python_launcher(abi, deps),
                self.tools(abi, deps),
                self.shell_programs(abi),
                self.ocr(abi),
            ]
            python_keys[abi] = self.modules(abi, deps)
            self.jni_libs(abi, [*keys, deps])
        for stale in (self.out / "jniLibs").glob("*"):
            if self.abis and stale.name not in self.abis:
                shutil.rmtree(stale)
        self.firmware(firmware_key)
        self.assets(python_keys)
        log(f"native build ready in {self.out}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--out", type=Path, default=ROOT / "app/build/pm3")
    parser.add_argument("--cache", type=Path, default=Path(os.environ.get("PM3_CACHE", Path.home() / ".cache/pm3-android")))
    parser.add_argument("--abis", default=",".join(ABIS), help="comma separated, default all")
    parser.add_argument("--sdk", type=Path)
    parser.add_argument("--ndk", type=Path)
    parser.add_argument("--jobs", type=int, default=os.cpu_count() or 4)
    parser.add_argument("--firmware", choices=["all", "default", "none"], default="all",
                        help="all: every platform and its standalone-mode images; default: platforms only")
    parser.add_argument("--firmware-key", action="store_true",
                        help="only print the digest of the firmware's inputs, for CI's cache")
    args = parser.parse_args()
    if args.firmware_key:
        args.abis = ""
    args.abis = [a.strip() for a in args.abis.split(",") if a.strip()]
    unknown = [a for a in args.abis if a not in ABIS]
    if unknown:
        parser.error(f"unknown ABI {unknown}, supported: {', '.join(ABIS)}")
    builder = Builder(args)
    if args.firmware_key:
        with contextlib.redirect_stdout(sys.stderr):
            builder.source()
        print(builder.firmware_key())
        return
    builder.build()


if __name__ == "__main__":
    main()
