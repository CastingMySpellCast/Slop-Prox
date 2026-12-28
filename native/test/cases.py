# SPDX-License-Identifier: GPL-3.0-or-later
"""What differential.py runs: every offline command of doc/commands.json, and the scripts.

A case is a list of client commands run in one client, in a fresh directory
holding a copy of nothing but what the case itself creates.  {t} is the traces
directory.  Files a command writes are compared between the two clients too.
"""

# lf <name> demod -> traces it can decode
DEMODS = {
    "avid": ["lf_AVID_046794110.pm3"],
    "awid": ["lf_AWID-15-259.pm3", "lf_ATA5577_awid_50.pm3"],
    "destron": ["lf_EM4305_fdxa_destron.pm3", "lf_HomeAgain.pm3"],
    "electra": ["lf_EM4102-1.pm3"],
    "em 410x": ["lf_EM4102-1.pm3", "lf_EM4102-2.pm3", "lf_EM4102-fob.pm3", "lf_ATA5577_em410x.pm3"],
    "em 4x05": ["lf_EM4x05.pm3"],
    "fdxb": ["lf_ATA5577_fdxb_animal.pm3", "lf_FDXB_Bio-Thermo.pm3", "lf_HomeAgain1600.pm3"],
    "gallagher": ["lf_GALLAGHER.pm3", "lf_ATA5577_gallagher.pm3"],
    "gproxii": ["lf_GProx_36_30_14489.pm3", "lf_ATA5577_gproxii.pm3"],
    "hid": ["lf_HID-proxCardII-05512-11432784-1.pm3", "lf_HID-weak-fob-11647.pm3", "lf_ATA5577_hid_48.pm3"],
    "ict": ["lf_ATA5577_hid.pm3"],
    "idteck": ["lf_IDTECK_4944544B351FBE4B.pm3", "lf_IDTECK_4944544BAC40E069.pm3"],
    "indala": ["lf_Indala-00002-12345678-1A.pm3", "lf_Indala-504278295.pm3", "lf_ATA5577_indala_224.pm3"],
    "io": ["lf_IOProx-XSF-01-3B-44725.pm3", "lf_IOProx-XSF-01-BE-03011.pm3"],
    "jablotron": ["lf_ATA5577_jablotron.pm3"],
    "keri": ["lf_Keri.pm3", "lf_ATA5577_keri_msid.pm3"],
    "motorola": ["lf_Motorola_0437_00072.pm3", "lf_ATA5577_motorola.pm3"],
    "nedap": ["lf_ATA5577_nedap.pm3"],
    "nexwatch": ["lf_NEXWATCH_Nexkey_74755342.pm3", "lf_NEXWATCH_Quadrakey-521512301.pm3"],
    "noralsy": ["lf_ATA5577_noralsy.pm3"],
    "pac": ["lf_PAC-8E4C058E.pm3", "lf_ATA5577_pac.pm3"],
    "paradox": ["lf_Paradox-96_40426-APJN08.pm3", "lf_ATA5577_paradox.pm3"],
    "presco": ["lf_ATA5577_presco.pm3"],
    "pyramid": ["lf_ATA5577_pyramid.pm3"],
    "securakey": ["lf_NEXWATCH_Securakey-64169.pm3", "lf_ATA5577_securakey.pm3"],
    "ti": ["lf_TI.pm3"],
    "trovan": ["lf_VeriChip_1022000000084146.pm3"],
    "viking": ["lf_Transit999-best.pm3", "lf_ATA5577_viking.pm3"],
    "visa2000": ["lf_VISA2000.pm3"],
    "watchnet": ["lf_ATA5577_viking.pm3"],
}

RAW = [
    "lf awid demod --raw 0128b12eb1811d7117e22111",
    "lf gproxii demod --raw fb8ee718ee3b8cc785c11b92",
    "lf ict demod --raw f656595a5a6566696a9596999aa5a6a9aa5556595a65666900000000",
    "lf idteck demod --raw 4944544B351FBE4B",
    "lf indala demod --raw a0000000f4cbdd01",
    "lf io demod --raw 007840603059cf3f",
    "lf keri demod --raw E00000008001B669",
    "lf keri demod --raw 0001010101010101123456789ABCDEF0",
    "lf pyramid demod --raw 00010101010101010101016eb35e5da4",
    "lf securakey demod --raw 7FCB400001ADEA5344300000",
    "lf watchnet demod --raw 1fe2be111128811111118d88",
]

# protocol of `<...> list` -> a sample trace for it
LISTS = {
    "hf 14a": "hf_14a_mfu.trace", "hf 14b": "hf_14b_reader.trace", "hf 15": "hf_15_reader.trace",
    "hf aliro": "hf_14a_reader_7b_rats.trace", "hf calypso": "hf_14b_reader.trace",
    "hf emrtd": "hf_14a_reader_4b_rats.trace", "hf felica": "hf_14a_mfu.trace",
    "hf fido": "hf_14a_reader_7b_rats.trace", "hf gst": "hf_14a_reader_4b.trace",
    "hf iclass": "hf_iclass_sniff.trace", "hf ict": "hf_14a_reader_4b.trace",
    "hf ictel": "hf_14a_ictel_info.trace", "hf legic": "hf_14a_mfu.trace", "hf": "hf_14a_mfu.trace",
    "hf lto": "hf_14a_mfu.trace", "hf mfu": "hf_14a_mfu.trace", "emv": "hf_visa_apple_normal.trace", "hf mf": "hf_mf_hid_sio_sim.trace", "hf mfdes": "hf_mfdes_sniff.trace",
    "hf mfp": "hf_mfp_read_sc0_sl3.trace", "hf seos": "hf_seos_sniff_fc54_cn64001.trace",
    "hf st25ta": "hf_14a_reader_7b_rats.trace", "hf tesla": "hf_visa_apple_ecp.trace",
    "hf protectimus": "hf_14a_mfu.trace", "hf thinfilm": "hf_14a_mfu.trace", "hf topaz": "hf_14a_mfu.trace", "hf xerox": "hf_14b_xerox_info.trace",
    "lf hitag hts": "lf_HitagS256_dump.trace", "lf hitag htu": "lf_hitag_crypto_dump.trace",
    "lf hitag": "lf_ht2_pwd_sniff.trace", "piv": "hf_14a_reader_4b_rats.trace", "smart": "smart_7816.trace",
    "trace": "hf_14a_mfu.trace",
}

GRAPH = "data load -f {t}/lf_EM4102-1.pm3"
FSK = "data load -f {t}/lf_HID-proxCardII-05512-11432784-1.pm3"
PSK = "data load -f {t}/lf_Indala-00002-12345678-1A.pm3"

# commands that work on the sample or demodulation buffer
ON_GRAPH = [
    "data askedgedetect -t 20", "data autocorr -w 4000", "data autocorr -w 4000 -g", "data autodemod",
    "data autodemod --dry-run", "data autodemod --thres 6", "data autodemod --invert --amp",
    "data convertbitstream", "data cthreshold -u 10 -d -10", "data decimate", "data decimate -n 4",
    "data detectclock --ask", "data detectclock --nzr", "data dirthreshold -u 10 -d -10", "data envelope",
    "data fft", "data fft --size 4096 --win blackman", "data fft --start 1000 --size 8192 --db",
    "data fft --size 4096 --graph", "data fitscore", "data fitscore --mod ask --top 5",
    "data fitscore --clk 64 --all --verbose", "data getbitstream", "data grid -x 64 -y 50", "data hide",
    "data hpf", "data iir -n 2", "data ltrim -i 300", "data modulation", "data mtrim -s 1000 -e 2000",
    "data norm", "data plot", "data rawdemod --ab", "data rawdemod --am", "data rawdemod --ar",
    "data rawdemod --nr", "data rtrim -i 4000", "data setgraphmarkers -a 64", "data shiftgraphzero -n -22",
    "data spectrum", "data spectrum --top 8 --sq", "data spectrum --stft --size 2048 --hop 256",
    "data timescale --sr 125 -u ms", "data undecimate", "data zerocrossings", "trace clear",
    "lf em 4x50 view -h",
]

PLAIN = """
analyse a -d 137AF00A0A0D
analyse chksum -d 137AF00A0A0D
analyse chksum -d 137AF00A0A0D -m FF
analyse crc -d 137AF00A0A0D
analyse dates
analyse demodbuff -d 0011101001001011
analyse foo -r a0000000a0002021
analyse freq
analyse lfsr --iv 55
analyse lrc -d 04008064BA
analyse nuid -d 11223344556677
analyse regex --pattern "^A000" --text A000000476D0000111
analyse regex --test
analyse units --etu 10
analyse units --us 100
clear
data asn1 -d 303381050186922305a5020500a6088101010403030008a7188516eeee4facacf4fbde5e5c49d95e55bfbca74267b02407a9020500
data asn1 --test
data atr -d 3B6B00000031C064BE1B0100079000
data bmap -d 3B -m 2,5,1
data clear
data crypto -d 04D6850E06AABB80 -k FFFFFFFFFFFFFFFF --iv 9EA0401A00000000 --des
data num --dec 2023
data num --hex 2A
data qrcode -d 0123456789
data qrcode -d AABBCCDD --ascii
data setdebugmode -2
data xor -d 99aabbcc8888888888
data xor -d 99aabbcc --xor 88888888
emv action --tvr 8000000000 --tac-denial 8000000000
emv analyze 770a82020000940408010100
emv analyze -v --gpo 8006000008010100
emv cvm 8e0a00000000000000001f009f3303000800
emv diff -v --left 9f36020001 --right 9f36020002
emv keycheck -m C11D0A2F6B7E5A1F2D9C3B4A5E6F708192A3B4C5D6E7F8091A2B3C4D5E6F7081 -e 010001
emv test -i
emv test --long
emv test --analysis
hf 14b view --selftest
hf 15 demod
hf 15 implant --test
hf 15 implant -n 1
hf calypso info --selftest
hf cepas view --selftest
hf cipurse test
hf emrtd info -n 123456789 -d 890101 -e 250401
hf emrtd test
hf felica dump --selftest
hf gallagher decode --data A3B4B0C151B0A31B
hf gallagher diversifykey --uid 11223344556677 --aid 2081f4
hf gallagher encode --rc 1 --fc 22153 --cn 1253518 --il 1
hf gallagher test
hf gp session
hf gp test
hf gp transit view --selftest
hf gst test
hf iclass calcnewkey --old 1122334455667788 --new 2233445566778899 --csn deadbeafdeadbeaf --elite
hf iclass decrypt -d 1122334455667788 -k 000102030405060708090a0b0c0d0e0f
hf iclass encode --bin 10001111100000001010100011 --ki 0
hf iclass encode -w H10301 --fc 31 --cn 337 -k 0102030405060708 --emu
hf iclass encrypt -d 0102030405060708 -k 00112233445566778899AABBCCDDEEFF
hf iclass legbrute -h
emv list -h
hf mf hardnested -h
exit
hf iclass loclass --test
hf iclass lookup --csn 9655a400f8ff12e0 --epurse f0ffffffffffffff --macs 0000000089cb984b -f iclass_default_keys.dic
hf iclass lookup --csn 9655a400f8ff12e0 --epurse f0ffffffffffffff --macs 0000000089cb984b -f iclass_default_keys.dic --elite
hf iclass managekeys -p
hf iclass permutekey --reverse --key 0123456789abcdef
hf iclass unhash -k B4F12AADC5301A2D
hf ict reader
hf jooki decode -d 7WzlgEzqLgwTnWNy
hf jooki encode --test
hf jooki encode --uid 04010203040506 --dragon
hf ksx6924 info --selftest
hf legic crc -d deadbeef1122 --mcc 9A -t 16
hf mf acl -d FF0780
hf mf decrypt --nt b830049b --ar 9248314a --at 9280e203 -d 41e586f9
hf mf gdmparsecfg -d 850000000000000000005A5A00000008
hf mf ginfo -d 00000000000002090978009102BDAC19131011121314151604001800FF0002FD -v
hf mf keygen -r -d -k 0
hf mf keygen -u 11223344 -k 0
hf mf mad --mb 112233445566
hf mf value --get -d 87D612007829EDFF87D6120011EE11EE
hf mf view --selftest
hf mfdes makemfclicense -b 4,5,6,8,9,10 -k 00112233445566778899AABBCCDDEEFF --mfc-keys FFFFFFFFFFFF111111111111222222222222
hf mfdes test
hf mfdes view --selftest
hf mfp acl -d 0FFF0780
hf mfu desbrute --counterfeit --null F35C740106ECED87 --target E9E0DC67B35919FC --key 00000000000000000000000000000000 --segment 2
hf mfu keygen -r
hf mfu keygen --uid 11223344556677
hf mfu pwdgen --uid 040D4B5AC57181 --mfg 3231303632382035324D
hf mfu view --selftest
hf saflok decode -d 85000000000000000000000000000000A1
hf saflok decrypt -d 0102030405060708090A0B0C0D0E0F1011
hf saflok encrypt -d 0102030405060708090A0B0C0D0E0F1011
hf saflok encode --level 1 --type 1 --id 1 --open 1 --lock_id 1 --pass_num 1 --deadbolt 1 --seq_combo 1 --days 0 --expire 2025-01-01T12:00 --created 2024-01-01T12:00 --prop_id 1
hf saflok modify -h
hf saflok test
hf search
hf seos managekeys -p -v
hf st25ta ndefread -h
hf vas decrypt -h
hints --on
hints -1
hw connect -h
hw timeout
hw timeout -m 20
hw version
mad decode -1 00000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000
mad encode --aid E103:1-3,17-18 --aid 484D:4
mad test -v
mqtt receive -h
mqtt send --addr 127.0.0.1 -p 1 --msg hello
mqtt receive --addr 127.0.0.1 -p 1
msleep -t 100
nfc decode -d 9101085402656e48656c6c6f5101085402656e576f726c64
nfc decode -d 0103d020240203e02c040300fe -v
nfc encode --uri https://proxmark.com --aar com.example.app
nfc encode --text "hello world"
nfc encode --uri https://proxmark.com --tlv -f ndef
prefs show
prefs show -j
prefs get barmode
prefs get client.debug
prefs get client.delay
prefs get client.timeout
prefs get color
prefs get emoji
prefs get hf.field.timeout_sec
prefs get hints
prefs get mqtt
prefs get output
prefs get plotsliders
prefs get savepaths
prefs set barmode --mix
prefs set client.debug --simple
prefs set client.delay --ms 5
prefs set client.timeout -m 100
prefs set color --off
prefs set emoji --alttext
prefs set hf.field.timeout_sec -s 5
prefs set hints --off
prefs set mqtt -s a -p 1 -t b
prefs set output --dense
prefs set plotsliders --off
prefs set savepaths --def . --dump . --trace .
rem my message
script run example.cmd
script list
smart pcsc -h
trace extract
wiegand decode --raw 2006F623AE
wiegand decode --new 06BD88EB80
wiegand downgrade --new 068F80A8C0 --dg mfc
wiegand downgrade --bin 10001111100000001010100011 --dg prox
wiegand downgrade --selftest
wiegand encode -w H10301 --fc 123 --cn 4567 --new
wiegand encode --fc 101 --cn 1337
wiegand list
ws -h
lf em 4x05 config
lf em 4x05 sniff -1
lf em 4x70 calc --key F32AA98CF5BE4ADFA6D3480B --rnd 45F54ADA252AAC
lf em 4x70 recover --key F32AA98CF5BE --rnd 45F54ADA252AAC --frn 4866BB70 --grn 9BD180
lf hitag aes selftest
lf hitag ht3 selftest
lf hitag lookup --uid 11223344 --nr 73AA5A62 --ar EAB8529C
lf hitag pro config
lf hitag pro selftest
lf hitag pro view --selftest
lf hitag test
lf nedap create --st 5 --cc 101 --id 1337 --long -f card_a.bin
lf nedap sniff -1
lf paxton decode -d 3904211CAC3F0006
lf paxton decode -b 000000000011010100110001010011001001001110000000100001011111000010000000000
lf pcf7931 config --pwd 11223344556677 -d 20000
lf t55xx config --FSK -i -o 3
"""

# a file of zeroes; dd's own summary is worded differently on Android
DD = "!dd if=/dev/zero of=d.bin bs=1 count={} 2>/dev/null"
FELICA = ('{"systems":[{"code":"0003","idm":"0102030405060708",'
          '"pmm":"1112131415161718","nodes":[]}]}')

# view commands, with dumps found in the sources or written by the case itself
VIEWS = [
    ["hf iclass view -f {t}/iclass/hf-iclass-dump.json"],
    ["hf iclass view -f {t}/iclass/hf-iclass-se-weird.json -v"],
    ["hf iclass view -f {t}/iclass/iclass-flipper.picopass"],
    ["hf mf view -f {t}/mifare/s50-empty.bin"],
    ["hf mf view -f {t}/mifare/s20-empty.json -v"],
    ["hf mf view -f {t}/taginfo_scans.xml"],
    ["hf mfu view -f {t}/mifare/ntag216-empty.json"],
    ["hf mfdes view -f {t}/mifare/hf-mfdes-ev1-8k-test.json -v"],
    ["hf 14b view -f {t}/hf-14b-D0021F673CB26556-dump.json"],
    ["analyse taginfo -f {t}/taginfo_scans.xml"],
    ["analyse taginfo -f {t}/taginfo_scans.xml --scan 2 --extract"],
    ["data diff -a {t}/mifare/s50-empty.bin -b {t}/mifare/s20-empty-key.bin -w 16"],
    ["data diff --fa {t}/mifare/s50-empty.bin --fb {t}/mifare/s50-empty.bin"],
    ["data load -f {t}/lf_EM4102-1.pm3", "data save -f out"],
    ["data load -f {t}/lf_EM4102-1.pm3", "data save --wave -f out"],
    ["data load -f {t}/lf_EM4102-1.pm3", "data print"],
    ["data load -f {t}/lf_EM4102-1.pm3", "data rawdemod --am", "data print -x", "data manrawdecode",
     "data biphaserawdecode"],
    [FSK, "data rawdemod --fs", "data print -i", "data fsktonrz"],
    [PSK, "data rawdemod --p1"],
    [PSK, "data rawdemod --p2"],
    [PSK, "lf indala altdemod", "lf indala altdemod --long"],
    ["trace load -f {t}/hf_14a_mfu.trace", "trace save -f out"],
    ["trace load -f {t}/hf_14a_mfu.trace", "trace save -1 -f out"],
    ["trace load -f {t}/hf_14a_mfu.trace", "trace extract -1"],
    ["trace load -f {t}/hf_14a_mfu.trace", "trace list -t 14a -x --frame"],
    ["wiegand encode -w H10301 --fc 31 --cn 337", "wiegand decode --raw 2004040A29"],
    # dumps made from raw bytes, for the view commands the sources have none for
    [DD.format(64), "hf ntag424 view -f d.bin"],
    [DD.format(2236), "hf 15 view -f d.bin"],
    [DD.format(1024), "hf legic view -f d.bin"],
    [DD.format(64), "hf fudan view -f d.bin"],
    [DD.format(512), "hf topaz view -f d.bin"],
    [DD.format(512), "hf xerox view -f d.bin"],
    [DD.format(32), "lf hitag view -f d.bin"],
    [DD.format(32), "lf paxton view -f d.bin"],
    [DD.format(48), "lf t55xx view -f d.bin"],
    [f"!echo '{FELICA}' > d.json", "hf felica view -f d.json"],
    [DD.format(64), "lf em 4x05 view -f d.bin"],
    [DD.format(136), "lf em 4x50 view -f d.bin"],
    [DD.format(260), "lf hitag aes view -f d.bin"],
    [DD.format(260), "lf hitag ht3 view -f d.bin"],
    ["hf emrtd info --dir ."],
    ["hf waveshare load -m 0 -f missing.bmp"],
    ["hf goodisplay load -m 0 -f missing.bmp"],
]


# dumps the conversion scripts work on
BIN = "!cp {t}/mifare/s50-empty.bin d.bin"
# (not with xxd: Android's prints -p differently)
EML = f"{BIN[1:]} && od -An -tx1 -v d.bin | tr -d ' ' > d.eml"
EML = "!" + EML

# scripts run in full: everything that needs no card
SCRIPTS = [
    ["script run parity 10 1234"],
    ["script run data_hex_crc -d 010203040506070809"],
    ["script run data_mf_accessdecode -a 7F0F0869"],
    [BIN, "script run data_mf_bin2eml -i d.bin -o out.eml"],
    [BIN, "script run data_mf_bin2html -i d.bin -o out.html"],
    [EML, "script run data_mf_eml2bin -i d.eml -o out.bin"],
    [EML, "script run data_mf_eml2html -i d.eml -o out.html"],
    [BIN, "script run data_mfu_bin2eml -i d.bin -o out.eml"],
    ["script run hf_mf_uidkeycalc -u 11223344556677"],
    ["script run hf_mf_uidkeycalc_mizip -u 11223344"],
    ["script run hf_mfu_pwdgen_italy -h"],
    ["script run lf_ident_json -h"],
    ["script run examples/example_parameters -h"],
    ["script run findbits.py 73 0110010101110011"],
    ["script run xorcheck.py 04 00 80 64 ba"],
    ["script run intertic.py decode 0AF75CE20BC1D4F2"],
    [BIN, "script run pm3_mfd2eml.py d.bin out.eml"],
    [EML, "script run pm3_eml2mfd.py d.eml out.bin"],
    [BIN, "script run fm11rf08s_full.py -h"],
    ["script run pm3_help2json.py -h"],
    ["script run amiibo_change_uid.py 04112233445566 {t}/mifare/ntag216-empty.json out.bin {share}/resources/key_retail.bin"],
    ["!printf 'ts,voltage_mv,current_ma,temp_c,soc_percent\\n' > b.csv", "script run pm5_battery_test_graph.py b.csv"],
    ["script run spi_flash_decode.py -h"],
    ["script run example.cmd"],
]

# the tools directory's scripts, as a user types them in the client
TOOLS = [
    "findbits.py 73 0110010101110011", "xorcheck.py 04 00 80 64 ba", "findbits_test.py", "dfc_converter_test.py",
    "pm3_eml_mfd_test.py", "recover_pk.py selftests", "pm3_mfdread.py {t}/mifare/s50-empty.bin",
    "pm3_key_file_diff.py -h", "pm3_gen_dictionary.py -h", "pm3_edit_trace.py -h", "pm3_tears_for_fears.py -h",
    "pm3_pm32wav.py {t}/lf_EM4102-1.pm3 out.wav", "analyzesize.py", "check_json_uniq.py", "pm3_mf7b_wipe.py -h",
    "external_sam_read.py -h", "pm3_reblay-reading.py -h", "pm3_online_check.py -h",
]
SHELL_TOOLS = ["pm3_eml2lower.sh", "pm3_eml2upper.sh", "pm3_gen_mfsim.sh"]  # pm3-clone.sh waits for a card


def script_cases(share):
    out = []
    for directory, suffix in [("luascripts", ".lua"), ("pyscripts", ".py"), ("cmdscripts", ".cmd")]:
        for path in sorted((share / directory).rglob("*" + suffix)):
            name = path.relative_to(share / directory).as_posix()
            if suffix != ".cmd":
                out.append([f"script run {name} -h"])
    out += SCRIPTS
    out += [[f'!python3 "$PM3_SHARE_DIR/tools/"{line}'] for line in TOOLS]
    out += [[f'!bash "$PM3_SHARE_DIR/tools/"{line} 2>&1'] for line in SHELL_TOOLS]
    out += [[EML, '!bash "$PM3_SHARE_DIR/tools/pm3_gen_mfsim.sh" d out.cmd']]
    return out


def cases(share):
    out = [[line] for line in PLAIN.strip().splitlines()]
    out += VIEWS
    out += [[GRAPH, command, "data save -f g", "data print -x"] for command in ON_GRAPH]
    out += [["lf search -1"], ["lf em 4x70 calc -h"]]
    for name, traces in DEMODS.items():
        for trace in traces:
            out.append([f"data load -f {{t}}/{trace}", f"lf {name} demod"])
            out.append([f"data load -f {{t}}/{trace}", "lf search -1u"])
    out += script_cases(share)
    out += [[command] for command in RAW]
    for name, trace in LISTS.items():
        load = f"trace load -f {{t}}/{trace}"
        out.append([load, f"{name} list -1"])
        if name == "trace":
            out.append([load, "trace list -t mf -c"])
        else:
            out += [[load, f"{name} list -1 {flags}"] for flags in ("--frame", "-r -u", "-x")]
    out.append([f"trace load -f {{t}}/{LISTS['hf mf']}", "hf mf list -1 -f mfc_default_keys.dic"])
    for trace in ["lf_cotag_220_8331.pm3", "cotag/lf_cotag_active_00001558_700000.pm3",
                  "cotag/lf_cotag_passive_02402442_700000.pm3",
                  "cotag/lf_cotag_passive_bewator_01576805_700000.pm3"]:
        out.append([f"data load -f {{t}}/{trace}", "lf cotag demod -v"])
    for trace in ["lf_sniff_t55xx_resetread_r0.pm3", "lf_ATA5577_blk0_ask_rf32.pm3", "lf_Q5_mod-fsk2a-50.pm3"]:
        load = f"data load -f {{t}}/{trace}"
        out += [[load, "lf t55xx detect -1"], [load, "lf t55xx trace -1"], [load, "lf t55xx info -1"],
                [load, "lf t55xx p1detect -1"], [load, "lf t55xx sniff -1"]]
    return out
