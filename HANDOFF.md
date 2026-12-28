# Handoff (2026-12-28)

Proxmark Pocket with full Iceman client parity. Read this before changing anything.

## Where things are

- `main` and `claude/iceman-full-parity` hold the current, tested app (old screen layout).
- Upstream Iceman is pinned by the `third_party/proxmark3` submodule. After switching branches run
  `git submodule update --init --recursive` and never commit a submodule change by accident.
- App changes to upstream C code are patches in `native/patches/`, applied in file-name order by
  `native/build.py` (Android) and `native/host.py` (desktop test build).

## Build and test

```
python3 native/build.py --abis "" --firmware default   # firmware images
python3 native/host.py                                 # desktop client used by tests
python3 native/test/test_flash.py
python3 native/test/test_client.py
python3 native/test/test_card_data.py                  # Pillow needed for its real-image cases
python3 native/test/test_clone.py                      # the bundled pm3-clone.sh
./gradlew testDebugUnitTest -Ppm3.skipNative
./gradlew assembleDebug                                # full app, needs the Android NDK
```

Last full run on 91fc8a7's code: 273 app, 37 flashing and 6 client tests passed, none skipped.
**Nothing has been tested on a real phone or a real Proxmark3.**

## Before the next release

- Fix the open bugs below that are marked critical or high.
- Use your own signing key: add the repository secrets `PM3_KEYSTORE_BASE64`, `PM3_KEYSTORE_PASSWORD`,
  `PM3_KEY_ALIAS`, `PM3_KEY_PASSWORD`. Without them a release is signed with the public test keystore in
  the repository (v1.4.0 included). Changing keys means users reinstall, unless you use APK key rotation.
  Keep publishing the debug APK for the time being (owner's choice).
  Open question for the owner: make tagged releases fail without the key.
- Run the manual "all firmware" CI workflow and check that it passes.

## Open bugs

Paths are under `app/src/main/java/dev/proxmark/pocket/`. Line numbers are from commit 91fc8a7.
They come from an automated code review and have not all been reproduced. Tick them off as they are fixed.

Critical
- [x] `ToolsScreen.kt:491` asking a `.cmd` script for help (`-h`) runs the script.
- [x] `tools/KeyDictionaryStore.kt:136` "New .dic" with the suggested name erases the collected keys.
- [x] `nfc/PhoneNfcOperations.kt:773` write limit is taken from the dump size, so it can overwrite lock and key pages.
- [x] `tools/TagParser.kt:72` a key dictionary can be taken as the card's key file and written to the card.

High
- [x] `SessionController.kt:1162` flashing with no usable reader crashes the app.
- [x] `SessionController.kt:176` the notification's Stop button does nothing.
- [x] `nfc/PhoneNfcOperations.kt:601` block 0 is written without a checksum check; a partial dump is cloned as zeros.
- [x] `nfc/PhoneNfcOperations.kt:488` a failed phone dump overwrites an earlier complete dump and its keys.
- [x] `nfc/PhoneNfcOperations.kt:585` MIFARE write tries Key B first, so blank cards receive nothing.
- [x] `nfc/PhoneNfcOperations.kt:386` a dump stores zeros for sectors whose keys it recovered.
- [x] `nfc/PhoneNfcOperations.kt:155` NDEF writing never works.
- [x] `tools/TagParser.kt:89` a restore that skipped a read-only sector is reported as a full clone.
- [x] `PocketModel.kt:571,649` save, export and import silently overwrite files, including the original dump.
- [x] `passport/PassportController.kt:104` Cancel does not stop a passport read.
- [x] Hardening: missing length checks in upstream card parsing. Done: passport parsing, hex output and pictures
      (0951), DESFire replies (0952) and NDEF records (0953). Number any further ones 0954-0969.
- [x] `pm3` and `pm3-clone` run from inside the app cannot reach the reader (`PM3_PORT` is never set).
- [x] `pm3-clone` can report success when a Classic clone does not match (Android's `cmp` has no `-n`).

Medium
- [x] `SessionController.kt:187` startup can drop a connection made during unpacking; the screen still says connected.
- [x] `Pm3ForegroundService.kt:93` no `onTimeout()`: a long Wi-Fi or offline session crashes on Android 15.
- [x] `nativebridge/ProcessPm3Engine.kt:163` pressing Enter early answers the outdated-bootloader question.
- [x] `transport/BleLink.kt:507` failed Bluetooth LE writes count as delivered.
- [x] `tools/TagWorkflowEngine.kt:297` 2K and 4K clone and simulate lack the size option and always fail.

`native/test/audit-findings.md` on `claude/iceman-parity-tests` lists smaller client issues.

## Unmerged work

| Branch | State |
|---|---|
| `claude/fix-client-link` | Wi-Fi flash connect timeout (patch 0971) and one small fix (0976). Partly tested. |
| `claude/fix-ci-notices` | License notices, 3D model slicing, Gradle inputs. Untested. CI workflow changes not done. |
| `claude/fix-card-data` | Draft tests only for the parsing hardening. Never run. |
| `claude/iceman-parity-tests` | Desktop-versus-phone comparison tests and findings. Barely tested since merging. |
| `claude/ui-wip/*` | New scan/copy interface, unfinished (see below). |
| `claude/diagnostics-improvements` | Owner's earlier work, not reviewed. |
| `codex/pocket-viewer-privacy` | Keep separate (owner's decision). Its useful parts were ported already. |

## The new interface (unfinished)

`claude/ui-wip/logic` is the merged logic layer. Its last commit is a half-finished merge step that was never
built. `claude/ui-wip/terminal` and `claude/ui-wip/usb` are not merged into it yet. No new screens exist.
When it is finished, keep these from `main`:

- Passport: Back cancels a running photo import; photos are decoded off the main thread.
- History: the selected tab lives in the model; the delete button and dialog only show when there is something to clear.
- Docs: scroll position and back stack survive rotation (`DocsHistory`); headings are marked for screen readers.
- About and Passport colors and version label (`BuildIdentityTest`, `PassportContrastTest`).
- Flashing: refuse when two readers are plugged in; show `wirelessFlashBlock` / `flashRefusal` and the firmware
  manifest's `warning` before flashing; pass the manifest platform id with bundled images.
- Sharing only through `Context.startChooser` (`ShareSheetTest`).

Still open from the release audit, to do on the new screens: a file error offers Bluetooth pairing instead of
the failed action (F08); Back loses your place in History (F09); Settings says five tabs and theme cards do not
expose which is selected (F17).

## Not possible on a phone

GPU key crackers, the large hitag2 table attack, building custom firmware, JTAG recovery and PC/SC scripts.
