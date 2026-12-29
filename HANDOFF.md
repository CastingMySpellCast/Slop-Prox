# Handoff (2026-12-29)

Proxmark Pocket with full Iceman client parity. Read this before changing anything.
**Nothing has been tested on a real phone or a real Proxmark3.** An x86_64 release build was run on
Android 14 and 8.0 emulators, offline and against the simulated reader over TCP. USB, Bluetooth, BLE,
phone NFC, flashing, real tags and the ARM builds need hardware.

## Where things are

- `main` is at `f53d1f2`. The fixes made since, among them several ways a bootloader update could
  leave a reader unable to start, are only on `claude/relaxed-einstein-dvycm1`: merge it before a
  release.
  `claude/iceman-full-parity` is a snapshot from before the new interface, plus four later fixes. It
  lacks the other fixes made since, including ones that stop data loss, so don't ship from it.
- How the interface is put together: [docs/UI.md](docs/UI.md). Pages are listed in `Pages.kt`.
- Upstream Iceman is pinned by the `third_party/proxmark3` submodule. After switching branches run
  `git submodule update --init --recursive` and never commit a submodule change by accident.
- App changes to upstream C code are patches in `native/patches/`, applied in file-name order by
  `native/build.py` (Android) and `native/host.py` (desktop test build). The next free numbers are
  0621 for app changes and 0983 for hardening.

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

There are 1314 app, 45 flashing, 13 client, 86 card data and 22 clone tests. CI runs these suites.
26 of the app tests (`FlashPathTest`) skip unless the firmware has been built, which CI does.
`differential.py`, `online.py` and `upstream.py` in `native/test/` need an Android system image and
are not part of that. `online.py` and `online_cases.py` are a draft that was never reviewed or run.

## A bootloader write that stops partway

The reader then works only while it stays powered: any reset boots the half-written bootloader, and
only JTAG recovers it. While the app has that flagged it refuses everything but a repair (no USB or
typed connect, no reboot, no backup, no other flash), and patch 0982 stops the client from resetting
after a failed bootloader job. All of this was tested only against `native/test/fake_bootloader.py`.
Update a bootloader only when there is a reason to.

## The card to copy

`WorkflowContext.lastHfDump` is the one dump waiting to be written to a blank, and nothing replaces it
unless the user asks for that. A step that would says so on its card, is not highlighted and asks first.
A Proxmark5 scan, which dumps on its own, does not take over the dump of another card. After a write
(`writtenSinceDump`) a dump with the same ID may be the copy, so only a confirmed read of that ID takes
its place. The IDs written from or over are kept in the preferences (`written_card_ids`), so this holds
after a restart once the saved card is loaded again. A part read by phone never replaces a whole one.
Every `script run` counts as a write unless `TagWorkflowEngine` knows the bundled script writes no HF
card (`scriptsThatWriteNoCard` and a few name prefixes): add a new read-only upstream script there. The
user's own scripts, `tools/` scripts and `!` lines that start a client always count.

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

- The release audit (F01-F18), the code reviews of 28 and 29 December and walk-throughs as a
  first-time user are done. What they found is fixed, apart from what is listed here. The full list of
  findings is not in the repository.
- Connecting to a reader that makes its own Wi-Fi network (no internet) is untested on a device.
  With mobile data on, Android may send the client's traffic over mobile data, as the app binds no
  network. A failed TCP, UDP or WebSocket connect only tells the user to turn mobile data off.
- `native/test/audit-findings.md` lists the parity findings still open in its first table. Fuzzing also
  found invalid `bool` values in upstream's `mifarehost.c`, `cmdhficlass.c` and `cmdlft55xx.c` (0965
  fixes some), and a few simulator cases run into its 40 s limit. The rest was not looked into.
- The flow engine (`flow/`) and `cards/CardsModel` are used only by tests.
- `PassportContrastTest.smallStatusTextIsReadableInEveryPalette` failed once in a full run (the
  Security tab showed none of its text) and passes otherwise. If it fails again, its message lists
  what was on screen.
- An MCT file holding only sectors 0-4 is taken for a Mini. A partly read 1K card looks the same.
- `ToolsScreen.kt`, `VaultUi.kt`, `Commands.kt` and the other larger screens still style themselves
  instead of using `ui/`.
- Right-to-left layouts, large fonts and dark mode have had little checking.
- Tested only in simulation: passport files over 32 KB (0979) and `pm3-clone` on partly read cards.
- The shell and Python scripts in `tools/` are bundled, but no page lists them. Run them from the
  terminal, for example `!bash $PM3_SHARE_DIR/tools/pm3-clone.sh`.
- Upstream Iceman was about 60 commits ahead of the pin on 29 December. Moving the pin is its own job:
  every patch and the parity have to be checked again.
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
