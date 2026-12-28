#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Writes notices/components.json and notices/texts/ from the sources the app is built from.

    python3 notices/collect.py                       regenerate the notices
    python3 notices/collect.py --source-bundle X.tar also pack the corresponding source

License and copyright texts come out of the archives native/build.py pins, the
submodule, the NDK, and the extra sources pinned below.  Rerun after changing a
pin, the submodule or a Gradle dependency; NoticesTest fails until then.

    python3 notices/collect.py --release-notes X.md  also name what a release was built from

Needs what native/build.py needs to fetch, plus: the NDK, cargo (for the crates
in cryptography), Gradle (for the Java/Kotlin dependencies) and, for the one
text that is not in any pinned source, a Debian or Ubuntu system (MPL-2.0).
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import re
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
import zipfile
from pathlib import Path

NOTICES = Path(__file__).resolve().parent
ROOT = NOTICES.parent
sys.path.insert(0, str(ROOT / "native"))
sys.dont_write_bytecode = True
import build  # noqa: E402

UPSTREAM = build.SUBMODULE
UPSTREAM_URL = "https://github.com/RfidResearchGroup/proxmark3"
APP_URL = "https://github.com/castingmyspellcast/slop-prox"

# Sources of libraries that are already compiled into the pinned Chaquopy
# archives; build.py does not download them itself.  name: (file, sha256, urls)
EXTRA = {
    "cpython": ("cpython-3.11.17.tar.gz", "b1370f87a41dab68ab0d7f04268cc891196a64de2211f7bfdf99c2e68c123370",
                ["https://codeload.github.com/python/cpython/tar.gz/refs/tags/v3.11.17"]),
    "openssl": ("openssl-3.5.9.tar.gz", "603f5602e2eef00d77fbd429d34dcd5822bb301757a1bc9cdb24c670f1eb859a",
                ["https://github.com/openssl/openssl/releases/download/openssl-3.5.9/openssl-3.5.9.tar.gz"]),
    "xz": ("xz-5.4.6.tar.gz", "aeba3e03bf8140ddedf62a0a367158340520f6b384f75ca6045ccc6c0d43fd5c",
           ["https://github.com/tukaani-project/xz/releases/download/v5.4.6/xz-5.4.6.tar.gz"]),
}


def version_of(extra):
    return re.search(r"-(\d+(?:\.\d+)+)", EXTRA[extra][0]).group(1)


class Cache:
    """build.py's pinned download, for its pins and the extra ones."""

    def __init__(self, path):
        self.cache = path
        path.mkdir(parents=True, exist_ok=True)

    def fetch(self, pin):
        build.PINS.update(EXTRA)
        try:
            return build.Builder.fetch(self, pin)
        finally:
            for name in EXTRA:
                del build.PINS[name]

    def member(self, pin, pattern):
        """Contents of the one file in a pinned archive whose path matches."""
        archive = self.fetch(pin)
        if archive.name.endswith((".zip", ".whl")):
            with zipfile.ZipFile(archive) as z:
                names = [n for n in z.namelist() if re.fullmatch(pattern, n)]
                if len(names) == 1:
                    return z.read(names[0]).decode("utf-8", "replace")
        else:
            with tarfile.open(archive) as t:
                names = [m for m in t.getmembers() if m.isfile() and re.fullmatch(pattern, m.name)]
                if len(names) == 1:
                    return t.extractfile(names[0]).read().decode("utf-8", "replace")
                names = [m.name for m in names]
        raise SystemExit(f"{pin}: {pattern!r} matches {names}")


def mit(copyright):
    """The MIT license for a work that only names it, with its author's copyright line."""
    return f"MIT License\n\nCopyright (c) {copyright}\n\n" + (NOTICES / "mit-permission.txt").read_text()


def noncommercial_scripts():
    """Shipped scripts whose header allows its terms for non-commercial use only: (path, header)."""
    found = []
    # the folders build.py packs into share.zip
    scripts = [p for d in ("client/pyscripts", "client/luascripts", "client/lualibs", "client/cmdscripts")
               for p in (UPSTREAM / d).rglob("*")]
    scripts += [p for d in ("tools", "tools/mfc") for pattern in ("*.py", "*.sh") for p in (UPSTREAM / d).glob(pattern)]
    for path in sorted(scripts):
        if not path.is_file():
            continue
        text = path.read_text(errors="replace")
        if re.search(r"(?i)for non-commercial use only", text):
            found.append((path.relative_to(UPSTREAM).as_posix(), head(text, r"GNU General Public License for more details")))
    return found


def head(text, end):
    """A file's opening, through the first line matching end."""
    lines = text.splitlines()
    for number, line in enumerate(lines):
        if re.search(end, line):
            return "\n".join(lines[:number + 1])
    raise SystemExit(f"no line matches {end!r}")


class Notices:
    def __init__(self, cache, sdk):
        self.cache = cache
        self.sdk = sdk
        self.texts = {}
        self.components = []

    def add(self, ident, name, version, license, part, texts, source=None, note=None, **extra):
        """texts: (title, content) pairs.  part: where in the APK it ends up."""
        files = []
        for title, content in texts:
            content = "\n".join(line.rstrip() for line in content.replace("\r", "").split("\n")).strip("\n") + "\n"
            file = f"texts/{hashlib.sha256(content.encode()).hexdigest()[:16]}.txt"
            self.texts[file] = content
            files.append({"title": title, "file": file})
        if not files:
            raise SystemExit(f"{ident} has no license text")
        entry = {"id": ident, "name": name, "version": version, "license": license, "part": part, "texts": files}
        if source:
            entry["source"] = source
        if note:
            entry["note"] = note
        entry.update(extra)
        self.components.append(entry)

    # ------------------------------------------------------------ text sources

    def pin(self, pin, *members):
        out = []
        for member in members:
            title, pattern = member if isinstance(member, tuple) else (member, r"(?:[^/]+/)?" + re.escape(member))
            out.append((title, self.cache.member(pin, pattern)))
        return out

    def up(self, *paths):
        return [(path, (UPSTREAM / path).read_text(errors="replace")) for path in paths]

    def up_head(self, path, end):
        return [(path, head((UPSTREAM / path).read_text(errors="replace"), end))]

    def pins(self, *names):
        """Records which of build.py's downloads a component covers."""
        out = {}
        for name in names:
            file, sha, urls = build.PINS.get(name) or build.WHEELS.get(name) or EXTRA[name]
            out[name] = {"file": file, "sha256": sha, "url": urls[0]}
        return out

    # -------------------------------------------------------------- components

    def app(self, commit):
        gpl = (ROOT / "LICENSE").read_text()
        self.add("app", "Proxmark Pocket", "this build", "GPL-3.0-or-later", "app",
                 [("GNU General Public License, version 3", gpl),
                  ("native/python/pyaudio.py", head((ROOT / "native/python/pyaudio.py").read_text(), r"SPDX-"))],
                 source=APP_URL, note="The Android app, its terminal launcher and its PyAudio stand-in.")
        self.add("proxmark3", "Proxmark3 (Iceman fork): client, host tools, scripts, firmware", commit[:8],
                 "GPL-3.0-or-later", "client, tools, scripts, firmware",
                 self.up("LICENSE.txt", "AUTHORS.md"), source=f"{UPSTREAM_URL}/tree/{commit}",
                 note="Modified for Android by the patches in native/patches. Some files are GPL-2.0-or-later "
                      "or carry the notices listed separately here.")

    def upstream_parts(self, commit):
        deps = "client/deps/"

        def add(ident, name, version, license, part, texts, path, note=None):
            self.add(ident, name, version, license, part, texts, source=f"{UPSTREAM_URL}/tree/{commit}/{path}",
                     note=note, paths=[path])

        def define(path, *names):
            text = (UPSTREAM / path).read_text()
            return ".".join(re.search(rf'#\s*define\s+{n}\s+"?(\w+)', text).group(1) for n in names)

        add("lua", "Lua", define(deps + "liblua/lua.h", "LUA_VERSION_MAJOR", "LUA_VERSION_MINOR",
                                 "LUA_VERSION_RELEASE"), "MIT", "client",
            [("lua.h", re.search(r"/\*{5,}\n\* Copyright.*?\*{5,}/", (UPSTREAM / deps / "liblua/lua.h").read_text(),
                                 re.S).group(0))], deps + "liblua")
        add("jansson", "Jansson", define(deps + "jansson/jansson.h", "JANSSON_MAJOR_VERSION",
                                         "JANSSON_MINOR_VERSION"), "MIT", "client",
            self.up_head(deps + "jansson/dump.c", r"\*/"), deps + "jansson",
            note="Permission notice: the MIT License, as reproduced for tinycbor below; the vendored copy "
                 "carries only the copyright header.")
        add("tinycbor", "TinyCBOR", "vendored", "MIT", "client",
            self.up_head(deps + "tinycbor/cbor.h", r"^\*{20,}/"), deps + "tinycbor")
        add("cliparser", "cliparser", "vendored", "GPL-2.0-or-later", "client",
            self.up_head(deps + "cliparser/cliparser.c", r"^// Command line parser"), deps + "cliparser")
        add("argtable3", "argtable3 (inside cliparser)", "vendored", "BSD-3-Clause", "client",
            self.up_head(deps + "cliparser/argtable3.c", r"^ \*{20,}/"), deps + "cliparser")
        add("whereami", "whereami", "vendored", "WTFPL OR MIT", "client",
            self.up_head(deps + "whereami/whereami.h", r"github.com/gpakosz"), deps + "whereami")
        add("vec", "rxi vec", "vendored", "MIT", "client", self.up(deps + "vec/LICENSE"), deps + "vec")
        add("mqtt", "MQTT-C", "vendored", "MIT", "client", self.up(deps + "mqtt/LICENSE"), deps + "mqtt")
        add("openjpeg", "OpenJPEG", define(deps + "openjpeg/opj_config.h", "OPJ_VERSION_MAJOR", "OPJ_VERSION_MINOR",
                                           "OPJ_VERSION_BUILD"), "BSD-2-Clause", "client",
            self.up(deps + "openjpeg/LICENSE"), deps + "openjpeg")
        add("amiitool", "amiitool", "vendored", "MIT", "client", self.up(deps + "amiitool/LICENSE"), deps + "amiitool")
        add("id48", "libid48", "vendored", "MIT", "client, firmware", self.up(deps + "id48/LICENSE"), deps + "id48")
        add("hardnested", "Hardnested attack (piwi, aczid)", "vendored", "GPL-2.0-or-later", "client",
            self.up_head(deps + "hardnested/hardnested_bruteforce.c", r"^#include"), deps + "hardnested")
        add("reveng", "CRC RevEng", "vendored", "GPL-3.0-or-later", "client",
            [("reveng.h", re.search(r"/\* CRC RevEng:.*?\*/", (UPSTREAM / deps / "reveng/reveng.h").read_text(),
                                    re.S).group(0))], deps + "reveng")
        add("mbedtls", "Mbed TLS", define("common/mbedtls/version.h", "MBEDTLS_VERSION_MAJOR",
                                          "MBEDTLS_VERSION_MINOR", "MBEDTLS_VERSION_PATCH"),
            "Apache-2.0", "client, tools, firmware",
            self.up_head("common/mbedtls/aes.c", r"^ \*/") + self.pin("cryptography", "LICENSE.APACHE"),
            "common/mbedtls")
        add("lz4-common", "LZ4 (upstream copy)", "vendored", "BSD-2-Clause", "firmware",
            self.up_head("common/lz4/lz4.c", r"^\*/"), "common/lz4")
        add("qrcode", "QRCode (Richard Moore, Project Nayuki)", "vendored", "MIT", "client",
            self.up_head("client/src/qrcode/qrcode.c", r"^ \*/"), "client/src/qrcode")
        add("aes-detect", "AES-NI detection (Kryukov and others)", "vendored", "MIT", "tools",
            self.up_head("tools/mfd_aes_brute/detectaes.h", r"^// SOFTWARE\."), "tools/mfd_aes_brute/detectaes.h")
        add("dkjson", "dkjson", "vendored", "MIT", "Lua scripts",
            self.up_head("client/lualibs/dkjson.lua", r"^SOFTWARE\."), "client/lualibs/dkjson.lua")
        add("getopt-lua", "getopt.lua", "vendored", "MIT", "Lua scripts",
            self.up_head("client/lualibs/getopt.lua", r"SOFTWARE\."), "client/lualibs/getopt.lua")
        add("md5-lua", "md5.lua", "vendored", "MIT", "Lua scripts",
            self.up_head("client/lualibs/md5.lua", r"SOFTWARE\."), "client/lualibs/md5.lua")
        add("niimbot", "niimbot_tag_patcher.py MIT portions", "vendored", "MIT", "Python scripts",
            self.up_head("client/pyscripts/niimbot_tag_patcher.py", r"licensed as MIT license")
            + [("MIT License (tea_cipher by devsli)", mit("2017 Amezoure"))],
            "client/pyscripts/niimbot_tag_patcher.py")
        add("recover-pk", "recover_pk.py (doegox)", "vendored", "MIT", "Python scripts",
            self.up_head("tools/recover_pk.py", r"^# Copyright")
            + [("MIT License", mit("2020 @doegox"))], "tools/recover_pk.py")
        add("fm11rf08s", "fm11rf08s_full.py (BlueChip), MIT original", "vendored", "MIT",
            "Python scripts", self.up_head("client/pyscripts/fm11rf08s_full.py", r"MIT Licence"),
            "client/pyscripts/fm11rf08s_full.py")
        add("compass-stations", "Compass station names (Toomas Losin)", "vendored", "Apache-2.0", "data",
            self.up_head("client/src/parsers/parsenextfareul.c", r"Apache License 2\.0")
            + self.pin("cryptography", "LICENSE.APACHE"), "client/resources/stations")
        add("atmel", "Atmel AT91SAM7S headers", "2009", "BSD-style (Atmel)", "firmware",
            self.up_head("include/at91sam7s512.h", r"EVEN IF ADVISED") , "include/at91sam7s512.h")
        add("subr-prf", "BSD printf (University of California)", "vendored", "BSD (relicensed GPL-3.0-or-later)",
            "firmware", self.up_head("armsrc/printf.c", r"^#include"), "armsrc/printf.c")
        add("gowin-jtag", "Gowin JTAG (DXL)", "vendored", "MIT", "firmware",
            self.up_head("common_arm/fpga/fpga_gw_jtag.c", r"\*/") + [("MIT License", mit("DXL"))],
            "common_arm/fpga/fpga_gw_jtag.c")
        add("cmsis", "Arm CMSIS headers", "vendored", "Apache-2.0", "firmware (Proxmark5)",
            self.up_head("armlib/at32_sys/cmsis/cm4/core_support/core_cm4.h", r"^ \*/")
            + self.pin("cryptography", "LICENSE.APACHE"), "armlib/at32_sys/cmsis")
        add("artery-bsp", "Artery AT32F435 board support package", "vendored",
            "Artery BSP notice (not a standard free license)", "firmware (Proxmark5)",
            self.up_head("armlib/at32_usb/usb_drivers/src/usb_core.c", r"^  \*/"), "armlib",
            note="Upstream links this into the Proxmark5 firmware. Its terms limit use to Artery "
                 "microcontrollers; compatibility with the GPL has not been established.")

        scripts = noncommercial_scripts()
        self.add("noncommercial-scripts", f"{len(scripts)} scripts with a non-commercial statement", "vendored",
                 "GPL terms stated for non-commercial use only", "Python scripts", scripts,
                 source=f"{UPSTREAM_URL}/tree/{commit}",
                 note="The headers of these scripts offer the GPL for non-commercial use only and ask for "
                      "other uses to be arranged with their authors: "
                      + ", ".join(path for path, _ in scripts) + ".",
                 paths=[path for path, _ in scripts])

        # prebuilt images in client/resources that the app ships as they are
        resources = f"{UPSTREAM_URL}/tree/{commit}/client/resources"
        gpl = self.up("LICENSE.txt")
        self.add("bwm-firmware", "Proxmark5 Wi-Fi/Bluetooth module firmware (prebuilt, ESP32-C2)", "V10",
                 "GPL-3.0", "client resources", gpl,
                 source="https://github.com/RfidResearchGroup/Proxmark5_BWM_esp32/tree/V10",
                 note="Built by upstream with ESP-IDF 5.5, whose own components (mostly Apache-2.0) have "
                      "notices in Espressif's sources. That the image matches tag V10 has not been verified.",
                 files=["client/resources/proxmark5_ble_wifi_module.bin"])
        self.add("fpga-pm5", "Proxmark5 FPGA image (prebuilt)", commit[:8], "GPL-2.0-or-later",
                 "client resources", gpl, source=f"{UPSTREAM_URL}/tree/{commit}/fpga",
                 files=["client/resources/fpga_pm5.bin"])
        unknown = ("Upstream ships this file without a license or source for it. Redistribution terms have "
                   "not been established.")
        readme = [("Status", unknown + "\n\nFrom " + resources)]
        self.add("sim-firmware", "Smart card SIM module firmware (prebuilt)", "sim024", "Not established",
                 "client resources", readme, source=resources, note=unknown,
                 files=["client/resources/sim024.bin"])
        self.add("amiibo-keys", "Amiibo retail keys (data)", "vendored", "Not established", "client resources",
                 readme, source=resources, note=unknown, files=["client/resources/key_retail.bin"])

    def pinned(self):
        def add(ident, name, version, license, part, texts, pins, note=None):
            self.add(ident, name, version, license, part, texts, source=next(iter(self.pins(*pins).values()))["url"],
                     note=note, pins=self.pins(*pins))

        def version(pin):
            table = build.PINS if pin in build.PINS else build.WHEELS
            return re.search(r"-(\d+(?:\.\d+)*)", table[pin][0]).group(1)

        add("lz4", "LZ4 library", version("lz4"), "BSD-2-Clause", "client",
            self.pin("lz4", ("lib/LICENSE", r"[^/]+/lib/LICENSE")), ["lz4"])
        add("bzip2", "bzip2", version("bzip2"), "bzip2-1.0.6", "client, Python",
            self.pin("bzip2", "LICENSE"), ["bzip2"])
        add("libpng", "libpng", version("libpng"), "libpng-2.0", "client", self.pin("libpng", "LICENSE"), ["libpng"])
        add("libjpeg-turbo", "libjpeg-turbo", version("jpeg"), "IJG AND BSD-3-Clause AND Zlib", "client",
            self.pin("jpeg", "LICENSE.md", "README.ijg"), ["jpeg"],
            note="This software is based in part on the work of the Independent JPEG Group.")
        add("libgd", "GD Graphics Library", version("gd"), "GD License", "client", self.pin("gd", "COPYING"), ["gd"])
        add("libffi", "libffi", version("ffi"), "MIT", "Python", self.pin("ffi", "LICENSE"), ["ffi"],
            note="Also linked into Chaquopy's _ctypes module, at a version the binary does not state.")

        # separate programs the client's shell scripts run, not linked into anything
        add("bash", "GNU Bash", version("bash"), "GPL-3.0-or-later", "tools", self.pin("bash", "COPYING"), ["bash"])
        add("awk", "One True Awk", version("awk"), "SMLNJ", "tools", self.pin("awk", "LICENSE"), ["awk"])
        add("tesseract", "Tesseract OCR", version("tesseract"), "Apache-2.0", "tools",
            self.pin("tesseract", "LICENSE"), ["tesseract"])
        add("leptonica", "Leptonica", version("leptonica"), "BSD-2-Clause", "tools",
            self.pin("leptonica", "leptonica-license.txt"), ["leptonica"])
        add("tessdata-eng", "Tesseract English model (tessdata_fast)", "4.1.0", "Apache-2.0", "data",
            self.pin("cryptography", "LICENSE.APACHE"), ["tessdata-eng"],
            note="The model file comes without a license file; its repository is under the Apache License 2.0.")

        chaquopy = ["py-arm64-v8a", "py-armeabi-v7a", "py-x86_64", "py-stdlib"]
        # these come compiled inside Chaquopy's archives: the sources in EXTRA have to be the same versions
        python = version("py-stdlib")
        compiled = [self.cache.member("py-arm64-v8a", r"jniLibs/arm64-v8a/libcrypto_python\.so"),
                    self.cache.member("py-arm64-v8a", r"lib-dynload/arm64-v8a/_lzma\.cpython-311\.so")]
        openssl_version = re.search(r"OpenSSL (\d+\.\d+\.\d+)", compiled[0]).group(1)
        xz_version = version_of("xz")
        for name, built in [("cpython", python), ("openssl", openssl_version)]:
            if version_of(name) != built:
                raise SystemExit(f"EXTRA['{name}'] is {version_of(name)}, Chaquopy's build has {built}")
        if xz_version not in compiled[1]:
            raise SystemExit(f"EXTRA['xz'] is {xz_version}, which Chaquopy's _lzma module does not name")
        add("cpython", "CPython (Android build by Chaquopy)", python, "PSF-2.0", "Python",
            self.pin("cpython", "LICENSE", ("Doc/license.rst", r"[^/]+/Doc/license\.rst")), chaquopy + ["cpython"],
            note="Chaquopy's build recipes and patches are MIT licensed: https://github.com/chaquo/chaquopy")

        def chaquo(ident, name, ver, license, texts, note=None):
            self.add(ident, name, ver, license, "Python", texts, note=note,
                     source="https://github.com/chaquo/chaquopy")

        openssl = self.pin("openssl", "LICENSE.txt", "AUTHORS.md")
        self.add("openssl", "OpenSSL", openssl_version, "Apache-2.0", "Python, tools", openssl,
                 source=EXTRA["openssl"][2][0], pins=self.pins("openssl"))
        sqlite = self.cache.member("py-arm64-v8a", r"include/sqlite3\.h")
        chaquo("sqlite", "SQLite", re.search(r'#define SQLITE_VERSION\s+"([\d.]+)"', sqlite).group(1),
               "Public domain (blessing)", [("sqlite3.h", head(sqlite, r"^\*{20,}$"))])
        self.add("xz", "liblzma (XZ Utils)", xz_version, "Public domain", "Python",
                 self.pin("xz", "COPYING"), source=EXTRA["xz"][2][0], pins=self.pins("xz"))
        chaquo("expat", "Expat", "2.8.5", "MIT",
               self.pin("cpython", ("COPYING", r"[^/]+/Modules/expat/COPYING")))
        mpd = self.cache.member("cpython", r"[^/]+/Modules/_decimal/libmpdec/mpdecimal\.h")
        chaquo("libmpdec", "libmpdec", "2.5.1", "BSD-2-Clause", [("mpdecimal.h", head(mpd, r"^ \*/"))])

        for name, license in [("cffi", "MIT-0"), ("bitarray", "PSF-2.0")]:
            add(name, name, version(name), license, "Python", self.pin(name, "LICENSE"), [name])
        add("cryptography", "cryptography", version("cryptography"), "Apache-2.0 OR BSD-3-Clause", "Python",
            self.pin("cryptography", "LICENSE", "LICENSE.APACHE", "LICENSE.BSD"), ["cryptography"])
        add("pycryptodomex", "PyCryptodomex", version("pycryptodomex"), "BSD-2-Clause AND public domain", "Python",
            self.pin("pycryptodomex", ("LICENSE.rst", r"[^/]+/LICENSE\.rst")), ["pycryptodomex"])

        dist = r"[^/]+\.dist-info/(?:licenses/)?"
        for name, license, members in [
            ("pycparser", "BSD-3-Clause", ["LICENSE"]),
            ("pyamiibo", "GPL-3.0", ["LICENSE.txt", "METADATA"]),
            ("requests", "Apache-2.0", ["LICENSE", "NOTICE"]),
            ("urllib3", "MIT", ["LICENSE.txt"]),
            ("idna", "BSD-3-Clause", ["LICENSE.md"]),
            ("charset-normalizer", "MIT", ["LICENSE"]),
            ("certifi", "MPL-2.0", ["LICENSE"]),
            ("bitstring", "MIT", ["LICENSE"]),
            ("pexpect", "ISC", ["LICENSE"]),
            ("ptyprocess", "ISC", ["LICENSE"]),
        ]:
            texts = self.pin(name, *[(m, dist + re.escape(m)) for m in members])
            if name == "certifi":
                texts.append(("Mozilla Public License 2.0", Path("/usr/share/common-licenses/MPL-2.0").read_text()))
            add(name, name, version(name), license, "Python", texts, [name],
                note="Shipped as source, as published." if name == "certifi" else None)
        add("ansicolors", "ansicolors", version("ansicolors"), "ISC", "Python",
            self.pin("ansicolors", ("METADATA", dist + "METADATA"), ("colors/colors.py", r"colors/colors\.py")),
            ["ansicolors"], note="The wheel has no license file; these are its metadata and source.")
        add("base58", "base58", version("base58"), "MIT", "Python",
            self.pin("base58", ("METADATA", dist + "METADATA"), ("base58.py", r"base58\.py"))
            + [("MIT License", mit("2015 David Keijser"))],
            ["base58"], note="The wheel has no license file; these are its metadata, source and the license "
                             "of https://github.com/keis/base58.")
        ripemd = self.cache.member("sslcrypto", r"sslcrypto/_ripemd\.py")
        add("sslcrypto", "sslcrypto", version("sslcrypto"), "MIT AND BSD-2-Clause", "Python",
            self.pin("sslcrypto", ("LICENSE", dist + "LICENSE"))
            + [("sslcrypto/_ripemd.py", head(ripemd, r"SUCH DAMAGE\."))], ["sslcrypto"])
        add("pyaes", "pyaes", version("pyaes"), "MIT", "Python",
            self.pin("pyaes", ("LICENSE.txt", r"[^/]+/LICENSE\.txt")), ["pyaes"])

    def ndk(self):
        ndk = self.sdk / "ndk" / build.NDK_VERSION
        notice = next(ndk.glob("toolchains/llvm/prebuilt/*/NOTICE")).read_text(errors="replace")
        llvm = notice[:notice.index("Software from third parties included in the LLVM Project:")].rstrip("=\n")
        self.add("llvm-runtime", "libc++, compiler-rt and libatomic (Android NDK)", build.NDK_VERSION,
                 "Apache-2.0 WITH LLVM-exception", "client, tools, Python", [("LLVM license", llvm)],
                 source="https://android.googlesource.com/toolchain/llvm-project", ndk=build.NDK_VERSION)

        features = (ndk / "sources/android/cpufeatures/cpu-features.c").read_text()
        self.add("ndk-cpufeatures", "cpufeatures (Android NDK)", build.NDK_VERSION, "BSD-2-Clause", "tools",
                 [("cpu-features.c", head(features, r"\*/"))],
                 source="https://android.googlesource.com/platform/ndk", note="Linked into Tesseract.")

    def toolchains(self):
        exception = (NOTICES / "gcc-exception-3.1.txt").read_text()
        self.add("libgcc", "libgcc (Arm GCC toolchain)", "the build machine's arm-none-eabi-gcc",
                 "GPL-3.0-or-later WITH GCC-exception-3.1", "firmware",
                 [("GCC Runtime Library Exception", exception)] + self.up("LICENSE.txt"),
                 source="https://gcc.gnu.org/", note="The toolchain is not pinned by build.py.")
        sysroot = Path(subprocess.check_output(["rustc", "--print", "sysroot"], text=True).strip())
        licenses = sysroot / "share/doc/rust/licenses"
        self.add("rust-std", "Rust standard library", "the build machine's rustc", "MIT OR Apache-2.0",
                 "Python (cryptography)",
                 [(n, (licenses / f"{n}.txt").read_text()) for n in ["MIT", "Apache-2.0"]],
                 source="https://github.com/rust-lang/rust", note="The toolchain is not pinned by build.py.")

    def crates(self):
        """The Rust crates statically linked into cryptography's module."""
        with tempfile.TemporaryDirectory() as temporary:
            with tarfile.open(self.cache.fetch("cryptography")) as t:
                t.extractall(temporary, filter="data")
            root = next(Path(temporary).iterdir())
            manifest = root / "src/rust/Cargo.toml"
            linked = set()
            for abi in build.ABIS.values():
                out = subprocess.check_output(
                    ["cargo", "tree", "--locked", "--manifest-path", manifest, "--target", abi["rust"],
                     "-e", "normal,no-proc-macro", "--prefix", "none", "-f", "{p}"], text=True)
                linked |= {tuple(line.split()[:2]) for line in out.splitlines() if line}
            meta = json.loads(subprocess.check_output(
                ["cargo", "metadata", "--locked", "--format-version", "1", "--manifest-path", manifest]))
            for package in sorted(meta["packages"], key=lambda p: p["name"]):
                name, ver = package["name"], package["version"]
                if (name, "v" + ver) not in linked or name.startswith("cryptography"):
                    continue
                directory = Path(package["manifest_path"]).parent
                texts = [(p.name, p.read_text(errors="replace")) for p in sorted(directory.iterdir())
                         if p.is_file() and re.match(r"(?i)(licen[cs]e|copying|notice|unlicense)", p.name)]
                if not texts:
                    texts = [("Cargo.toml", (directory / "Cargo.toml").read_text())]
                self.add(f"crate-{name}-{ver}", f"{name} (Rust crate)", ver, package["license"],
                         "Python (cryptography)", texts,
                         source=f"https://crates.io/api/v1/crates/{name}/{ver}/download")

    def android(self):
        out = subprocess.check_output(
            [str(ROOT / "gradlew"), "-q", ":app:dependencies", "--configuration", "releaseRuntimeClasspath",
             "-Ppm3.skipNative"], cwd=ROOT, text=True)
        # Gradle reports a dependency it could not download in the tree and still exits with 0
        failed = [line for line in out.splitlines() if re.search(r"\bFAILED\b", line)]
        if failed:
            raise SystemExit("Gradle could not resolve every dependency:\n" + "\n".join(failed))
        found = {}
        for line in out.splitlines():
            match = re.search(r"--- ([\w.\-]+):([\w.\-]+)(?::([\w.\-]+))?(?: -> ([\w.\-]+))?(.*)", line)
            if match and "(c)" not in match.group(5):
                found[f"{match.group(1)}:{match.group(2)}"] = match.group(4) or match.group(3)
        families = [
            ("androidx", "AndroidX and Jetpack Compose", "androidx.", "https://android.googlesource.com/platform/frameworks/support"),
            ("kotlin", "Kotlin standard library and JetBrains annotations", ("org.jetbrains.kotlin:", "org.jetbrains:"), "https://github.com/JetBrains/kotlin"),
            ("coroutines", "kotlinx.coroutines", "org.jetbrains.kotlinx:", "https://github.com/Kotlin/kotlinx.coroutines"),
            ("jspecify", "JSpecify", "org.jspecify:", "https://github.com/jspecify/jspecify"),
            ("guava-listenablefuture", "Guava ListenableFuture", "com.google.guava:", "https://github.com/google/guava"),
        ]
        apache = self.pin("cryptography", "LICENSE.APACHE")
        left = dict(found)
        for ident, name, prefixes, source in families:
            mine = {k: left.pop(k) for k in list(left) if k.startswith(prefixes)}
            if mine:
                listing = "".join(f"{k}:{v}\n" for k, v in sorted(mine.items()))
                self.add(ident, name, f"{len(mine)} libraries", "Apache-2.0", "app",
                         [("Libraries", listing)] + apache, source=source, maven=sorted(mine))
        # not Apache-2.0 like the families above, so it is added on its own rather than folded
        # into one of them; license per the artifact's own POM (<licenses>: "Public Domain").
        xz_java = "org.tukaani:xz"
        if xz_java in left:
            version = left.pop(xz_java)
            self.add("xz-java", "XZ for Java", version, "Public domain", "app",
                      [("Libraries", f"{xz_java}:{version}\n"),
                       ("xz-java-LICENSE.txt", (NOTICES / "xz-java-LICENSE.txt").read_text())],
                      source="https://tukaani.org/xz/java.html", maven=[xz_java])
        if left:
            raise SystemExit(f"add a family for these Gradle dependencies: {sorted(left)}")

    def vendored(self):
        """Sources copied into app/src/main/java, pinned by the record next to them."""
        directory = ROOT / "app/src/main/java/com/hoho/android/usbserial"
        record = (directory / "VENDORED.txt").read_text()

        def value(label):
            return re.search(rf"^{label}:\s+(\S+)", record, re.M).group(1)

        self.add("usb-serial-for-android", "usb-serial-for-android (USB serial adapter drivers)", value("Tag"),
                 "MIT", "app", [("LICENSE.txt", (directory / "LICENSE.txt").read_text())],
                 source=f"https://github.com/mik3y/usb-serial-for-android/tree/{value('Tag')}",
                 note="The CP210x, FTDI, CH34x and PL2303 drivers, copied unmodified into the app.",
                 archive={"url": value("Source archive"), "sha256": value("Archive SHA-256")})

    def assets(self):
        for ident, name, version, license, file, source in [
            ("three", "three.js", "r" + re.search(r'"three":\s*"\^?0\.(\d+)',
             (ROOT / "art/viewer/package.json").read_text()).group(1), "MIT", "three-LICENSE.txt",
             "https://github.com/mrdoob/three.js"),
            ("material-icons", "Material Icons", "vendored", "Apache-2.0", "material-icons-LICENSE.txt",
             "https://github.com/google/material-design-icons"),
        ]:
            self.add(ident, name, version, license, "app", [(file, (NOTICES / file).read_text())], source=source)

    def write(self, commit):
        ids = [c["id"] for c in self.components]
        if len(ids) != len(set(ids)):
            raise SystemExit("duplicate component ids")
        texts = NOTICES / "texts"
        texts.mkdir(exist_ok=True)
        for old in texts.glob("*.txt"):
            old.unlink()
        for name, content in self.texts.items():
            (NOTICES / name).write_text(content)
        (NOTICES / "components.json").write_text(json.dumps(
            {"upstream": commit, "upstreamUrl": UPSTREAM_URL, "appUrl": APP_URL, "components": self.components},
            indent=1, ensure_ascii=False) + "\n")


def source_bundle(path, cache, notices):
    """Everything needed to rebuild: app, submodule, pinned downloads, crates."""
    def git_tar(repository):
        return io.BytesIO(subprocess.check_output(["git", "-C", repository, "archive", "--format=tar", "HEAD"]))

    with tarfile.open(path, "w") as out:
        for prefix, repository in [("app", ROOT), ("app/third_party/proxmark3", UPSTREAM)]:
            with tarfile.open(fileobj=git_tar(repository)) as source:
                for member in source.getmembers():
                    data = source.extractfile(member) if member.isfile() else None
                    member.name = f"{prefix}/{member.name}"
                    out.addfile(member, data)
        for pin in [*build.PINS, *build.WHEELS, *EXTRA]:
            archive = cache.fetch(pin)
            out.add(archive, f"downloads/{archive.name}")
        for component in notices.components:
            if component["id"].startswith("crate-"):
                _, _, rest = component["id"].partition("-")
                with urllib.request.urlopen(urllib.request.Request(
                        component["source"], headers={"User-Agent": "pm3-android-build"})) as response:
                    data = response.read()
                info = tarfile.TarInfo(f"crates/{rest}.crate")
                info.size = len(data)
                out.addfile(info, io.BytesIO(data))


def release_notes(path):
    """What a release was built from, for its description."""
    def commit(repository):
        return subprocess.check_output(["git", "-C", repository, "rev-parse", "HEAD"], text=True).strip()

    lines = ["## Source", "",
             "The attached `source` tar file is the corresponding source of the APKs: the app, the Iceman "
             "submodule, every pinned download and the Rust crates. GitHub's own source archives leave the "
             "submodule out.", "",
             f"- App: {APP_URL}/tree/{commit(ROOT)}",
             f"- Proxmark3 (Iceman): {UPSTREAM_URL}/tree/{commit(UPSTREAM)}", "",
             "Patches applied to it (native/patches):", ""]
    lines += [f"- {p.name}" for p in sorted((ROOT / "native/patches").glob("*.patch"))]
    lines += ["", "Pinned downloads (file, SHA-256, URL):", ""]
    for name, (file, sha, urls) in sorted({**build.PINS, **build.WHEELS, **EXTRA}.items()):
        lines.append(f"- `{file}` `{sha}` {urls[0]}")
    path.write_text("\n".join(lines) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--cache", type=Path, default=Path.home() / ".cache/pm3-android")
    parser.add_argument("--sdk", type=Path)
    parser.add_argument("--source-bundle", type=Path)
    parser.add_argument("--release-notes", type=Path)
    args = parser.parse_args()
    commit = subprocess.check_output(["git", "-C", str(UPSTREAM), "rev-parse", "HEAD"], text=True).strip()
    cache = Cache(args.cache)
    notices = Notices(cache, build.Builder._find_sdk(args.sdk))
    notices.app(commit)
    notices.upstream_parts(commit)
    notices.pinned()
    notices.ndk()
    notices.toolchains()
    notices.crates()
    notices.android()
    notices.vendored()
    notices.assets()
    notices.write(commit)
    print(f"{len(notices.components)} components, {len(notices.texts)} texts")
    if args.source_bundle:
        source_bundle(args.source_bundle, cache, notices)
        print(f"source bundle: {args.source_bundle}")
    if args.release_notes:
        release_notes(args.release_notes)


if __name__ == "__main__":
    main()
