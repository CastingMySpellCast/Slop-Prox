package dev.proxmark.pocket.nativebridge

import java.io.File

/**
 * Simulated RRG/Iceman engine for Demo Mode (when the user explicitly taps "Try demo").
 * Emits verbatim upstream Iceman command syntax and output formats.
 */
class DemoPm3Engine : Pm3Engine {
    override val isNativeAvailable: Boolean = true
    @Volatile private var connected = false
    @Volatile private var cancelled = false

    private val defaultCommands = listOf(
        "auto", "clear", "help", "hints", "msleep", "prefs show", "rem", "reveng",
        "hw version", "hw status", "hw tune", "hw ping", "hw dbg", "hw standalone", "hw connect", "hw disconnect",
        "pm5 bwm info", "pm5 bwm wifi status", "pm5 bwm ble status",
        "lf search", "lf read", "lf sniff", "lf tune", "lf config",
        "lf em 410x reader", "lf em 410x clone", "lf em 410x sim", "lf em 410x watch",
        "lf hid reader", "lf hid clone", "lf hid sim", "lf hid watch",
        "lf awid reader", "lf awid clone", "lf awid sim",
        "lf indala reader", "lf indala clone", "lf indala sim",
        "lf io reader", "lf io clone", "lf io sim",
        "lf paradox reader", "lf paradox clone", "lf pyramid reader", "lf pyramid clone",
        "lf viking reader", "lf viking clone", "lf fdxb reader", "lf fdxb clone",
        "lf paxton reader", "lf keri reader", "lf hitag info", "lf hitag reader",
        "lf t55xx detect", "lf t55xx info", "lf t55xx dump", "lf t55xx chk", "lf t55xx wipe", "lf t55xx read", "lf t55xx write",
        "hf search", "hf tune", "hf list",
        "hf 14a info", "hf 14a reader", "hf 14a sniff", "hf 14a sim", "hf 14a apdu", "hf 14a list",
        "hf 14b info", "hf 14b reader", "hf 14b sniff",
        "hf 15 info", "hf 15 reader", "hf 15 dump", "hf 15 sniff",
        "hf mf info", "hf mf autopwn", "hf mf chk", "hf mf dump", "hf mf restore", "hf mf cload",
        "hf mf csetuid", "hf mf sim", "hf mf view", "hf mf mad", "hf mf ndefread", "hf mf nested", "hf mf hardnested", "hf mf darkside",
        "hf mfu info", "hf mfu dump", "hf mfu ndefread", "hf mfu sim", "hf mfu restore",
        "hf mfdes info", "hf mfdes lsapp", "hf mfp info", "hf mfp chk",
        "hf iclass info", "hf iclass dump", "hf iclass loclass", "hf iclass sniff",
        "hf felica info", "hf felica reader", "hf legic info", "hf topaz info",
        "emv scan", "piv scan", "hf fido info",
        "mem info", "mem load", "mem dump", "mem wipe", "mem spiffs info", "mem spiffs tree", "mem spiffs dump", "mem spiffs wipe",
        "smart info", "smart reader", "smart list", "smart brute",
        "nfc decode", "nfc type2 read", "nfc mf read",
        "trace list", "trace load", "trace save",
        "data plot", "data rawdemod", "data print", "data save", "data load", "data hex2bin", "data bin2hex",
        "wiegand list", "wiegand decode", "wiegand encode",
        "analyse chksum", "analyse crc", "analyse lrc",
        "script list", "script run"
    )

    override fun ensureInitialized(homeDir: File) {
        homeDir.mkdirs()
        File(homeDir, ".proxmark3").mkdirs()
    }

    override fun open(port: String?, onChunk: (String) -> Unit): Pm3Result {
        connected = port != null
        val banner = if (connected) {
            "\u001B[32m[+]\u001B[0m Connected to Proxmark3 RDV4 (Demo)\n" +
                "[=]  Iceman/master (sample session — no hardware attached)\n"
        } else {
            "\u001B[33m[=]\u001B[0m OFFLINE mode (Demo engine)\n"
        }
        onChunk(banner)
        return Pm3Result(0, banner)
    }

    override fun close() {
        connected = false
    }

    override fun isConnected(): Boolean = connected
    override fun isPm5(): Boolean = false
    override fun hasFlash(): Boolean = connected
    override fun hasSmartcard(): Boolean = connected
    override fun clientVersion(): String = "Iceman/demo"

    override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
        cancelled = false
        val trimmed = command.trim()
        val lower = trimmed.lowercase()
        val response = when {
            lower == "help" || lower == "?" -> buildString {
                appendLine("\u001B[1;36mhelp\u001B[0m             This help")
                appendLine("\u001B[1;36mauto\u001B[0m             Automated detection process for unknown tags")
                appendLine("\u001B[1;36manalyse\u001B[0m          { Analyse utils... }")
                appendLine("\u001B[1;36mdata\u001B[0m             { Plot window / data buffer manipulation... }")
                appendLine("\u001B[1;36memv\u001B[0m              { EMV ISO-14443 / ISO-7816... }")
                appendLine("\u001B[1;36mhf\u001B[0m               { High frequency commands... }")
                appendLine("\u001B[1;36mhw\u001B[0m               { Hardware commands... }")
                appendLine("\u001B[1;36mlf\u001B[0m               { Low frequency commands... }")
                appendLine("\u001B[1;36mmem\u001B[0m              { RDV4 Flash Memory manipulation... }")
                appendLine("\u001B[1;36mnfc\u001B[0m              { NFC commands... }")
                appendLine("\u001B[1;36mpiv\u001B[0m              { PIV commands... }")
                appendLine("\u001B[1;36mpm5\u001B[0m              { Proxmark5 hardware commands... }")
                appendLine("\u001B[1;36mprefs\u001B[0m            { Edit client preferences... }")
                appendLine("\u001B[1;36mscript\u001B[0m           { Scripting commands (Lua / Cmd)... }")
                appendLine("\u001B[1;36msmart\u001B[0m            { RDV4 Smart card ISO-7816 commands... }")
                appendLine("\u001B[1;36mtrace\u001B[0m            { Trace manipulation... }")
                appendLine("\u001B[1;36mwiegand\u001B[0m          { Wiegand format manipulation... }")
            }
            lower.startsWith("hw version") ->
                " [ Proxmark3 ]\n" +
                    "  External flash............ \u001B[32mpresent\u001B[0m\n" +
                    "  Smartcard reader.......... \u001B[32mpresent\u001B[0m\n" +
                    " [ ARM ]\n" +
                    "  OS......... Iceman/master/v4.23346 (demo)\n" +
                    " [ Hardware ]\n" +
                    "  --= uC: AT91SAM7S512 Rev A\n" +
                    "  --= Embedded flash memory 512K bytes ( 62% used )\n" +
                    "  --= Processor Unique ID: 0x270B0A40\n"
            lower.startsWith("hw status") ->
                "\u001B[32m[+]\u001B[0m Memory: BigBuf 40000 bytes, Common area 0x00200000\n" +
                    "[+]  External flash............ present (256 KiB)\n" +
                    "[+]  Smartcard reader.......... present\n" +
                    "[+]  Blue Shark BT Addon: Active (115200 8N1)\n"
            lower.startsWith("hw ping") ->
                "\u001B[32m[+]\u001B[0m Ping successful (32 ms)\n"
            lower.startsWith("hw tune") ->
                "[=] -------- LF Antenna ----------\n" +
                    "\u001B[32m[+]\u001B[0m 125.00 kHz ........... 24.10 V\n" +
                    "\u001B[32m[+]\u001B[0m 134.00 kHz ........... 21.97 V\n" +
                    "\u001B[32m[+]\u001B[0m 126.32 kHz optimal.... 24.58 V\n" +
                    "[=] -------- HF Antenna ----------\n" +
                    "\u001B[32m[+]\u001B[0m 13.56 MHz............. 18.42 V\n"
            lower == "auto" || lower.startsWith("hf search") || lower.startsWith("hf 14a info") ->
                "[=] Checking for known tags (demo)...\n" +
                    "\u001B[32m[+]\u001B[0m  UID: 04 A1 B2 C3\n" +
                    "[+] ATQA: 00 04\n" +
                    "[+]  SAK: 08 [2]\n" +
                    "[+] Prng detection..... weak\n" +
                    "\u001B[32m[+]\u001B[0m Valid ISO 14443-A tag found: MIFARE Classic 1K (demo)\n"
            lower.startsWith("lf search") || lower.startsWith("lf em 410x reader") ->
                "[=] Checking for known LF tags (demo)...\n" +
                    "\u001B[32m[+]\u001B[0m EM 410x ID 0F0368568B\n" +
                    "[+] Optional: lf em 410x clone --id 0F0368568B\n"
            lower.startsWith("lf hid reader") ->
                "\u001B[32m[+]\u001B[0m [H10301  ] HID H10301 26-bit                FC: 101  CN: 4242  parity ( ok )\n" +
                    "[=] raw: 000000000000002004ca2125\n"
            lower.startsWith("lf t55xx detect") ->
                "[=]  Chip type......... T55x7\n" +
                    "[=]  Modulation........ ASK\n" +
                    "[=]  Bit rate.......... 5 - RF/64\n" +
                    "[=]  Password set...... No\n"
            lower.startsWith("hf mf autopwn") ->
                "[=] Running MIFARE Classic autopwn (demo)...\n" +
                    "\u001B[32m[+]\u001B[0m Target: MIFARE Classic 1K (16 sectors)\n" +
                    "[+] Dictionary check: 32/32 keys found (FFFFFFFFFFFF)\n" +
                    "[+] Saved 192 bytes to binary file `hf-mf-04A1B2C3-key.bin`\n" +
                    "\u001B[32m[+]\u001B[0m Saved 1024 bytes to binary file `hf-mf-04A1B2C3-dump.bin`\n" +
                    "[=] Demo: the file names are samples, nothing was saved on this phone\n"
            lower.startsWith("mem info") ->
                "\u001B[32m[+]\u001B[0m RDV4 Flash Memory Information (demo)\n" +
                    "[+]  JEDEC ID: EF 40 12 (Winbond W25Q20CL, 256 KiB)\n"
            lower.startsWith("smart info") ->
                "\u001B[32m[+]\u001B[0m Smartcard module detected (demo)\n" +
                    "[!]  No ISO-7816 SIM/smartcard inserted\n"
            lower.startsWith("wiegand list") ->
                "[=] Built-in Wiegand formats (sample):\n" +
                    "  H10301   HID H10301 26-bit\n" +
                    "  C1k35s   HID Corporate 1000 35-bit\n" +
                    "  C1k48s   HID Corporate 1000 48-bit\n" +
                    "  H10302   HID H10302 37-bit\n" +
                    "  H10304   HID H10304 37-bit\n"
            lower.startsWith("lf read") -> {
                demoSamples = IntArray(4096) { i ->
                    // Simulated Manchester-encoded EM410x ASK waveform (RF/64, 64 samples/bit)
                    val bitIdx = i / 64
                    val halfBit = (i % 64) < 32
                    val bit = ((0xA55A3C96L ushr (bitIdx % 32)) and 1L) == 1L
                    val high = if (bit) halfBit else !halfBit
                    if (high) 96 + (i % 7) - 3 else -92 + (i % 7) - 3
                }
                demoDemodBits = ByteArray(64) { bitIdx ->
                    ((0xA55A3C96L ushr (bitIdx % 32)) and 1L).toByte()
                }
                "[=] Capturing 4096 LF samples into GraphBuffer (demo)...\n" +
                    "\u001B[32m[+]\u001B[0m Done! Open the Waveform Plot or run `data rawdemod --ab`.\n"
            }
            lower.startsWith("trace list") ->
                "[=] Recorded Activity (trace len = 148 bytes)\n" +
                    "      Start |        End | Src | Data (! denotes parity error)                                           | CRC | Annotation\n" +
                    "------------+------------+-----+-------------------------------------------------------------------------+-----+---------------------------\n" +
                    "          0 |        992 | Rdr | 26                                                                      |     | REQA\n" +
                    "       2228 |       4596 | Tag | 04  00                                                                  |     | ATQA\n" +
                    "       7040 |       9472 | Rdr | 93  20                                                                  |     | ANTICOLL\n" +
                    "      10644 |      16468 | Tag | 04  a1  b2  c3  d4                                                      |     | UID 04 A1 B2 C3\n" +
                    "      19072 |      29536 | Rdr | 93  70  04  a1  b2  c3  d4  89  f2                                      |  ok | SELECT_UID\n" +
                    "      30708 |      34260 | Tag | 08  b6  dd                                                              |  ok | SAK (MIFARE Classic 1K)\n" +
                    "      37200 |      42100 | Rdr | 60  00  f5  7b                                                          |  ok | AUTH-A (Block 0)\n" +
                    "      43280 |      48120 | Tag | 11  22  33  44                                                          |     | Nonce (nt)\n"
            lower.startsWith("lf tune") ->
                "[=] Measuring LF antenna at 125.00 kHz (demo)\n" +
                    "[=] 23800 mV / 23 V / 24 Vmax   \r" +
                    "[=] 24120 mV / 24 V / 24 Vmax   \r" +
                    "[=] 24580 mV / 24 V / 24 Vmax   \r\n"
            lower.startsWith("hf tune") ->
                "[=] Measuring HF antenna (demo)\n" +
                    "[=] 17900 mV / 17 V / 18 Vmax   \r" +
                    "[=] 18420 mV / 18 V / 18 Vmax   \r\n"
            lower.startsWith("script list") ->
                "[=] Bundled Lua scripts (demo preview — connect or switch to Offline Engine for full list):\n" +
                    "  hf_mf_uidkeycalc.lua\n" +
                    "  hf_read.lua\n" +
                    "  lf_t55xx_chk.lua\n" +
                    "  ndef_dump.lua\n"
            else ->
                "\u001B[33m[demo]\u001B[0m Executed `$trimmed`\n" +
                    "[=] Connect hardware for full native Iceman execution.\n"
        }
        onChunk(response)
        return Pm3Result(0, response)
    }

    @Volatile private var demoSamples: IntArray = IntArray(0)
    @Volatile private var demoDemodBits: ByteArray = ByteArray(0)

    override fun graph(): Pm3Graph? {
        val samples = demoSamples
        if (samples.isEmpty()) return null
        return Pm3Graph(
            sequence = samples.contentHashCode().toLong(), overlaysOn = false, gridLocked = false,
            samples = samples, overlay = IntArray(0), demod = demoDemodBits, demodStart = 0, demodClock = 64,
            gridX = 64.0, gridY = 0.0, defaultGridX = 64.0, defaultGridY = 0.0, gridOffset = 0.0,
            cursorScale = 1.0, cursorUnit = "", markerA = 0, markerB = 0, markerC = 0, markerD = 0,
            tempMarkers = emptyList()
        )
    }

    override fun cancel() {
        cancelled = true
    }

    override fun sendInput(text: String): Boolean = true

    override fun vocabulary(onlyAvailable: Boolean): List<String> = defaultCommands

    override fun flash(
        port: String,
        imagePaths: List<String>,
        unlockBootloader: Boolean,
        force: Boolean,
        onChunk: (String) -> Unit
    ): Pm3Result {
        val msg = "\u001B[33m[!]\u001B[0m Firmware flashing is disabled in Demo mode.\n"
        onChunk(msg)
        return Pm3Result(-1, msg, "Demo mode cannot flash hardware.")
    }
}
