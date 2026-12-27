# Proxmark Pocket

A native Android companion embedding the full upstream **RRG/Iceman Proxmark3 / Proxmark5** client (`libpm3rrg_rdv4`) with a Material 3 tool suite, an interactive ANSI `pm3>` terminal, multi-transport connectivity, and an offline 3D RDV4 hardware viewer. Built with Kotlin, Jetpack Compose, C/JNI (NDK), and Material 3. Works on Android 8.0 and later.

<p>
  <img src="docs/device.png" width="30%" alt="Device screen in light mode">
  <img src="docs/exploded.png" width="30%" alt="Standalone 3D viewer showing the battery cell and both antenna layers">
  <img src="docs/commands.png" width="30%" alt="Hardware commands and sample Bluetooth response times">
</p>

## Full RRG/Iceman Capabilities

Proxmark Pocket statically compiles and embeds the real upstream [`RfidResearchGroup/proxmark3`](https://github.com/RfidResearchGroup/proxmark3) client (`client/experimental_lib`) via JNI (`libpm3_jni.so`), along with its bundled key dictionaries, Lua libraries (`pm3_cmd.lua`, `mfc_default_keys.lua`), Lua scripts, command scripts, Wiegand tables, and ATR/AID/hardnested resources.

- **Interactive `pm3>` Terminal**: Run any RRG/Iceman command (`hw`, `lf`, `hf`, `mem`, `smart`, `nfc`, `trace`, `data`, `wiegand`, `analyse`, `script`, `prefs`, `reveng`, etc.) with live streaming ANSI color output, live autocomplete powered by upstream `pm3line_vocabulary`, a contextual 1-line **Suggested Next Steps** bar for the last detected tag or trace, persistent command history (`↑` / `↓`), interactive `Send Enter`, and soft `Stop (^C)` interrupt via upstream `kbd_set_hook`.
- **Visual Tool Suite (`Tools`)**:
  - **Guided Workflow ("If This → Then That")**: Default landing tab — tap **Scan Tag (Auto)** to identify HF/LF cards and automatically surface pre-filled next steps (e.g., MIFARE Classic `autopwn` → Gen1A `cload` / Gen2 `restore` / `sim` with swap-card placement prompts; EM410x/HID → 1-tap clone onto a checked T5577 blank; sniff → `trace list` & `loclass`) with an inline live ANSI output console.
  - **Search & Auto**: `auto`, `hf search`, `lf search`, ISO 14443-A/B, ISO 15693, iCLASS, FeliCa, LEGIC, Topaz.
  - **HF / MIFARE / NFC**: MIFARE Classic (`info`, `autopwn`, `chk`, `dump`, `restore`, `cload`, `csetuid`, `sim`, `view`, `mad`, `ndefread`), Ultralight / NTAG (`info`, `dump`, `restore`, `ndefread`, `sim`), DESFire, MIFARE Plus, ISO 14443-A sniff/sim/raw APDU, iCLASS dump & Loclass, EMV, PIV, FIDO — with auto-prefilled dumps/keys and tap-to-pick file & dictionary chips.
  - **LF / RFID / T55xx**: EM410x, HID Prox, AWID, Indala, IOProx, Paradox, Pyramid, Viking, FDX-B, Hitag read/clone/sim; T55xx detect/info/dump/chk/read/write/wipe; raw LF capture, sniff, and tune.
  - **Hardware / RDV4 / PM5**: `hw version`, `hw status`, `hw tune`, `hw ping`, `hw standalone`, Proxmark5 BWM status (`pm5 bwm info`), RDV4 SPI flash & SPIFFS (`mem`), RDV4 ISO-7816 smartcard (`smart`) with automatic RDV4/PM5 hardware filtering (and a "Show all" toggle), plus an `.elf` **Firmware Flasher** (`pm3_flash`) over USB OTG or Wi-Fi TCP.
  - **Analyse, Trace & Scripts**: Dissect RF traces (`trace list -t ...`), Wiegand format encoder/decoder, CRC/checksum analyzers (`analyse crc`, `analyse chksum`), NDEF decoder, raw LF demodulator, and a runner for all bundled **Lua** and **cmd** scripts.
  - **Workspace Vault**: Browse `~/.proxmark3/`, inspect dumps/logs in text or hex view, run `hf mf view` / `trace load` / `nfc decode` directly on files, import files from Android storage, share, or delete.
- **Offline Engine & Demo Mode**: Offline Iceman commands (`help`, `wiegand`, `analyse`, `trace`, `hf mf view`, `nfc decode`, Lua scripts) run locally in the native engine even with no reader attached. **Try demo** supplies sample data without hardware.

## Supported Transports

All Android hardware streams are bridged into the embedded RRG/Iceman client via Android's abstract-namespace Unix domain sockets (`socket:<name>`), or directly via `tcp:host:port`:

- **Bluetooth Classic SPP**: Proxmark3 RDV4 + Blue Shark add-on (pair `PM3_RDV4.0` in Android Settings first).
- **USB OTG Serial (CDC-ACM)**: Wired Proxmark3 RDV4, PM3 Easy, Generic Proxmark3, and Proxmark5 over USB-C / OTG cable (no root required).
- **Bluetooth Low Energy (BLE)**: Proxmark5 BWM and BLE UART/SPP modules (scans with `neverForLocation` on Android 12+).
- **Wi-Fi / TCP**: Direct `tcp:<host>:<port>` connection to Proxmark5 BWM Wi-Fi or a TCP-UART bridge.

## Explore the reader (3D Viewer)

Tap the reader or its **3D** badge on **Device** to inspect the interactive offline RDV4 + Blue Shark 3D model (Closed, Open, Exploded views, antenna swaps, and part highlighting). Runs offline inside Android System WebView from four packaged assets with network loads blocked.

## Building and testing

Clone with submodules so upstream `RfidResearchGroup/proxmark3` is checked out at `third_party/proxmark3`:

```sh
git clone --recurse-submodules https://github.com/CastingMySpellCast/Slop-Prox.git
cd Slop-Prox
```

Requirements: JDK 17, Android SDK Platform 35, Build Tools 35.0.0, Android NDK `27.2.12479018`, CMake `3.22.1+` (tested with `3.31.6`), and `awk`.

```sh
./gradlew testDebugUnitTest assembleDebug
```

The installable debug APK (including `arm64-v8a` and `armeabi-v7a` native `libpm3_jni.so` libraries and bundled Iceman dictionaries/Lua scripts/resources) is written to `app/build/outputs/apk/debug/app-debug.apk`.

## License & Credits

Because Proxmark Pocket statically links the upstream [`RfidResearchGroup/proxmark3`](https://github.com/RfidResearchGroup/proxmark3) client library, this project is licensed under **GNU GPLv3 or later** (see [LICENSE](LICENSE)).

- Upstream Proxmark3 / Iceman client, dictionaries, Lua scripts, and resources: [RFID Research Group](https://github.com/RfidResearchGroup/proxmark3) (GPLv3+).
- Google [Material Icons](https://github.com/google/material-design-icons) (Apache 2.0, see [notices/material-icons-LICENSE.txt](notices/material-icons-LICENSE.txt)).
- [Three.js](https://threejs.org/) (MIT, see [notices/three-LICENSE.txt](notices/three-LICENSE.txt)).
- Proxmark Pocket is an independent project and is not affiliated with RFID Research Group.
