# Handoff (2026-12-28)

Proxmark Pocket with full Iceman client parity. Read this before changing anything.
**Nothing has been tested on a real phone or a real Proxmark3.**

## Where things are

- `main` holds the app with the new scan/copy interface, and is the branch to use.
  `claude/iceman-full-parity` is a snapshot from before it, plus four later fixes. It lacks the
  other fixes made since, including ones that stop data loss, so don't ship from it.
- How the interface is put together: [docs/UI.md](docs/UI.md). Pages are listed in `Pages.kt`.
- Upstream Iceman is pinned by the `third_party/proxmark3` submodule. After switching branches run
  `git submodule update --init --recursive` and never commit a submodule change by accident.
- App changes to upstream C code are patches in `native/patches/`, applied in file-name order by
  `native/build.py` (Android) and `native/host.py` (desktop test build). The next free numbers are
  0613 for app changes and 0960 for hardening.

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

Last full run: 705 app, 37 flashing, 8 client, 40 card data and 8 clone tests passed, none skipped.

## Before the next release

- Try it on a real phone with a real Proxmark3, on tags you own: connect over Bluetooth, USB and
  Wi-Fi, scan, copy to a blank, then flash and recover.
- Use your own signing key: add the repository secrets `PM3_KEYSTORE_BASE64`, `PM3_KEYSTORE_PASSWORD`,
  `PM3_KEY_ALIAS`, `PM3_KEY_PASSWORD`. Without them a release is signed with the public test keystore in
  the repository (v1.4.0 included). Changing keys means users reinstall, unless you use APK key rotation.
  Keep publishing the debug APK for the time being (owner's choice).
- Run the manual "all firmware" CI workflow and check that it passes.

## Open questions for the owner

- Should tagged releases fail when the signing key is missing?
- `AGENTS.md` says "No Internet permission". The app has it, and had it before the new interface, for
  network connections to readers. Which should hold?
- Some bundled upstream files have no established redistribution terms (`sim024.bin`, the Amiibo
  `key_retail.bin`), and others limit use (the Artery board package, some scripts). The app's license
  screen lists them; decide whether to keep shipping them.

## Open work

- The release audit (F01-F18) and the first batch of the code review (4 critical, 15 high, 5 medium)
  are fixed. The other 100 or so review findings are only now being checked and fixed. Among them:
  viewing another dump in the Vault makes it the source of the guided clone, a card decoder's "UID"
  line can replace the scanned card and drop the clone steps, and the antenna tune meter can report
  a tag when there is none.
- `native/test/audit-findings.md` on `claude/iceman-parity-tests` still lists test gaps.
- `ToolsScreen.kt`, `VaultUi.kt`, `Commands.kt` and the other larger screens still style themselves
  instead of using `ui/`.
- Some patches fix problems in upstream Iceman that are worth reporting there, among them 0611
  (`pm3-clone` did not copy the source card's keys) and 0959 (bit shifts were cut to 32 bits on ARM).

## Unmerged work

| Branch | State |
|---|---|
| `claude/fix-card-data` | Draft tests only for the parsing hardening. Never run. |
| `claude/iceman-parity-tests` | Desktop-versus-phone comparison tests and findings. Barely tested since merging. |
| `claude/ui-wip/*` | Merged through `claude/ui-wip/logic`. |
| `claude/diagnostics-improvements` | Owner's earlier work, not reviewed. |
| `codex/pocket-viewer-privacy` | Keep separate (owner's decision). Its useful parts were ported already. |

## Not possible on a phone

GPU key crackers, the large hitag2 table attack, building custom firmware, JTAG recovery and PC/SC scripts.
