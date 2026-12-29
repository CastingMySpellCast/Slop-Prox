# Proxmark Pocket

A native Android app that ships the full upstream **RRG/Iceman Proxmark3 / Proxmark5** client and runs it on the phone, with a Material 3 tool suite, an interactive ANSI `pm3>` terminal, multi-transport connectivity, and an offline 3D RDV4 hardware viewer. Built with Kotlin, Jetpack Compose, Material 3 and the NDK. Works on Android 8.0 and later.

<p>
  <img src="docs/home.png" width="30%" alt="Home: a connected reader and the guided scan card">
  <img src="docs/tools.png" width="30%" alt="Tools: the command catalog, diagnostics, the reader and the phone">
  <img src="docs/exploded.png" width="30%" alt="Standalone 3D viewer showing the battery cell and both antenna layers">
</p>

## Finding things

The app is organised by task. Each result decides what is offered next, so the common jobs need no commands.

| Tab | Holds |
| --- | --- |
| **Home** | The connection (with reconnect and USB, BLE and Wi-Fi shortcuts) and the guided scan card with its recommended next steps |
| **Cards** | The saved tag wallet, **Dumps and keys** (vault, editor, compare, dictionaries, import and export) and diagnostic **History** |
| **Tools** | **Search commands** and the HF, LF, scripts and hardware catalog, diagnostics, **Reader bench**, **Firmware**, **Passport** and **Phone NFC** |
| **Terminal** | The interactive `pm3>` console |
| **Guide** | Pairing steps and help. It can be taken out of the bar in Settings |

**Settings** (the gear on any tab) has Field Mode, light or dark, seven themes, the 3D model and About and licenses. The **Field** button next to it opens the one-handed cockpit.

## Full RRG/Iceman Capabilities

Proxmark Pocket builds the real upstream [`RfidResearchGroup/proxmark3`](https://github.com/RfidResearchGroup/proxmark3) client, with the patches in `native/patches/`, for arm64-v8a and armeabi-v7a and runs it as its own process on a pseudo-terminal. It ships with the client's key dictionaries, Lua and Python scripts, command scripts, Wiegand tables, and ATR/AID/hardnested resources.

- **Interactive `pm3>` Terminal**: Run any RRG/Iceman command (`hw`, `lf`, `hf`, `mem`, `smart`, `nfc`, `trace`, `data`, `wiegand`, `analyse`, `script`, `prefs`, `reveng`, etc.) with live streaming ANSI color output, completion of commands, options, choices and file names, earlier commands offered as you type, a running script’s question shown with its answers as buttons, arrow and Esc keys for `hf iclass tagsim`, find-in-scrollback, font-size zoom (`10–18 sp`), word-wrap toggle, custom persistent macro chips, save-log-to-file, persistent command history (`↑` / `↓`), interactive `Send Enter`, and `Stop`, which presses Enter as on a desktop and ends the client on a second press.
- **Guided Flow and Visual Tool Suite**:
  - **Guided Workflow ("If This → Then That")**: On **Home** — tap **Scan Tag (Auto)** (or **Phone NFC** using Android’s built-in NFC reader even with no Proxmark connected) to identify HF/LF cards and surface pre-filled next steps (MIFARE Classic `autopwn` → Gen1A `cload` / Gen2 `restore` / `sim` with swap-card placement prompts; EM410x/HID → 1-tap T5577 clone; sniff → `trace list` & `loclass`), persistent **Tag Wallet**, 1-tap **Sync keys → `custom_keys.dic`**, and an inline live ANSI console.
  - **Live RF Oscilloscope & Trace Timeline**: Real-time `hw tune` voltage sparkline + peak meter, pinch-zoomable `g_GraphBuffer` LF oscilloscope with A/B measurement cursors (Δ samples, μs, estimated bitrate) and `g_DemodBuffer` decoded bit strip, plus a visual **Trace Timeline** dissecting Rdr→Tag / Tag→Rdr frames with CRC badges and tap-to-inspect detail.
  - **Interactive Dump Editor, Diff & Cross-Format Conversion**: Browse `~/.proxmark3/`, inspect and edit MIFARE Classic (UID/BCC auto-recalc, Key A/B, access-bits presets, value blocks), NTAG/Ultralight (ASCII/NDEF pages, config/lock bytes), and T5577 (block 0 bitrate/modulation/blocks/password) dumps, compare any two dumps side-by-side (`Diff`), convert/export across **`.bin` / `.mfd`**, **upstream Iceman `.json`** (`mfc v2`/`v3`, `mfu`, `t55x7`), **`.eml`**, **Flipper Zero `.nfc` & `.rfid`** (with 1-tap T5577 clone/sim), and **MIFARE Classic Tool `.mct`**, manage custom `.dic` key dictionaries, and export files via Android `FileProvider`.
  - **Search & Auto / HF / LF / Hardware / Scripts**: Full parameterized tools for MIFARE Classic/Ultralight/NTAG/DESFire/Plus, ISO 14443-A/B, ISO 15693, iCLASS, FeliCa, LEGIC, Topaz, EMV/PIV/FIDO, EM410x/HID/AWID/Indala/IOProx/Paradox/Pyramid/Viking/FDX-B/Hitag, T55xx, RDV4 SPI flash & ISO-7816 smartcard (with automatic RDV4/PM5 capability filtering), bundled Lua & cmd scripts, and `.elf` **Firmware Flasher** (`pm3_flash`) with USB OTG bootloader re-enumeration permission handoff.
- **Native Android Phone NFC Suite (Standalone — No Proxmark Needed)**: Use your phone’s built-in 13.56 MHz NFC antenna directly under **Tools → Phone NFC** (or from **Home**, **Field Mode**, and the **Dump Editor**):
  - **MIFARE Classic Dictionary Dump & Gen2/CUID Clone**: Check keys from `custom_keys.dic` + bundled Iceman `.dic` files, dump sectors & `*-key.bin` straight into Dumps and keys, and write/clone dumps (including Block 0 UID on Gen2/CUID magic cards with trailer access-bit safety validation).
  - **NTAG213/215/216 & MIFARE Ultralight**: Auto-detect chip size via `GET_VERSION`, optional 4-byte `PWD_AUTH`, dump all pages → Dumps and keys, and write user pages back to blank/unlocked tags.
  - **NDEF Writer & Phone HCE Emulator**: Write URL, Text, and tap-to-join Wi-Fi (`application/vnd.wfa.wsc`) NDEF tags; emulate an NFC Forum Type 4 NDEF Tag (`AID D2760000850101`) via Android Host Card Emulation (`PocketHceService`) with a live 13.56 MHz ISO-DEP reader APDU counter.
  - **DESFire, EMV, ISO 15693 & Raw APDU Console**: Probe DESFire `GET_VERSION` + AIDs, read contactless EMV PPSE/AIDs/masked PAN, dump ISO 15693 (`NfcV`) memory blocks to a file, and run custom hex C-APDUs over `IsoDep` with decoded ISO 7816-4 status words.
- **Connected Proxmark Live Instrument Deck**: With a Proxmark3 RDV4, PM3 Easy, or Proxmark5 connected, **Tools → Reader bench** is an active RF bench with live board/MCU/OS/FPGA capability badges, visual dual-band **LF 125 kHz** & **HF 13.56 MHz** antenna voltage health meters, and 1-tap Proxmark-exclusive superpowers (**LF 125 kHz + T5577**, **MIFARE Autopwn/Hardnested**, **HF 14A RF Sniff**, **LF Oscilloscope**, **Card Emulation**).
- **Focused Field Mode & 7 Themes**: Toggle **Field** from the top bar (or Settings) for a distraction-free one-handed cockpit that runs native Phone NFC controls standalone and automatically upgrades to a dual-band Proxmark RF dock when connected. Switch instantly between **Pocket** (the default), **Terracotta**, **Slate**, **OLED Black** (true `#000000` stealth), **Phosphor**, **Amber Lab**, and **Daylight** (high-contrast outdoor) palettes.
- **Process-Scoped Session Resilience & Offline Engine**: Active hardware links, long-running RF attacks (`hardnested`, `sniff`), firmware flashes, and streaming terminal buffers live in `SessionController` + `Pm3ForegroundService` across Activity recreation. Offline Iceman CLI commands (`help`, `wiegand`, `analyse`, `trace`, `hf mf view`, `nfc decode`, Lua scripts) run locally even with no reader attached.

## Supported Transports

All Android hardware streams are bridged into the RRG/Iceman client via Android's abstract-namespace Unix domain sockets (`socket:<name>`), or directly via `tcp:host:port`:

- **Bluetooth Classic SPP**: Proxmark3 RDV4 + Blue Shark add-on (pair `PM3_RDV4.0` in Android Settings first).
- **USB OTG Serial (CDC-ACM)**: Wired Proxmark3 RDV4, PM3 Easy, Generic Proxmark3, and Proxmark5 over USB-C / OTG cable with auto-attach detection and bootloader permission handoff (no root required).
- **USB serial adapters**: A CP210x, FTDI, CH34x or PL2303 adapter wired to the reader’s UART, at a baud rate you choose. Firmware can’t be flashed this way; use the reader’s own USB port.
- **Bluetooth Low Energy (BLE)**: Proxmark5 BWM and BLE UART/SPP modules with GATT 133 retry & MTU negotiation (scans with `neverForLocation` on Android 12+).
- **Wi-Fi / TCP**: Direct `tcp:<host>:<port>` connection to Proxmark5 BWM Wi-Fi or a TCP-UART bridge.

## Explore the reader (3D Viewer)

Tap the reader or its **3D** badge on **Home** (after your first connection, **Settings → 3D model**) to inspect the interactive offline RDV4 + Blue Shark 3D model (Closed, Open, Exploded views, antenna swaps, and part highlighting). Runs offline inside Android System WebView from four packaged assets with network loads blocked.

If WebGL or the model fails to load, the **Offline parts guide** keeps the hardware choices and part descriptions available. Select **Retry 3D** to reload the viewer. When the graphics context returns on its own, the model reopens with the current selection. The guide needs a working WebView. All changes in this view affect the illustration only.

With a keyboard, use Tab to reach the model, the arrow keys to rotate, plus or minus to zoom and Home to reset. Press Enter or Space on a part to read its description without moving focus away from the list.

### Testing the viewer independently

The browser tests exercise the packaged assets and an optional self-contained HTML file. Use Node.js 20 or newer and Python with Playwright and Chromium installed. Set `CHROMIUM` to a local browser executable if needed.

```sh
cd art/viewer
npm ci
npm run build -- ../../../pocket-viewer.html
python3 test_viewer.py ../../../pocket-viewer.html
```

## App privacy

On Android 13 and newer, Pocket asks Android to hide the app preview in Recents. You can still take screenshots while using the app. File sharing is limited to the app’s workspace, the photo the camera writes while scanning a passport’s MRZ, and copies of pictures you share. Other temporary files stay private.

The app’s data is left out of Android’s cloud backup and phone-to-phone transfer. HTML and SVG files opened from the workspace, which also holds imported files, can’t run scripts or load anything from the network.

## Building and testing

Clone with submodules so upstream `RfidResearchGroup/proxmark3` is checked out at `third_party/proxmark3`:

```sh
git clone --recurse-submodules https://github.com/CastingMySpellCast/Slop-Prox.git
cd Slop-Prox
```

Requirements: JDK 17 or newer, Android SDK Platform 35, Build Tools 35.0.0, Android NDK `28.2.13676358`, CMake and Ninja, `make`, `git`, `awk`, `bison`, a host C/C++ compiler, Rust with the Android targets, `arm-none-eabi-gcc` with newlib for the firmware, and `libbz2-dev` and `liblz4-dev` for the desktop client the tests run. `native/build.py` and `native/host.py` say what each part is for.

```sh
# Unit tests, including ones that run the desktop build of the client, and a debug APK
./gradlew testDebugUnitTest assembleDebug

# Minified R8 release APK (universal)
./gradlew assembleRelease

# Per-ABI split release APKs (arm64-v8a, armeabi-v7a, universal)
./gradlew -PsplitAbis=true assembleRelease
```

Optional private release signing can be supplied via environment variables or Gradle `-P` properties (`PM3_KEYSTORE_PATH`, `PM3_KEYSTORE_PASSWORD`, `PM3_KEY_ALIAS`, `PM3_KEY_PASSWORD`); when unset, `assembleRelease` falls back to the public `app/test-release.keystore` so release APKs are immediately installable and upgrade-compatible. In CI the keystore secrets are used only for `v*` release tags; other builds are signed with the public test key, so Android will not install them over a release signed with yours.

The Compose screens are tested with Robolectric: every page opens in both themes, on a small phone with large text, and sideways. `-Pscreens=build/screens` saves a picture of each.

## Changing the interface

[docs/UI.md](docs/UI.md) is the reference for people and coding agents. Every page is one entry in `Pages.kt`, which also says where it is listed, and the shell builds the menus, top bar, Back and wide layout from it. Shared parts and design tokens are in `ui/`. Debug builds show them under **Settings → UI kit**.

## License & Credits

Because Proxmark Pocket is built from and distributes the upstream [`RfidResearchGroup/proxmark3`](https://github.com/RfidResearchGroup/proxmark3) client, this project is licensed under **GNU GPLv3 or later** (see [LICENSE](LICENSE)).

- Upstream Proxmark3 / Iceman client, dictionaries, Lua scripts, and resources: [RFID Research Group](https://github.com/RfidResearchGroup/proxmark3) (GPLv3+).
- [Tesseract](https://github.com/tesseract-ocr/tesseract) and its `eng` model from [tessdata_fast](https://github.com/tesseract-ocr/tessdata_fast) (Apache 2.0), with [Leptonica](https://github.com/DanBloomberg/leptonica) (BSD 2-clause), read the MRZ from a photo for the passport viewer.
- Google [Material Icons](https://github.com/google/material-design-icons) (Apache 2.0, see [notices/material-icons-LICENSE.txt](notices/material-icons-LICENSE.txt)).
- [Three.js](https://threejs.org/) (MIT, see [notices/three-LICENSE.txt](notices/three-LICENSE.txt)).
- Proxmark Pocket is an independent project and is not affiliated with RFID Research Group.
