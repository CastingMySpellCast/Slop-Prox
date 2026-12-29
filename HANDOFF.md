# Handoff (2026-12-28)

Proxmark Pocket with full Iceman client parity. Read this before changing anything.
**Nothing has been tested on a real phone or a real Proxmark3.**

## Where things are

- `main` holds the app with the new scan/copy interface. Later fixes are on
  `claude/relaxed-einstein-dvycm1`, not yet in `main`: merge it before a release.
  `claude/iceman-full-parity` is a snapshot from before the new interface, plus four later fixes. It
  lacks the other fixes made since, including ones that stop data loss, so don't ship from it.
- How the interface is put together: [docs/UI.md](docs/UI.md). Pages are listed in `Pages.kt`.
- Upstream Iceman is pinned by the `third_party/proxmark3` submodule. After switching branches run
  `git submodule update --init --recursive` and never commit a submodule change by accident.
- App changes to upstream C code are patches in `native/patches/`, applied in file-name order by
  `native/build.py` (Android) and `native/host.py` (desktop test build). The next free numbers are
  0613 for app changes and 0962 for hardening.

## Build and test

```
python3 native/build.py --abis "" --firmware default   # firmware images
python3 native/host.py                                 # desktop client used by tests
python3 native/test/test_flash.py
python3 native/test/test_client.py
python3 native/test/test_card_data.py                  # Pillow needed for its real-image cases
python3 native/test/test_clone.py                      # the bundled pm3-clone.sh
./gradlew testDebugUnitTest -Ppm3.skipNative           # -Pscreens=build/screens saves a picture of each page
./gradlew assembleDebug                                # full app, needs the Android NDK
```

There are 800 app, 37 flashing, 10 client, 45 card data and 8 clone tests. CI runs these suites.
`differential.py`, `online.py` and `upstream.py` in `native/test/` need an Android system image and
are not part of that. `online.py` and `online_cases.py` are a draft that was never reviewed or run.

## Before the next release

- Try it on a real phone with a real Proxmark3, on tags you own: connect over Bluetooth, USB and
  Wi-Fi, scan, copy to a blank, then flash and recover.
- Use your own signing key: add the repository secrets `PM3_KEYSTORE_BASE64`, `PM3_KEYSTORE_PASSWORD`,
  `PM3_KEY_ALIAS`, `PM3_KEY_PASSWORD`. Without them a release is signed with the public test keystore in
  the repository (v1.4.0 included). Changing keys means users reinstall, unless you use APK key rotation.
  Keep publishing the debug APK for the time being (owner's choice).
- The manual "all firmware" CI workflow passed on `7a86e0e` (28 December 2026). Run it again on the
  commit you release.

## Open questions for the owner

- Should tagged releases fail when the signing key is missing?
- `AGENTS.md` says "No Internet permission". The app has it, and had it before the new interface, for
  network connections to readers. Which should hold?
- Some bundled upstream files have no established redistribution terms (`sim024.bin`, the Amiibo
  `key_retail.bin`), and others limit use (the Artery board package, some scripts). The app's license
  screen lists them; decide whether to keep shipping them.

## Open work

- The release audit (F01-F18), the first batch of the code review and the three findings named here
  before (a Vault dump becoming the clone source, a decoder's "UID" line, the tune meter) are fixed.
  The full list of the other review findings is not in the repository.
- Connecting to a reader that makes its own Wi-Fi network (no internet) is untested on a device.
  With mobile data on, Android may send the client's traffic over mobile data, as the app binds no
  network. A failed TCP, UDP or WebSocket connect only tells the user to turn mobile data off.
- `native/test/audit-findings.md` lists the parity findings still open in its first table. Fuzzing also
  left loads of invalid `bool` values in upstream's `mifarehost.c`, `cmdhficlass.c` and
  `cmdlft55xx.c`, and a few simulator cases that run into its 40 s limit. Neither was looked into.
- The flow engine (`flow/`) and `cards/CardsModel` are used only by tests.
- An MCT file holding only sectors 0-4 is taken for a Mini. A partly read 1K card looks the same.
- `ToolsScreen.kt`, `VaultUi.kt`, `Commands.kt` and the other larger screens still style themselves
  instead of using `ui/`.
- The pages changed on this branch have not been looked at as pictures (`-Pscreens`).
- Some patches fix problems in upstream Iceman that are worth reporting there, among them 0611
  (`pm3-clone` did not copy the source card's keys) and 0959 (bit shifts were cut to 32 bits on ARM).

## Unmerged work

| Branch | State |
|---|---|
| `claude/iceman-emulator-tests` | `native/test/android.py`, an emulator driver that never got past installing the app. Its app fix is in. |
| `claude/fix-card-data`, `claude/fix-client-link`, `claude/fix-ci-notices` | Covered by later commits. |
| `claude/diagnostics-improvements` | Ported. |
| `codex/pocket-viewer-privacy` | Keep separate (owner's decision). Its useful parts were ported already. |

## Not possible on a phone

GPU key crackers, the large hitag2 table attack, building custom firmware, JTAG recovery and PC/SC scripts.
