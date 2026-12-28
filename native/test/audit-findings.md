# Parity audit findings

Each was checked by a second automated pass, not by hand. Paths under $SCRATCH no longer exist.
The findings below are as written at the time; this is where they stand now.

| Finding | Now |
|---|---|
| BIONIC-1 to 7 | Fixed: patches 0954-0959, `-ffp-contract=off` in build.py |
| BIONIC-10, F3, R1, R2, R3, R12, R13, R14, SBX-1 | Fixed: patches 0605, 0957, 0305-0309, 0606, 0610; build.py |
| SBX-2 | Fixed: patch 0977, and pm3pty clears the signal mask |
| BIONIC-8, F2 | Fixed: a Thinfilm card in pm3sim; the MIFARE commands ignore other cards |
| R4, R5, R6 (most), R7, R8, R10, R11 | Fixed in cases.py, differential.py, upstream.py |
| R6 (rest) | Open: `script run ... -h` cases; the waveshare/goodisplay image cases; a zero `hf 15` dump stops at its tag size |
| R9 | Partly: protectimus is run. preferences.json, tmp, gui and share directories are still not compared |
| R15 | Open: no list of expected differences |
| BIONIC-9, SBX-7 | Open: need a newer Android image or a device |

differential.py, online.py and upstream.py need an Android system image from dl.google.com. They
were not run after these changes; the changed cases were checked with the desktop client only.

## BIONIC-1 (bug): hf thinfilm info / hf search lose the decoded NFC URL on Android 8.x (tag bytes used as printf format)

- android_specific: True
- evidence: app/build/pm3/work/src/client/src/cmdhfthinfilm.c:93: `snprintf(s + strlen(s), barcode_len - 3, (const char *)&barcode[2], barcode_len - 4);`. The format is the URL followed by the 0xFE terminator and/or CRC bytes. API 26 bionic rejects a non-UTF-8 byte in a format and writes nothing: probe vsnprintf("abc\xfe%d",7) gives [] and -1 (glibc gives 5 bytes).
End to end, using pm3sim with CMD_HF_THINFILM_READ replaced (scratch wf-bionic/fakedev.py, `THINFILM=4,proxmark.com,16`) and `python3 native/test/phone.py --no-markers --exec libpm3.so -p socket:NAME -c "hf thinfilm info"`:
  Raw data : B70470726F786D61726B2E636F6D9F59
  Decoded NFC URL : https://
The desktop client on the same device prints `https://proxmark.com`.
`hf search` with a 32-byte, 0xFE-terminated tag: Android `https://www.`, desktop `https://www.nfc.today/x1`.
The same read prints the URL on Android 9 (API 28) and libc probes behave correctly on API 35, so this is Android 8.0/8.1 only (8.1 not run; minSdk is 26).
Every 0xFE-terminated URL is lost; other URLs are lost whenever the CRC bytes are not valid UTF-8.
- proposed_fix: `snprintf(s + strlen(s), barcode_len - 3, "%.*s", (int)(barcode_len - 4), (const char *)&barcode[2]);`. It is in $SCRATCH/wf-bionic/bionic-fixes.patch. Rebuilt for arm64 API 26, it printed https://proxmark.com.
- check reasoning: Code: client/src/cmdhfthinfilm.c:93 passes the tag bytes as the snprintf format. AOSP source (GitHub mirror aosp-mirror/platform_bionic): vfprintf.c in android-8.0.0_r1 and 8.1.0_r1 is byte-identical and walks the format with mbrtowc (`if (n < 0) { ret = -1; goto error; }` runs before any PRINT). android-9.0.0_r1 compares bytes.
I ran my own fake device with CRC-valid tags against the shipped arm64 binary on an API 26 root (`hf thinfilm info -p socket:...`):
- B70470726F786D61726B2E636F6D9F59: Android `Decoded NFC URL : https://`, desktop `https://proxmark.com`
- 32-byte 0xFE tag: Android `https://www.`, desktop `https://www.nfc.today/x1` (same in `hf search`)
- 16-byte `a.io` with 0xFE: `https://` vs `https://a.io`
- A tag with ASCII CRC bytes prints correctly on Android 8.
An API 28 root prints both URLs. A probe on API 26 gives ret=-1 buf=[https://], and `%.*s` gives the full URL. An arm64 client rebuilt with that change prints both URLs.
Also seen: a tag containing `%s%s%s%s` segfaults the shipped Android client (signal 11) and the desktop one (exit 139). The fixed build prints it literally.
- check real_impact: On Android 8.0/8.1 (minSdk 26, README promises 8.0+), `hf search` on a Thinfilm (NFC Barcode) tag shows `https://` or `https://www.` with the address missing. `hf thinfilm info` does the same but still shows the raw hex. Android 9 and later are unaffected. It is a niche tag type on a small set of phones, but the result is plainly wrong. Separately, on any version and on the desktop, a tag with `%s` in its bytes can crash the client.
- check fix_recommendation: New native patch on client/src/cmdhfthinfilm.c:93: `snprintf(s + strlen(s), barcode_len - 3, "%.*s", (int)(barcode_len - 4), (const char *)&barcode[2]);`. Verified on an arm64 API 26 build. It also fixes the upstream format-string crash.

## BIONIC-2 (bug): mqtt send of a file over 64 KiB aborts the whole client (second pthread_join of the same thread)

- android_specific: True
- evidence: cmdmqtt.c:249 calls mqtt_exit(PM3_ESOFT, sockfd, &client_daemon) after a publish error without returning, and line 255 calls mqtt_exit again, so the thread is joined twice. glibc returns ESRCH; bionic aborts.
With a minimal local MQTT broker (CONNACK only) and a 100008-byte file: `python3 native/test/phone.py --no-markers --exec libpm3.so -c "mqtt send --addr 127.0.0.1 -p 28883 -f /data/pm3test-bionic/big.json; hw version"` prints:
  [=] error: MQTT_ERROR_SEND_BUFFER_IS_FULL
  [=] pm3_... disconnecting from 127.0.0.1
  invalid pthread_t 0x40000225b4f0 passed to libc
  libc: Fatal signal 6 (SIGABRT)
The desktop client prints the same error and runs the next command. The same abort happens with the client on an Android 15 (API 35) root.
- proposed_fix: Make the join happen once: mqtt_exit takes a non-const pthread_t*, joins only if *client_daemon != 0 and then zeroes it; initialise client_daemon to 0 (which also covers the pthread_create failure path). In bionic-fixes.patch; rebuilt for arm64, there was no abort and it printed the desktop's error lines.
- check reasoning: Code: mqtt_send calls mqtt_exit(PM3_ESOFT, ..., &client_daemon) at cmdmqtt.c:249 without returning, then mqtt_exit again at line 255, so the thread is joined twice.
I ran my own CONNACK-only broker on 127.0.0.1 with a 100012-byte file: `mqtt send --addr 127.0.0.1 -p 28991 -f big.json; hw version`.
- Shipped arm64, API 26: `error: MQTT_ERROR_SEND_BUFFER_IS_FULL`, then `invalid pthread_t 0x40000225b4f0 passed to libc`, `Fatal signal 6 (SIGABRT)`. hw version never runs.
- API 35 root: `invalid pthread_t ... passed to pthread_join`, SIGABRT.
- Desktop: same error line, then runs hw version and exits 0.
A small `--msg` send works. The app manifest has the INTERNET permission, so the path is reachable. An arm64 rebuild that joins only once printed the disconnect line and ran the next command.
- check real_impact: `mqtt send -f` with a file larger than the 64 KiB send buffer (or any other publish error) against a reachable broker kills the client, so the whole terminal session ends. Seen on Android 8.0 and 15 libc. The trigger is uncommon.
- check fix_recommendation: client/src/cmdmqtt.c: have mqtt_exit take `pthread_t *`, join only if `*client_daemon != 0`, then set it to 0. Initialise both `pthread_t client_daemon = 0;` declarations. Output stays as on the desktop. Adding a `return` at line 249 instead would drop the `disconnecting` line.

## BIONIC-3 (bug): armeabi-v7a: numeric EMV/PIV values above 2^32 print wrong numbers

- android_specific: True
- evidence: emv/tlv.c:608 `unsigned long tlv_value_numeric()` is 32-bit on armv7; it is printed by emv_tags.c (all EMV TLV dumps) and cmdpiv.c. cmdpiv.c:338 `unsigned long v` has the same width (5-8 byte values fall back to hex there; read, not run).
With an armv7 client built in scratch from the patched sources (API 26 target, run on the API 24 image) against the desktop client, `emv analyze -v 9F0206005000000000`:
  armv7:   Numeric value 705032704
  desktop: Numeric value 5000000000
Amount 9F02/9F03 holds up to 12 digits. 32-bit ABI only (a 32-bit Linux build would share it).
- proposed_fix: Return uint64_t from tlv_value_numeric, use uint64_t for v, and print with PRIu64/PRIx64. In bionic-fixes.patch; the rebuilt armv7 client prints 5000000000.
- check reasoning: Code: tlv_value_numeric returns unsigned long, which is 32-bit on armv7. I built an armv7 client from a scratch copy of work/src with build.py's client flags (no GD or Python) and ran it in a chroot on the API 24 image: `emv analyze -v 9F0206005000000000` gives armv7 `Numeric value 705032704`, desktop and arm64 `5000000000`. The `unsigned long v` hex fallback in cmdpiv.c I only read. With uint64_t and PRIu64 the armv7 rebuild prints 5000000000, and a date tag still prints 2026.12.28.
The finding's android_specific=true is overstated: this is 32-bit specific, and a 32-bit Linux build shares the code.
- check real_impact: Only 32-bit (armeabi-v7a) phones. A numeric TLV of 2^32 or more, for example an amount above 42,949,672.95 in a two-decimal currency, is silently printed wrong. Ordinary amounts, dates and codes are correct. Rare.
- check fix_recommendation: emv/tlv.c and emv/tlv.h: return uint64_t. In the same patch change every consumer to PRIu64/PRIx64: emv/emv_tags.c:535 and 545, cmdpiv.c:284, 453 and the `v` block at 338-354. A missed specifier would break varargs on armv7.

## BIONIC-4 (bug): armeabi-v7a: integer options of 2^31 or more are silently clamped to 2147483647 instead of rejected

- android_specific: True
- evidence: deps/cliparser/argtable3.c arg_int_scanfn stores strtol() in a `long`; on 32-bit the `val > INT_MAX` check at line 2070 can never fire and ERANGE is ignored. armv7 client against desktop:
- `analyse units --etu 4294967296`: desktop 'integer overflow at option --etu'; armv7 '2147483647 ETU = 20271386624.00 uS'.
- `hw timeout -m 5000000000`: desktop error; armv7 'New communication timeout... 2147483647 ms'.
- `msleep -t 4294967296`: desktop error; armv7 accepted it and was still sleeping after 400 s (INT_MAX ms is 24.8 days).
- `data shiftgraphzero -n 2147483648`: desktop error; armv7 accepted.
- proposed_fix: Use long long with strtoll in strtol0X and arg_int_scanfn. In bionic-fixes.patch; the rebuilt armv7 client reports the desktop's overflow errors for msleep, hw timeout, analyse units and shiftgraphzero.
- check reasoning: argtable3.c arg_int_scanfn keeps strtol() in a long, so the INT_MAX check cannot fire on 32-bit. armv7 build vs desktop:
- `analyse units --etu 4294967296` prints `2147483647 ETU = 20271386624.00 uS`; desktop says `integer overflow at option --etu`.
- `hw timeout -m 5000000000` prints `New communication timeout... 2147483647 ms`.
- `data shiftgraphzero -n 2147483648` is accepted silently.
- `msleep -t 4294967296` was still sleeping when killed at 25 s; desktop rejects it.
arm64 rejects the value like the desktop. With long long and strtoll, the armv7 rebuild prints the desktop's overflow errors, and 2147483647 and 1MB behave as before.
- check real_impact: Only 32-bit phones, and only for typed values of 2^31 or more (typos or nonsense). There is no error and the value becomes 2147483647. For msleep that hangs the session for about 24.8 days unless restarted. Very low.
- check fix_recommendation: client/deps/cliparser/argtable3.c: make strtol0X return long long and use strtoll; in arg_int_scanfn use `long long val` and strtoll.

## F3-t55xx-deviceconfig-uninitialised (bug): lf t55xx deviceconfig (and init_rdv4.lua, which calls it) sends uninitialised memory for any -a..-g option left unset -- pre-existing upstream bug, not Android's

- android_specific: False
- evidence: client/src/cmdlft55xx.c CmdT55xxSetDeviceConfig reads `arg_get_int(ctx, N)` (not `arg_get_int_def(ctx, N, 0)`) for -a/-b/-c/-d/-e/-f/-g; argtable3's arg_intn (client/deps/cliparser/argtable3.c) allocates `ival[]` with plain malloc and never zeroes it when the option is absent, so an unset option's value is whatever was already on the heap. Reproduced with `native/test/online.py --match 'deviceconfig -a 30'`: the CMD_LF_T55XX_SET_CONFIG payload sent to the simulator differs byte-for-byte between the desktop and Android builds in exactly the bytes corresponding to the five options (-b,-c,-d,-e; here -f/-g too) that `-a 30` left unset -- desktop sends `...780078017800300100000000...`, android sends `...7800780178000000000000...` (differs after the 'a' value). Also reached through `script run init_rdv4` (init_rdv4.lua calls `lf t55xx deviceconfig --r0 -a 29 -b 17 -c 15 -d 47 -e 15 -p`, leaving -f/-g unset) with the same shape of difference. Same source on both builds (not in native/patches/*), only each build's own heap garbage differs, so this is not caused by the Android port; it would show the same kind of (different) garbage on a second, unrelated desktop build too.
- proposed_fix: In client/src/cmdlft55xx.c CmdT55xxSetDeviceConfig, change `arg_get_int(ctx, N)` to `arg_get_int_def(ctx, N, 0)` for the -a through -g reads, matching every other optional numeric CLI argument in the codebase.
- check reasoning: Code: cliparser.h:25 `arg_get_int` returns ival[0] without checking count. argtable3 arg_intn uses malloc, and its reset clears only count. cmdlft55xx.c:6834-6840 uses that macro for all seven options and is unpatched. Firmware armsrc/lfops.c:292-336 applies every non-zero value to the selected mode, forces write_2/write_3 to 0 outside 1-of-4 (r3), and writes to flash with -p.

Run on both Android and desktop: `lf t55xx deviceconfig -a 29 -b 17 -c 18 -d 40` then `lf t55xx deviceconfig -p`. The second packet was identical on both: write_1=320 (40 FC), read_gap=144 (18 FC), write_2=136, write_3=232, persist=1. read_gap was never given; it is the leftover -c value, and the firmware would save it. After other commands, an Android session also sent start_gap=1280 and write_gap=832 with `-p`. The command's own help example `-a 55 -b 14 -c 21 -d 30` leaves -e unset.

Corrections to the finding:
- init_rdv4 is harmless. Its stray values are only in write_2/write_3 of r1/r2, which the firmware discards, and r3 sets all seven.
- The Android bytes quoted for `-a 30` look like init_rdv4's r0 payload. In a fresh session Android's `-a 30` was clean; in a longer one it carried write_gap=832.

Scudo (Android 11+) was not tested; my Android runs use API 26 bionic. By a web-search summary of [AOSP zero-initialized memory](https://source.android.com/docs/security/test/memory-safety/zero-initialized-memory), apps do not get heap zero-init by default. I could not fetch that page: source.android.com would need to be allowed in the session's network settings.
- check real_impact: The same as on desktop. A user who sets only some gaps, or runs `-p` alone to save, can apply and persist timings they never chose. T55xx reads and writes then use wrong gaps until `lf t55xx deviceconfig -z -p`. It is an upstream bug, not from the Android port. How often it happens on a particular phone's allocator is unverified.
- check fix_recommendation: Add a patch, for example native/patches/0606-t55xx-deviceconfig-unset-options.patch, changing client/src/cmdlft55xx.c:6834-6840 to `arg_get_int_def(ctx, N, 0)` for N=1..7; the firmware treats 0 as 'keep current'. Then remove the deviceconfig/init_rdv4 KNOWN entry in online_cases.py and send the fix upstream. A draft is at $SCRATCH/wf-check-online/f3/fix.patch. It passes `patch --dry-run` and NDK clang -fsyntax-only, but has not been built or run.

## R1 (bug): pm3-clone.sh cannot reach the reader from the app; patch 0307 turns the failure into a silent endless loop (commit 6679e9d says it runs on a phone)

- android_specific: True
- evidence: 1) `grep -rn PM3_PORT app native/src native/patches app/build/pm3/work/src/client/src`: the only hits are native/src/pm3pty.c:122,150, which READ it. Nothing sets it.
2) With `python3 native/test/fake_pm3.py --socket NAME --hf mfc1k` running: `python3 native/test/phone.py --exec libpm3.so -p socket:NAME -c 'hf 14a info; !pm3 -c "hf 14a info"'`. The parent prints `[usb|script] pm3 --> hf 14a info ... UID: 1A 2B 3C 4D`; the child prints `[=] OFFLINE mode.`
3) `phone.py --no-markers --exec bash -x /data/data/dev.proxmark.pocket/files/share/tools/pm3-clone.sh` (75 s limit, no reader): check_pm3 passes because offline `pm3 -c "hw version; quit"` exits 0; it prints `[*] Place the source card/tag`, then polls `pm3 -c "hf 14a info; quit"` 57 times until killed (exit 124). By reading the script, without 0307 it would have stopped at the /dev/ttyACM check.
4) By reading transport/HardwareLink.kt: the app bridge serves 'one client at a time' and the running client holds it, so setting PM3_PORT alone would not be enough.
Same root cause, by reading only: pm3_tears_for_fears.py, pm3_gen_dictionary.py, pm3_online_check.py and pm3_mf7b_wipe.py spawn pm3 too.
Also: WORKDIR is now $TMPDIR/pm3, which is the app's cacheDir, and the script moves the source dump and keys there (purgeable, not visible to the user).
- proposed_fix: In pm3-clone's check_pm3, also fail when the `hw version` output says offline: `if printf '%s' "$output" | grep -q 'OFFLINE mode'; then echo '[!] Proxmark3 not detected or not connected'; exit 1; fi`. Real support needs the app to drop its own connection and hand the child PM3_PORT=socket:<bridge>. Until then, correct the claim. Put WORKDIR under PM3_USER_DIR when it is set.
- check reasoning: Run on the API 26 arm64 phone root (my own root and shared dir).
- `grep -rn PM3_PORT`: the only reader is native/src/pm3pty.c:150 and nothing in the app or patches sets it. configure_environment.sh uses an unrelated local of the same name. The newer app branch does not set it either.
- `--exec libpm3.so -p socket:NAME -c 'hf 14a info; !pm3 -c "hf 14a info"'`: the parent prints `UID: 1A 2B 3C 4D`, the child prints `[=] OFFLINE mode.` and `This command is not available in this mode`.
- `timeout -s INT 75 ... --no-markers --exec bash -x .../pm3-clone.sh`: exit 124. check_pm3 passed on an offline `hw version`, then `Place the source card/tag` and about 58 polls of `pm3 -c 'hf 14a info; quit'`.
- A child with `-p` on the same socket while the parent holds it gets `ERROR: cannot communicate with the Proxmark3`. With `PM3_PORT` set and the port free, the child reads the card.
- One part is wrong. pm3_gen_dictionary.py runs `pm3 -o`, offline by design. I ran it in the phone root and it wrote both keys to out.dic.
- By reading only: pm3_tears_for_fears.py (`pm3 -i -f`) and pm3_online_check.py are affected. pm3_mf7b_wipe.py runs `./pm3`, which is a different cause.
- No UI leads to the script. `script list` covers lua, py and cmd only, and nothing in the app calls runTool.
- check real_impact: Only someone who types `!bash "$PM3_SHARE_DIR/tools/pm3-clone.sh"` in the terminal is affected. It prints `Place the source card/tag` and then nothing, forever, even with a card on a connected reader. Pressing cancel twice kills the client. Nothing is written to any card.
- check fix_recommendation: Patch check_pm3 in tools/pm3-clone.sh (patch 0307 or a new one): `if printf '%s' "$output" | grep -q 'OFFLINE mode'; then echo '[!] pm3-clone cannot reach the Proxmark3 from inside the app'; exit 1; fi`, and correct the 0307 comment and the 'runs on a phone' claim. For real support, add an app action shaped like ProcessPm3Engine.flash: close the client's port, then run bash on the script with PM3_PORT=socket:<bridge>. Optional: put WORKDIR under PM3_USER_DIR when set.

## R12 (bug): bash's fallback download URL can never pass its checksum

- android_specific: False
- evidence: The pin is `bash-5.2.21.tar.xz` with sha256 ec21ab4e..., which matches https://archive.ubuntu.com/.../bash_5.2.21.orig.tar.xz (downloaded and hashed). The second URL, https://ftp.gnu.org/gnu/bash/bash-5.2.21.tar.gz, is a gzip archive, so its bytes cannot equal the xz file. I could not fetch it: the session proxy returned 403 for ftp.gnu.org. So the build has no working mirror for bash. The awk URL works and matches 2d479817....
- proposed_fix: Drop the second URL, or replace it with another host serving the same .orig.tar.xz and confirm the hash.
- check reasoning: I downloaded the first URL: HTTP 200, sha256 ec21ab4e... matches the pin, and the cached file is xz. The second URL is a .tar.gz, and fetch() compares the sha256 of the downloaded bytes, so it can never match. I did not fetch ftp.gnu.org.
- check real_impact: Nothing on a phone. A build from an empty cache fails if archive.ubuntu.com is unavailable.
- check fix_recommendation: In PINS['bash'] of native/build.py drop the ftp.gnu.org URL, or replace it with another mirror of the same .orig.tar.xz after checking the hash.

## R14 (bug): On this branch NoticesTest fails: bash and awk are pinned but have no licence notice (already fixed on the app branch, not merged here)

- android_specific: False
- evidence: I replicated NoticesTest.everyDownloadOfBuildPyHasANoticeForThatVersion in Python: `pins without a matching notice: {'bash': ('ec21ab4e...', None), 'awk': ('2d479817...', None)}`. Gradle itself was not run. `gh api .../commits/claude/iceman-full-parity` shows ce21ed8, 'Add license notices for bash and awk, and bison to CI', which adds both to notices/collect.py and components.json. This checkout's origin ref is still c0fee82.
- proposed_fix: Merge ce21ed8 (or later) into this branch; no new change is needed.
- check reasoning: - Importing build.py and comparing its pins with notices/components.json at HEAD: `bash` and `awk` have no notice.
- The same check on origin/claude/iceman-full-parity's files: nothing missing. ce21ed8 is in that branch and not in HEAD.
- Gradle was not run.
- check real_impact: An APK built from this branch would ship bash and awk without their license notices on the About screen. Builds from the app branch are fine.
- check fix_recommendation: Merge origin/claude/iceman-full-parity into this branch; no new change needed.

## R2 (bug): pm3-clone's final verification reports success for a mismatching Classic clone: Android's cmp has no -n

- android_specific: True
- evidence: In the API 26 phone root (`toybox 0.7.3`), `cmp -s -n 4 c1 c2` prints `cmp: Unknown option n`. I ran the script's own verification block (sed from `  CMP_LIMIT=()` up to the following `echo`) with TAG_FAMILY=mf and two 1024-byte dumps differing at offsets 100 and 500.
Phone: `cmp: Unknown option n / [!] Verification mismatch / cmp: Unknown option n / [*] Differences are only in block 0 and ALLOW_BLOCK0_WRITE is not set; treating as OK / [+] Clone completed`, exit 0.
Desktop: lists `offset 100 (block 6)` and `offset 500 (block 31)`, exit 1.
The cause is that `cmp -l ... || true` leaves an empty diff and awk on an empty file exits 0. In upstream toybox sources, among tags 0.7.3, 0.8.0, 0.8.3, 0.8.4, 0.8.6 and 0.8.9, only 0.8.9 has -n. Latent behind R1: reachable once a child client can reach the reader (for example, PM3_PORT passed by hand after `hw disconnect`).
- proposed_fix: Patch pm3-clone: truncate both files with dd (`dd if="$DUMPFILE" of="$WORKDIR/a.cmp" bs=1024 count=1`, same for the destination) and run cmp without -n. `head -c` also fails on API 26 (`head: not integer: c`). Exit 1 when cmp's status is above 1, and never treat an empty diff as 'only block 0'. On API 26, dd plus `cmp -l` gave `101 0 252 / 501 0 125`, the same format as GNU.
- check reasoning: Confirmed for Android 8.0 to 12L only.
- API 26: `cmp -s -n 4 c1 c2` gives `cmp: Unknown option n`, status 1.
- The script's verification block with differences at offsets 100 and 500: phone prints `Differences are only in block 0 ... Clone completed`, exit 0. Host lists blocks 6 and 31, exit 1.
- End to end in the phone root, with PM3_PORT and a card-swapping simulator whose destination drops writes to block 4: autopwn, restore and verify all ran, then `[+] Clone completed for UID C0C1C2C3DEED`. `cmp -l` of the two dumps shows 16 differing bytes, all in block 4.
- Version boundary, from toybox in Google's arm64 system images: API 30, 31 and 32 have `<1>2ls(silent)(quiet)[!ls]` (no -n). API 33 has `...n#<1...`. Running the API 33 toybox under qemu, `cmp -s -n 4` returns 0 and `cmp -l -n 1024` lists both differences. So Android 13 and later behave correctly.
- `head -c` fails on API 26 as reported.
- Flaw in the proposed guard: toybox 0.7.3 returns 1, not 2, for option errors and missing files, so 'exit if status above 1' would not catch this.
- check real_impact: Latent. It needs Android 12L or older and a script that can reach a reader, which today means `hw disconnect` plus PM3_PORT by hand (see R1). Then a failed MIFARE Classic clone is reported as successful.
- check fix_recommendation: Patch tools/pm3-clone.sh. For Classic, copy both dumps to 1024 bytes with `dd if=... of=$WORKDIR/x.cmp bs=1024 count=1 2>/dev/null` and run cmp on the copies without -n. In both the mf and mfu branches, treat differences as harmless only if verify-diff.raw is non-empty (`[ -s ... ] && awk ...`). I tested this on API 26: identical passes, 1152 against 1024 bytes passes, a data mismatch exits 1, a block-0-only difference passes. Fix this before or with R1.

## R3 (bug): pm3-clone uses gawk's 3-argument match(); the bundled onetrueawk rejects it and the script aborts

- android_specific: True
- evidence: I extracted ensure_mfu_read_ok from pm3-clone.sh, with `set -e -o pipefail`, and a log containing `read failed on page 2`. Under phone.py: `awk: syntax error at source line 3 ... >>> /page[^0-9]*([0-9]+)/, <<<`, exit 2. The host's mawk fails the same way, so this is an upstream bug for any non-gawk awk; a gawk desktop works. Latent behind R1; only the Ultralight/NTAG partial-read path.
- proposed_fix: `if (match($0, /page[^0-9]*[0-9]+/)) { s = substr($0, RSTART, RLENGTH); sub(/^[^0-9]*/, "", s); print s }`. I ran this with the bundled awk in the phone and with mawk; both printed the page numbers.
- check reasoning: - I ran the extracted ensure_mfu_read_ok with `set -e -o pipefail` under the bundled awk on API 26: `awk: syntax error at source line 3 ... >>> /page[^0-9]*([0-9]+)/, <<<`, exit 2. This happens both for `read failed on page 2` and for `Authentication Failed UL-EV1/NTAG`. Host mawk fails the same way.
- The proposed replacement printed 2, 17 and 0 on my test lines under both the bundled awk and mawk.
- By grep, no client or firmware message pairs `page N` with 'read failed' or 'authentication failed'. `hf mfu dump` prints `Failed dumping card` (handled before the awk) or `Authentication Failed UL-...` with no page number. So even gawk would only reach the 'Provide MFU_KEY' abort.
- check real_impact: Practically none. It is behind R1, and the only realistic trigger also aborts on a gawk desktop. Android would show an awk syntax error instead of the hint.
- check fix_recommendation: Low priority. In a pm3-clone patch use `if (match($0, /page[^0-9]*[0-9]+/)) { s = substr($0, RSTART, RLENGTH); sub(/^[^0-9]*/, "", s); print s }`. It is an upstream portability bug worth sending upstream.

## SBX-1 (bug): `pm3` started inside the app never reaches the reader: PM3_PORT is read by pm3pty but set nowhere

- android_specific: True
- evidence: Grep of app/, native/ and the patched client sources: PM3_PORT appears only in native/src/pm3pty.c:122,150. Pm3Runtime.environment() (Pm3Runtime.kt:184-200), the ProcessPm3Engine extras and the client never set it.

With `fake_pm3.py --socket pm3-sbx-port --hf mfc1k`, `phone.py -c 'hw connect -p socket:pm3-sbx-port' -c '!env | grep -c PM3_PORT' -c 'hw disconnect; !pm3 -c "hf 14a info"'` printed `0`, then `[=] OFFLINE mode` and `[!] This command is not available in this mode`. The same run with `!PM3_PORT=socket:pm3-sbx-port pm3 -c ...` printed `UID: 1A 2B 3C 4D ... MIFARE Classic 1K`.

pm3-clone.sh after `hw disconnect` (card mfu-ev1) printed `[*] Place the source card/tag` and looped on get_uid with an offline client until I killed it. With PM3_PORT set it printed `[*] UID detected: 04A1B2C3D4E5F6...` and started the dump. Patch 0307's comment (the app 'reaches the Proxmark3 itself (it sets PM3_CLIENT)') is wrong: PM3_CLIENT only picks the binary.

By code reading, pm3_tears_for_fears.py:89 (`Popen(['pm3','-i','-f'])`) is affected the same way.

The desktop `pm3` wrapper auto-detects the port (read from the script, not run with hardware). While the parent is still connected, desktop also fails because the port is locked, so the gap is after the client releases it. The app closes the bridge only after the whole `;` chain (SessionController.kt:1080), so chained `hw disconnect; !...` can work once fixed.
- proposed_fix: In the patched client, after a successful `hw connect` or `-p`, call setenv("PM3_PORT", port, 1) on Android. Make AbstractSocketBridge refuse (accept and close) a second connection while one is open; otherwise a child started while connected would hang in the backlog instead of failing as 'port claimed'. Keep the bridge open after a terminal `hw disconnect`, or document that the two commands must be chained. Add a simulator test: `hw disconnect; !pm3 -c "hf 14a info"` shows a UID.
- check reasoning: I could not refute it.

Source: grep for PM3_PORT in app/src, native/ and the patched client finds only native/src/pm3pty.c:122,150 (configure_environment.sh has an unrelated variable of the same name). `strings libpm3.so | grep -c PM3_PORT` gives 0. Pm3Runtime.environment() does not set it. PM3_CLIENT only selects the binary, so the comment in patch 0307 is wrong.

Repro with `fake_pm3.py --socket pm3-chk1 --hf mfc1k`, then `phone.py -c 'hw connect -p socket:pm3-chk1' -c '!env | grep -c PM3_PORT' -c 'hw disconnect; !pm3 -c "hf 14a info"'`:
- the grep printed `0`
- the child printed `[=] OFFLINE mode` and `[!] This command is not available in this mode`
- with `!PM3_PORT=socket:pm3-chk1 pm3 -c ...` it printed `UID: 1A 2B 3C 4D` and `MIFARE Classic 1K`

pm3-clone.sh (card mfu-ev1) after `hw disconnect` printed `[*] Place the source card/tag` and nothing more until killed. With PM3_PORT exported it printed `[*] UID detected: 04A1B2C3D4E5F6...` and started the dump.

A child given `-p` while the parent is still connected (the simulator serves one client at a time, like the app bridge) hung a few seconds, then printed `cannot communicate with the Proxmark3`.

The app splits the chain and calls syncClientConnection only after the loop (SessionController.kt:1080), so the bridge is still open for the second part of a chain. A lone `hw disconnect` closes it.
- check real_impact: Low, power users only. `!pm3 -c ...` without -p, `!bash $PM3_SHARE_DIR/tools/pm3-clone.sh` or pm3_tears_for_fears.py run from the terminal get an offline client. pm3-clone.sh sits at 'Place the source card/tag' forever until stopped. While the app is connected, desktop also fails (port locked), so the gap matters once the port is released. GUI flows, built-in commands and `script run` (theremin, des_talk and dc34 use `import pm3` there) are not affected.
- check fix_recommendation: 1. Client patch: in OpenProxmark (client/src/comms.c, after the port name is copied into g_conn.serial_port_name), under __ANDROID__ call setenv("PM3_PORT", g_conn.serial_port_name, 1). The app cannot do this itself because the client is long-running and the socket name changes per link.
2. app/.../transport/HardwareLink.kt: AbstractSocketBridge should accept and immediately close a second client while one is active, so a child fails fast and its stale bytes never reach the reader.
3. Either keep the bridge after a terminal `hw disconnect`, or document that the two commands must be chained with ';'.
4. Add a simulator test: `hw disconnect; !pm3 -c "hf 14a info"` shows a UID.

## SBX-2 (bug): The Android client's ignored SIGPIPE is inherited by every `!`, os.execute and io.popen child

- android_specific: True
- evidence: Patch 0005 adds `signal(SIGPIPE, SIG_IGN)` under __ANDROID__ (patched proxmark3.c:1393), and ignored signals survive exec.

`!grep SigIgn /proc/self/status` gave 0000000000001000 on Android (also from Lua os.execute and io.popen) and 0000000000000000 in the desktop reference client. The same grep run directly, or under libpm3pty.so alone, gave 0, so the client is the source.

`phone.py --no-markers -c "!awk 'BEGIN{while(++i<100000) print i}' | head -n 1"` printed `1`, then `awk: write error on /dev/stdout` / `source line number 1`. Desktop printed only `1`.

A bash script with `for i in $(seq 1 3000); do echo "UID $i"; done | grep -q "UID 1$"` printed thousands of `echo: write error: Broken pipe` with status 1. Desktop was silent with status 141. On the Android 16 userland, `seq|head` and `cat|head` also returned 1 instead of 141.
- proposed_fix: Replace SIG_IGN with an empty handler. Caught signals reset to default on exec, and write() still returns EPIPE. A probe in the phone confirmed it: with the handler the child had SigIgn 0 and `awk|head` was silent.

Also reset the mask in pm3pty child_main with sigprocmask(SIG_SETMASK, &empty, NULL). From sources only, not reproduced on a device: ART's Runtime::BlockSignals blocks SIGPIPE, SIGQUIT and SIGUSR1, libcore's childProcess does not reset the mask, and pm3pty resets only dispositions.
- check reasoning: `!grep SigIgn /proc/self/status` gives 0000000000001000 in the phone and 0000000000000000 in the desktop reference. /system/bin/sh alone and under libpm3pty alone give 0, so the client is the source (patch 0005).

`!awk 'BEGIN{while(++i<100000) print i}' | head -n 1`: Android prints `1`, then `awk: write error on /dev/stdout`. Desktop prints only `1`.

A bash `for ... echo` loop into `grep -q`: Android gave 2978 `echo: write error: Broken pipe` lines and PIPESTATUS `1 0`. Desktop gave 0 lines and `141 0`.

Worse than reported: `bash -c 'while true; do echo x; done | head -n 1'` was still running after 4 s with 119118 error lines, and its subshell survived killing the outer bash. Desktop ended at once.

Probe compiled with the NDK and run in the phone: with a no-op SIGPIPE handler the parent's own write still returned EPIPE, the child had SigIgn 0, `awk|head` was silent and bash got status 141. With SIG_IGN the errors appeared.

Signal mask: ART Runtime::BlockSignals blocks PIPE, QUIT and USR1, and libcore childProcess never calls sigprocmask (LineageOS mirrors for Android 8.1, 11 and 14). Starting pm3pty with that mask in the phone, a directly exec'd probe showed all three still blocked. mksh j_init clears the mask, so `!`, os.execute and io.popen children are hit by SIG_IGN only. Non-shell children (e.g. Python subprocess) also keep the ART mask. No device run.
- check real_impact: On a real phone, shell pipelines typed with `!`, or run by user scripts through os.execute or io.popen, print 'Broken pipe' or 'write error' noise and return 1 where desktop is silent. Loops such as `while true; do ...; done | head` never end and use CPU until Stop. I found no shipped script that triggers it visibly. Toybox tools on the Android 8 image reset SIGPIPE themselves (seq gave 141), so there it shows with the bundled bash and awk.
- check fix_recommendation: - native/patches/0005 (client/src/proxmark3.c main): replace signal(SIGPIPE, SIG_IGN) with sigaction() installing an empty handler. write() still returns EPIPE and exec resets the signal to default.
- native/src/pm3pty.c child_main, before execv: sigset_t none; sigemptyset(&none); sigprocmask(SIG_SETMASK, &none, NULL). This covers children spawned without a shell.
- Test: `!grep SigIgn /proc/self/status` shows 0 and `!awk ... | head -n 1` prints only 1, also when pm3pty is started with SIGPIPE blocked.

## BIONIC-5 (risk): Lua bin.pack of negative numbers yields zeros on ARM (and positive overflow saturates)

- android_specific: True
- evidence: pm3_binlib.c:233 `T a=(T)n;` converts a double straight to an unsigned type: out-of-range conversion is undefined and ARM saturates. A script packing -1 through `script run` gave:
  desktop: c,C=FF  s,S=FFFF  I=FFFFFFFF  L=FFFFFFFFFFFFFFFF
  arm64:   I=00000000  L=0000000000000000 (the others match)
  armv7:   C=00  S=0000  I=00000000  L=0000000000000000
Also, I of 5e9: desktop 00F2052A, ARM FFFFFFFF. Bundled scripts only use bin.pack('H'), so this affects user scripts.
- proposed_fix: For the integer op codes use `T a = (n < 0) ? (T)(int64_t)n : (T)n;` and leave float and double packing as is. In bionic-fixes.patch; negative values then match the desktop on arm64 and armv7 (absurd positive overflows still differ).
- check reasoning: My Lua probe through `script run`:
- -1: desktop I=FFFFFFFF, L=FFFFFFFFFFFFFFFF. arm64 I=00000000, L=0. armv7 also gives C=00, S=0000.
- 5e9: I is 00F2052A on desktop and FFFFFFFF on ARM; c/C/s/S/i differ too.
A grep of luascripts and lualibs shows only bin.pack('H') in bundled code. With `T a = (n < 0 && (T)0.5 == 0) ? (T)(int64_t)n : (T)n;` both rebuilt ARM clients match the desktop for negative values. Absurd positive overflows still differ.
- check real_impact: Only user-written Lua scripts that pack a negative or oversized number into an unsigned (on armv7 also byte or short) format get zeros or saturated bytes. Bundled scripts are unaffected. This is undefined conversion in C, so an ARM desktop client would likely do the same (not run). Negligible.
- check fix_recommendation: client/src/pm3_binlib.c PACKNUMBER: `T a = (n < 0 && (T)0.5 == 0) ? (T)(int64_t)n : (T)n;`. float and double are unaffected.

## BIONIC-6 (risk): armeabi-v7a: Lua bit.rshift truncates its operand to 32 bits

- android_specific: True
- evidence: pm3_bitlib.c:34 `typedef size_t lua_UInteger;` is used by LOGICAL_SHIFT. Script output, desktop (arm64 matches) against armv7:
  rshift(0x04A1B2C3D4E5F6, 8):  4a1b2c3d4e5 vs c3d4e5
  rshift(0x04A1B2C3D4E5F6, 32): 4a1b2 vs 0
  rshift(-1, 4):               1ffffffffffff vs fffffff
  rshift(bit.bnot(0), 40):     1fff vs 0
The one bundled use (lualibs/trace_parse.lua:56) is unaffected.
- proposed_fix: `typedef lua_Unsigned lua_UInteger;` with LUA_UINTEGER_MAX = LUA_MAXUNSIGNED. In bionic-fixes.patch; the rebuilt armv7 client matches the desktop on all these values.
- check reasoning: pm3_bitlib.c typedefs lua_UInteger as size_t. armv7 vs desktop (arm64 matches desktop):
- rshift(0x04A1B2C3D4E5F6,8): c3d4e5 vs 4a1b2c3d4e5
- rshift(same,32): 0 vs 4a1b2
- rshift(-1,4): fffffff vs 1ffffffffffff
- rshift(bnot(0),40): 0 vs 1fff
The only bundled rshift through this library is trace_parse.lua:56 (a 16-bit value). Other scripts use the bit32 shim in lua_bitlib.c. With lua_Unsigned the armv7 rebuild matches the desktop.
- check real_impact: Only user scripts on 32-bit phones that right-shift values wider than 32 bits, or negative ones. Same on any 32-bit desktop build. Negligible.
- check fix_recommendation: client/src/pm3_bitlib.c: `typedef lua_Unsigned lua_UInteger;` and `#define LUA_UINTEGER_MAX LUA_MAXUNSIGNED`.

## BIONIC-7 (risk): arm64: clang fuses multiply-add, so float results differ from the x86_64 desktop

- android_specific: True
- evidence: native/build.py passes no -ffp-contract, and clang fuses a*b+c by default on arm64. Over 115 LF traces run through data autodemod/detectclock/modulation/fitscore/spectrum/autocorr and lf search, one line differed: `data load -f lf_sniff_t55xx_resetread_r3.pm3; data autodemod` prints 'resliced ... ( eye 1.626 )' on desktop and 'eye 1.631' on arm64.
The armv7 build (no FMA) prints 1.626, and an arm64 client rebuilt with -ffp-contract=off also prints 1.626.
The demodulated bits were identical here; near a threshold, decisions could differ (not observed).
- proposed_fix: Add -ffp-contract=off to the client's CMAKE_C_FLAGS and CMAKE_CXX_FLAGS and to the helper tool flags in native/build.py, and change the client and tools step keys so they rebuild.
- check reasoning: `data load -f lf_sniff_t55xx_resetread_r3.pm3; data autodemod`: shipped arm64 prints `eye 1.631`, desktop `eye 1.626`, and it was the only differing line in that command's output. armv7 prints 1.626. An arm64 client I rebuilt with -ffp-contract=off prints 1.626. The shipped libpm3.so has 276 fmadd/fmsub instructions, the rebuilt one 22. I did not re-run the 115-trace sweep.
- check real_impact: The last digit of one diagnostic number. The demodulated bit count and error count are the same. A changed decision near a threshold is a hypothesis nobody has observed. Upstream sets no contraction flag, so ARM64 desktop builds likely do the same (not run).
- check fix_recommendation: Optional. Add -ffp-contract=off to the client's CMAKE_C_FLAGS and CMAKE_CXX_FLAGS (native/build.py about lines 635-636) and to the tool flags (about line 671), and change the "signed-char" key strings so those steps rebuild.

## R13 (risk): The shell (bash/awk) build step is not rebuilt when its flags, configure answers or compiler change

- android_specific: False
- evidence: `build.digest(['arm64-v8a-shell', [PINS['bash'][1], PINS['awk'][1], 'getcwd']])` equals app/build/pm3/work/stamps/arm64-v8a-shell. The configure options, the bash_cv_* values, CFLAGS, the awk file list, HOSTCC and the NDK are not inputs; the literal 'getcwd' was added by hand to force one rebuild. An edited flag leaves the old binaries in a local build (CI builds these fresh).
- proposed_fix: Put the env dict, configure arguments, file list and NDK_VERSION into the step inputs.
- check reasoning: I recomputed digest(['arm64-v8a-shell', [bash sha, awk sha, 'getcwd']]) = 62e58bbf..., identical to the stamp. step() skips when stamp and outputs exist. CI caches only downloads, the cargo target and firmware, so CI builds this fresh. Other steps (lz4, bzip2, images, ffi) likewise key on pins alone.
- check real_impact: None for users of CI builds; a developer's local build can keep stale binaries.
- check fix_recommendation: In shell_programs() add the env dict, configure arguments, awk file list and NDK_VERSION to the step inputs; the same applies to the other pin-only steps.

## R15 (risk): A full differential run has differences caused by the harness that must be triaged by hand

- android_specific: False
- evidence: On both sides, `fm11rf08s_full.py -h` and `mfulc_counterfeit_recovery.py -h` differ because the desktop side cannot find the helper tools (`FileNotFoundError: Cannot find staticnested_1nt`); the docstring does not say they must be on PATH. ice.py prints sys.path. theremin.py -h aborts the whole client in the phone root: `Binder driver could not be opened` then `Fatal signal 6` (there is no /dev/binder; I cannot tell how a real phone behaves). external_sam_read.py, pm3_reblay-reading.py and `data plot` differ by design. There is no expected-differences list.
- proposed_fix: Put the built desktop tools on PATH for the desktop side and document it. Keep an explicit list of expected differences with exact expected text, so that any other difference fails the run.
- check reasoning: - Cases 256, 468, 471, 476, 495, 517, 538 and 539 all differ.
- With stand-in executables named after the tools on the desktop PATH, 468, 476 and 517 become identical.
- `theremin.py -h` on Android exits 1 with `Binder driver could not be opened ... Fatal signal 6`. The script ignores -h and opens audio through the app's pyaudio shim (libaaudio), and the chroot has no binder. Behaviour on a real phone is unproven.
- The list is incomplete. The 9 dd view cases differ on every run. The x86_64 report (diff-x86.txt, 37 differences) also shows timing lines, `hw version`, `analyse foo`, share paths in tool output, and `nul:` files from three Lua scripts.
- check real_impact: The harness noise itself affects no one, but it makes a real difference easy to miss. Whether theremin.py crashes the client on a real phone needs a device (unproven).
- check fix_recommendation: Put the desktop tools on PATH for the desktop side and document it, silence dd, keep an explicit expected-differences list so anything else fails the run, and try `script run theremin.py` on a device.

## BIONIC-10 (wrong-claim): Patch 0605's premise is wrong: bionic isprint() is false for bytes 0x80-0xFF

- android_specific: True
- evidence: native/patches/0605 says 'bionic's isprint() takes bytes over 0x7f'. A probe calling both the header isprint and libc.so's (via dlsym), after setlocale(LC_ALL, ""), returned true for none of 128..255 or -128..-2 on API 24 (armv7), 26, 28 and 35.
With -fsigned-char, ascii_to_buffer's `c < 32` also already covered high bytes, so the patch changes nothing a user sees on Android (read, not run against an unpatched build).
- proposed_fix: Correct the patch description and code comment, or drop the patch.
- check reasoning: My probe (header isprint and libc.so's via dlsym, after setlocale(LC_ALL,"")) on API 24 armv7, 26, 28, 35 and glibc: true for 0 of bytes 128-255 and 0 of -128..-2. With -fsigned-char, the pre-patch and patched expressions of util.c give different output for 0 of 256 byte values on each. git log shows -fsigned-char arrived (85704ba) before patch 0605 (b6c40fa).
- check real_impact: None. The patch is a harmless no-op on Android; only its description and code comment are wrong.
- check fix_recommendation: Reword the header and code comment in native/patches/0605-ascii-columns-print-only-ascii.patch (the real cause of high bytes printing was unsigned char), or drop the patch.

## R9 (wrong-claim): Coverage claims are overstated: not every offline command or written file is compared

- android_specific: False
- evidence: Against assets/pm3/commands.json (280 offline commands):
- `hf protectimus list` is run by no case.
- 7 are run only with -h: hf iclass legbrute, hf mf hardnested, hf saflok modify, hf st25ta ndefread, hf vas decrypt, hw connect, ws.
- 4 of the 5 cmdscripts never run.
Commit 9e6131b and the docstring say every file either client writes is compared, 'wherever they land'. The code walks only the case directory and $HOME. It skips preferences.json (what every `prefs set` case writes), logs/ and history.txt. It never looks at the Android side's TMPDIR (files/tmp), PM3_GUI_DIR or share directory. I compared preferences.json by hand for the 12 `prefs set` cases: all equal.
- proposed_fix: Correct the wording. Compare preferences.json with paths normalised. Also snapshot files/tmp, the gui directory and share for new files. Add a protectimus case (loading a trace first) and a hardnested test-mode case (`hf mf hardnested -t --tk ...`, slow under qemu).
- check reasoning: - commands.json has 280 offline commands. No case runs `hf protectimus list` (or `quit`, which every case runs implicitly). Exactly the 7 named are -h only. Only example.cmd of the 5 cmdscripts runs.
- By reading, differential.py skips preferences.json, logs and history.txt, and walks only the case directory and $HOME.
- I compared preferences.json with paths normalised for all 12 `prefs set` cases: all equal. `hf protectimus list -1` is identical on both sides.
- Nuance: the desktop's TMPDIR is its $HOME, so a file both clients wrote to TMPDIR would show as a difference rather than pass silently.
- check real_impact: None observed.
- check fix_recommendation: Correct the wording. Add "hf protectimus" to LISTS, compare preferences.json with paths normalised, and snapshot the Android files/tmp, gui and share directories for new files.

## BIONIC-8 (test-gap): Card-only output is never compared with the desktop; the simulator answers Thinfilm with 'no tag'

- android_specific: False
- evidence: native/test/pm3sim/search.py:9 replies PM3_ENODATA to CMD_HF_THINFILM_READ, and test_client.py only tests hw connect; BIONIC-1 sits in this gap.
I ran a desktop/Android differential over all 20 existing simulator cards (scratch wf-bionic/cards_diff.py with cards_run.py): only timing lines differed. It is cheap to add.
- proposed_fix: Add a Thinfilm URL tag model to pm3sim (valid CRC_A, one 0xFE-terminated variant) and a differential mode that runs card commands with `-p socket:` against identical fresh simulators on both clients.
- check reasoning: pm3sim/search.py replies PM3_ENODATA to CMD_HF_THINFILM_READ, and test_client.py covers only hw connect.
One correction: the working tree now has uncommitted native/test/online.py and online_cases.py (another author, dated today) that do compare reader commands between desktop and Android against pm3sim, so 'never compared' is outdated. They run `hf thinfilm info` only with no card or mfc1k (online_cases.py:402) and have no Thinfilm tag model, so BIONIC-1 would still pass. I did not run that suite or the finding's 20-card diff.
- check real_impact: Nothing user-visible by itself. It is the gap that let BIONIC-1 through.
- check fix_recommendation: Add a Thinfilm URL card model to pm3sim (valid CRC_A, one variant ending in 0xFE). Have the existing handler in pm3sim/search.py answer from it when present, since core.on rejects a second handler. Add `hf thinfilm info` and `hf search` cases for it to online_cases.py, and get that suite committed.

## BIONIC-9 (test-gap): Tests only run Android 8.0 (arm64) and 7.0 (armv7) libc, while the app targets SDK 35

- android_specific: True
- evidence: native/test/emulate.py:27-30 pins arm64-v8a-26 and armeabi-v7a-24; app/build.gradle:70-71 has minSdk 26, targetSdk 35. The libcs differ: API 35 accepts %m, %ms and '0b' and tolerates non-UTF-8 format bytes, while API 26 does not (probe runs).
I built an API 35 root (GPT -> super LP metadata -> system ext4 -> com.android.runtime.apex) and ran differential.py's 639 cases on it. It reported 39 differing cases, the same count and case numbers as the API 26 run diff7.txt, with nothing new beyond toybox dd wording, paths, progress rates, and theremin.py timing out in the chroot.
- proposed_fix: Optionally add an API 35 root to phone.py. Scratch helpers: wf-bionic/img/lp.py, phone35.py, diff35.py; the extracted root is wf-bionic/img/root35.
- check reasoning: emulate.py pins arm64 API 26, armv7 API 24 and x86_64 API 26; app/build.gradle has minSdk 26 and targetSdk 35; android.yml runs none of the phone-root suites.
My probe, API 26 vs API 35:
- printf("%m"): `m` vs `No such file or directory`
- sscanf %ms: n=0 vs 1
- strtol("0b101",0): 0 vs 5
- non-UTF-8 format: ret=-1 vs 5
Also: on the API 24 armv7 root, setlocale(LC_ALL,"") returns "C" with MB_CUR_MAX=1, which is a libc no supported device has. I did not re-run the finding's API 35 differential, so its 'nothing new' claim is unverified by me.
- check real_impact: None directly. Most phones run a much newer libc than anything tested. I saw no client use of %m or %ms, so no concrete user-facing difference follows from the probes.
- check fix_recommendation: Optional and not urgent: add an API 35 root to the harness for a smoke run plus the differential. It needs extraction from super and apex, which emulate.sysroot does not handle. Keep the API 26 run, since BIONIC-1 only shows there.

## F2-pm3sim-ultralight-crash (test-gap): pm3sim/mifare.py crashes the simulator (pre-existing test-harness bug, not touched) when hf mf rdbl/rdsc/chk/fchk is run against a non-MIFARE-Classic HF card

- android_specific: False
- evidence: Running `hf mf rdbl --blk 0` (or rdsc/chk/fchk) while an Ultralight/NTAG card is on the HF antenna reaches pm3sim/mifare.py's `readbl`/`readsc`/`chkkeys`/`chkkeys_fast`, which call `card_.key_matches(...)` unconditionally once `card_ is not None`, without checking `isinstance(card_, Mifare1a)`. `Ultralight` (pm3sim/ultralight.py) has no `key_matches` method, so this raises `AttributeError: 'Ultralight' object has no attribute 'key_matches'` inside the simulator's serve thread (native/test/pm3sim/core.py:250), observed identically against both the desktop and Android clients in a background thread's traceback (same exception, same stack, for both sides) during a run of `native/test/online.py`. This is in native/test/pm3sim/mifare.py, an existing file I was told not to modify, so I removed the one case in my new online_cases.py that triggered it (ntag213: dropped `hf mf rdbl --blk 0` after `hf mf info`, keeping `hf mf info`, which is safe) and verified (by grepping every case against every non-Mifare1a-card block) that no other case in online_cases.py still hits this path.
- proposed_fix: In pm3sim/mifare.py's readbl, readsc, chkkeys and chkkeys_fast, check `isinstance(card_, Mifare1a)` (or add a key_matches that returns False) before calling card_.key_matches, the same way mifare.py's own writebl_ex and dump already guard with `card_ is not None and card_.key_matches(...)` only after confirming a MIFARE Classic card -- this will let online.py re-add a case that runs an hf-mf-* command against an Ultralight/iCLASS/ISO15693 card without crashing the simulator.
- check reasoning: Reproduced with my own probe (simrun.py --hf CARD). The simulator thread dies with `AttributeError: 'Ultralight' object has no attribute 'key_matches'` at pm3sim/mifare.py:271 (rdbl), :284 (rdsc), :214 (chk) and :241 (fchk), then the client prints `[!] Communicating with Proxmark3 device failed`. The Android client gets the same at :271. The iclass card also fails ('IClass' object ...).

One claim in the finding is wrong: writebl_ex is not guarded. `hf mf wrbl` on ntag213 crashes at mifare.py:298. dump and eml_load have the same unguarded pattern (by reading the code), and eml_load also calls read_block, which Ultralight lacks. So a fix limited to the four named handlers is incomplete.
- check real_impact: None for app users. This is only the test simulator. It does hide coverage of `hf mf` commands run against non-Classic cards.
- check fix_recommendation: In native/test/pm3sim/mifare.py add `def _classic(dev): return dev.hf if isinstance(dev.hf, Mifare1a) else None`. Use it for `card_` in readbl, readsc, chkkeys, chkkeys_fast, writebl_ex, dump and eml_load. I tried the equivalent as a monkeypatch (simrun.py --mf-guard): rdbl, rdsc, chk, fchk and wrbl on ntag213 ran with no traceback (for example `[!] No keys found`, `[-] Write ( fail )`).

## R10 (test-gap): The $TIME normalisation also masks dates decoded from card data

- android_specific: True
- evidence: In the desktop outputs, 100 lines across 12 cases contain `$TIME` from data rather than the clock: transit record times and trip times in the hf mf/mfdes/felica/calypso/gp/cepas/ksx6924 selftests and `analyse taginfo`. For example `[=]   record 4   $TIME  08 charge of the TCPU`. A wrong decode on Android, such as 32-bit time_t on armeabi-v7a or a timezone difference, would be replaced before comparing. Only lines with their own ok/fail check would show it.
- proposed_fix: Replace only timestamps within a few minutes of the run's start time (current-time stamps), not every ISO date.
- check reasoning: - In the desktop outputs, 100 lines in 12 cases hold `$TIME` that did not come from the clock (one of those cases is static help text). 53 data-date lines have no ok/fail check of their own.
- I reran the 11 data cases masking only timestamps close to now: all identical on arm64.
- armv7 (32-bit time_t) is unchecked; that part is a hypothesis.
- check real_impact: None on arm64. A future date-decoding difference could be hidden.
- check fix_recommendation: In differential.py mask only timestamps within a few minutes of that case's own start time.

## R11 (test-gap): upstream.py reports '0 failed' and exits 0 when the test script did not run

- android_specific: False
- evidence: `PM3_TEST_SHARED=/data/pm3test-review2 python3 native/test/upstream.py -- --no-such-flag` prints `Error: Unsupported flag --no-such-flag`, then `0 failed`, exit 0. process.wait()'s status is ignored and only U+274C lines are counted. By reading: neither script.replace() is checked to have matched; tests marked `ignore` (the --long hardnested test) print IGNORED and are not counted; and the CheckFileExist tests look in the copied source tree, not in what the app ships.
- proposed_fix: Count a nonzero exit status as a failure, assert that both replacements matched, and also report IGNORED lines.
- check reasoning: - `upstream.py -- --no-such-flag` prints `Error: Unsupported flag --no-such-flag`, then `0 failed`, exit 0. The script itself exits 1.
- By reading, the exit status is ignored and neither replace() is checked.
- `ignore` tests are not only the long hardnested one: also `ht2crack4 test` and the non-slow `check Python support`. An earlier log (scratchpad/upstream.log) has an IGNORED ht2crack4 test that was not counted.
- check real_impact: None for users; it can report success for a run that never happened.
- check fix_recommendation: In upstream.py count a nonzero exit status as a failure, assert both replacement strings exist, and print IGNORED lines. Keep counting the cross marks: after the `break` replacement, failing tests still exit 0.

## R4 (test-gap): All 31 `<proto> list -f <trace>` cases compare only an error message: -f is the dictionary file, not a trace

- android_specific: False
- evidence: `hf 14a list -h` shows `-f, --file <fn>  filename of dictionary`. A desktop run of all 639 cases: every `list -f` case (#557, #559 ... #617, 31 cases) prints `[-] You requested a trace list in offline mode but there is no trace.` I spot-checked three on both sides: identical, so differential.py counts them as passing.
- proposed_fix: In cases.py use `[f'trace load -f {{t}}/{trace}', f'{name} list -1 --frame', f'{name} list -1 -r -u', f'{name} list -1 -x']`, and add `hf mf list -1 -f mfc_default_keys.dic` on hf_mf_hid_sio_sim.trace (it loads keys and recovers them from the sniff). I ran these 34 cases on both sides: 0 differ.
- check reasoning: - I ran all 31 `list -f` cases (#557 to #617). 31 of 31 print only `You requested a trace list in offline mode but there is no trace.`
- `hf 14a list -h` shows `-f, --file <fn> filename of dictionary`.
- I ran the proposed replacement (trace load, then list -1 --frame, -r -u and -x for every LISTS entry, plus `hf mf list -1 -f mfc_default_keys.dic`) on both sides: 33 cases, all identical, with real annotated output.
- check real_impact: None. This is a test gap, and no difference appears once the code is actually exercised on arm64.
- check fix_recommendation: In native/test/cases.py replace the `list -f` entry with the proposed trace load plus `list -1` variants, and add the dictionary case for hf mf.

## R5 (test-gap): Five view cases load a file that does not exist

- android_specific: False
- evidence: A scan of every {t}/ and {share}/ reference finds one missing: `{t}/mifare/s50-empty.json`. The hf felica, lf em 4x05, lf em 4x50, lf hitag aes and lf hitag ht3 `view` cases all print ``[-] Error - can't find `.../traces/mifare/s50-empty.json` `` on both sides.
- proposed_fix: Create dumps with dd (not head -c): `!dd if=/dev/zero of=d.bin bs=1 count=N` with N=136 for em 4x50 (reaches 'No valid EM4x50 data') and N=64 for em 4x05 (prints a table); both are identical on both sides. hitag aes/ht3 need a file of UID plus whole groups of 8 segments (my 44 and 32 byte files were rejected), and felica printed nothing for 224 zero bytes, so those three need real dumps. differential or cases should also fail on a missing referenced file.
- check reasoning: - My scan of every {t}/ and {share}/ reference finds only {t}/mifare/s50-empty.json missing. Cases #217 to #221 all print `can't find`.
- Two parts of the proposed fix are wrong. Real dumps are not needed: a 260-byte zero file (4-byte UID + 256) decodes in both `lf hitag aes view` and `ht3 view`, identically. `hf felica view` takes JSON only (the .bin gave `json d.bin error on line 1`, not silence), and an echoed `{"systems":[{"code":"0003","idm":"0102030405060708","pmm":"1112131415161718","nodes":[]}]}` prints identically on both sides.
- Plain dd is not identical: Android prints `bytes transferred`, GNU prints `bytes copied`. `differential.py --match '^!dd if=/dev/zero'` gives `9 cases, 9 differ`.
- check real_impact: None; test only.
- check fix_recommendation: cases.py: build dumps with `!dd if=/dev/zero of=d.bin bs=1 count=N 2>/dev/null` (em 4x50 136, em 4x05 64, hitag aes and ht3 260), echo the JSON above for felica, add `2>/dev/null` to the 9 existing dd cases, and fail on a missing referenced file.

## R6 (test-gap): Many more cases never reach the code they are meant to test

- android_specific: False
- evidence: Desktop outputs from a run of all cases (a sample re-run on Android was identical):
- saflok encode: `invalid option "--restricted_weekday"` and others; the line is also 267 chars, and piped stdin goes into `char script_cmd_buf[256]`, so it is split.
- emv keycheck: `Hex string must have EVEN number of digits`.
- mfdes makemfclicense: `parameter too large`.
- mad decode -1: `got 32` of 64 bytes.
- trace extract: no trace.
- hf 15, lf hitag, paxton and t55xx view: wrong dump sizes.
- waveshare and goodisplay: missing.bmp.
- emrtd info --dir .: empty directory.
- hf 15 demod, lf nedap sniff, lf search -1: no samples.
- lf destron (HomeAgain.pm3), electra, em 4x05, ict, keri, trovan, watchnet demod: no output at all.
- lf t55xx info/trace -1 without detect: only 'loaded'.
- pm3_pm32wav.py: `int('out.wav')` ValueError.
- pm5_battery_test_graph.py: wrong CSV header, 'No valid rows'.
- amiibo_change_uid.py: JSON input, AmiiboDumpSizeError.
- intertic.py: usage.
- check_json_uniq.py: both files 'not found, skipped'.
- 127 of 146 `script run` cases are -h only; 8 of them just die with 'no Proxmark3 device is open'.
- The PLAIN comment line starting '# hours under emulation; ...' is run as a case.
- proposed_fix: Arguments I ran on both sides with identical results:
- saflok: `--seq_combo 1 --deadbolt 1 --days 0 --expire 2025-01-01T12:00 --created 2024-01-01T12:00 --prop_id 1` in place of the old options.
- keycheck: an even-length modulus.
- makemfclicense: `-k <32 hex> --mfc-keys FFFFFFFFFFFF111111111111222222222222`.
- mad decode: 128 hex digits.
- trace extract: load a trace first.
- views: dd dumps of 2236 (hf 15), 32 (hitag, paxton), 48 (t55xx) bytes.
- keri: lf_ATA5577_keri.pm3.
- t55xx: `detect -1` before info/trace.
- waveshare/goodisplay: generate a 24-bit BMP with a python3 one-liner and add `-s out.bmp` (output files compared).
- pm32wav: copy the trace to in.pm3, then `in.pm3 2`.
- pm5 graph: header `timestamp,voltage_mV,current_mA,temp_C,capacity_mAh,soc_percent` with `%Y-%m-%d %H:%M:%S` rows (writes battery_log.svg).
- amiibo: first write a locked 540-byte dump with pyamiibo (build the helper in chunks of under 255 chars).
Skip comment lines in PLAIN.
- check reasoning: - I reran the named cases and saw each symptom. 127 of 146 script cases are -h only, and 8 die with `no Proxmark3 device is open`. The '#' comment line runs as two commands and prints help.
- Overstated in two places: `trace extract` is covered by the view case `trace extract -1` after a load, and keri does decode on lf_ATA5577_keri_msid.pm3.
- Proposed arguments on both sides: identical for saflok, keycheck, makemfclicense, mad decode, trace extract, the dd dumps (with 2>/dev/null), keri, t55xx detect, pm32wav, the pm5 graph and amiibo. A zero hf 15 dump still stops at `Tag size error: pagesCount=0`.
- Not identical: image conversion that resamples. `hf goodisplay load -m 0` with a 64x64 BMP differs in 10019 of 40000 pixels. With tools/lena.bmp, `waveshare -m 0` and `goodisplay -m 1` differ in 10259 of 30500.
- Cause: libgd's float resampling on arm64 is compiled with fused multiply-add. A probe against the Android libgd.a shows 421 resampled pixels off by one, and the same function built with -ffp-contract=off matches the desktop bit for bit. Dithering then amplifies it.
- check real_impact: The test gaps themselves affect no one. The resampling difference means an e-paper tag gets a different dither pattern than from an x86 desktop. It should look the same: 10x10 block averages differ by about 1%.
- check fix_recommendation: Apply the listed argument changes in cases.py and skip PLAIN lines starting with '#'. For waveshare and goodisplay use an image already at display size (waveshare -m 6 or goodisplay -m 0 with the 200x200 lena.bmp). If byte-identical images are wanted, add -ffp-contract=off to libgd's C flags in native/build.py (I tested the function, not a rebuilt libgd).

## R7 (test-gap): Graph-processing cases compare nothing observable

- android_specific: True
- evidence: envelope, hpf, iir, norm, ltrim, mtrim, rtrim, shiftgraphzero, timescale, undecimate, zerocrossings, getbitstream, convertbitstream and similar print only `[+] loaded 16000 samples`, so a float or signedness difference between ARM and x86 in the buffer would pass. I re-ran them with `data save -f g` and `data print -x` added, on EM4102 (45 cases) and on the FSK and PSK traces (88 cases). The only difference is `data plot` printing 'No GUI in this build!' on desktop. No bug today.
- proposed_fix: Append `data save -f g` and `data print -x` to every ON_GRAPH case.
- check reasoning: - 15 of the 47 ON_GRAPH commands print nothing and write nothing beyond the load (convertbitstream, envelope, getbitstream, grid, hide, hpf, iir, ltrim, mtrim, norm, rtrim, shiftgraphzero, timescale, undecimate, zerocrossings).
- I appended `data save -f g` and `data print -x` and ran EM4102, FSK and PSK: 141 cases, only the 3 `data plot` ones differ (`No GUI in this build!` on desktop).
- check real_impact: None; no difference found today.
- check fix_recommendation: Append `data save -f g` and `data print -x` to every ON_GRAPH case in cases.py.

## R8 (test-gap): A timeout on both sides counts as identical; `smart pcsc` hangs on both and compares nothing

- android_specific: False
- evidence: `differential.py ... --match '^smart pcsc' --timeout 30` prints `2 cases, 0 differ`. Per side, all four runs returned `TIMEOUT` with status -1. At the default --timeout 600, each full run spends 4 x 600 s of client time on this.
- proposed_fix: Report any TIMEOUT as a difference or failure. Replace the two cases with `smart pcsc -h`, or drive them against the simulator.
- check reasoning: `differential.py --match '^smart pcsc' --timeout 30` prints `2 cases, 0 differ` after 122 s, with TIMEOUT on both sides of both cases. By reading, the command relays until <Enter>, so blocking is expected behaviour and not an Android bug.
- check real_impact: None; test only.
- check fix_recommendation: In differential.py report any TIMEOUT as a failure even when both sides time out. In cases.py replace the two cases with `smart pcsc -h`.

## SBX-7 (test-gap): Test harness uses only the Android 8 userland and no app sandbox, so newer-Android aborts and exec restrictions are invisible

- android_specific: True
- evidence: phone.py builds its root from the API 26 image, with no SELinux or seccomp. A probe that close()s a FILE's fd printed `survived` there, but on an Android 16 userland it aborted with `fdsan: attempted to close file descriptor 3 ... owned by FILE*` (fdsan is fatal by default from Android 11 per bionic sources). malloc returned a tagged 0xb400... pointer on 16 and an untagged one on 8.

Executing a file from app data is also allowed in the chroot but denied on Android 10+ devices (no execute_no_trans on app_data_file in the images' policy).

I ran the current build on the Android 16 userland and found no fdsan, allocator or tag crash in client code.
- proposed_fix: Add an API 35/36 arm64 image as a second harness root (runtime, i18n and tzdata APEX payloads plus a /linkerconfig/ld.config.txt) and run a subset of the tests on it. Working scratch versions are wf-sandbox/mkroot.py, phone_new.py, diffnew.py and upshim/run_upstream.py.
- check reasoning: emulate.py IMAGES uses API 26 for arm64 and x86_64 and API 24 for armv7. Nothing in native/test sets up SELinux or seccomp. .github/workflows/android.yml runs no emulator or instrumented tests.

Probe that close()s a FILE's fd, run with phone.py: it printed `survived`. bionic fdsan.cpp on Android 11 defaults to FATAL, and docs/fdsan.md says it aborts from API 30.

A script written to $TMPDIR inside the phone ran (`ran-from-app-data`). Android 10+ denies this for targetSdk 29+ (behavior-changes-10; only untrusted_app_25 and _27 have execute_no_trans on app_data_file).

I did not rerun the Android 16 userland; the claim that the current build shows no fdsan crash there is unchecked.
- check real_impact: No direct user effect: it is a test gap, not an app bug. A newer-Android abort or a blocked exec could ship unnoticed. On a phone, running a script file directly from app storage (e.g. `!./x.sh`) is denied on Android 10+, unlike desktop and the chroot.
- check fix_recommendation: Add a CI smoke test on an API 35 Android emulator (install the APK; run hw version, a script, a `!` command and a simulator session). Only that or a device covers SELinux, seccomp, exec restrictions and service rules. A newer userland root in phone.py, as proposed, would add fdsan and allocator coverage but still none of the policy restrictions.

## Not confirmed

- SBX-3 (unproven): dataSync foreground service has no onTimeout: Android 15+ should crash the app after 6 h in background (TCP sessions, offline jobs)
- SBX-4 (unproven): CPU wake lock expires 15 minutes into a long command
- SBX-5 (unproven): Python tty.setraw()/setcbreak() and pexpect interact() get EACCES on Android 8-11
- SBX-6 (unproven): `.local` (mDNS) reader names, which the client suggests, likely do not resolve on older Android
- F1-theremin-sigabrt (refuted): script run theremin.py aborts the Android client (SIGABRT) under the qemu-user test chroot; not reproduced as a real on-device bug
- F4-mem-spiffs-readpwd-uninitialised (refuted): script run mem_spiffs_readpwd reads an uninitialised reply buffer as a file length when the file is missing, 'downloading' a multi-gigabyte garbage file -- pre-existing upstream bug, not Android's
