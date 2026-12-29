package dev.proxmark.pocket.tools

import dev.proxmark.pocket.commands.FileKind

/** Families used only to group the Host Tools screen's list; mirrors native/build.py's tools/ layout. */
enum class HostToolFamily(val title: String) {
    MIFARE_CLASSIC("MIFARE Classic key recovery"),
    MIFARE_OTHER("MIFARE Ultralight / DESFire brute-force"),
    CRYPTORF("CryptoRF"),
    HITAG2("Hitag2"),
    HELPERS("Programs the scripts use")
}

data class HostToolParam(
    val id: String,
    val label: String,
    val placeholder: String = "",
    val required: Boolean = true,
    /** Splits the field's text on whitespace into several argv tokens, for a trailing `[x...]` in the real usage line. */
    val multiToken: Boolean = false,
    /** A literal argv token (e.g. "-u") emitted right before the field's value, for a getopt-style tool. */
    val flag: String? = null
) {
    val isHex: Boolean get() = "hex" in placeholder
    /** How many digits the tool insists on, or null when it takes any number. */
    val exactDigits: Int? get() = when {
        "8 hex digits" in placeholder -> 8
        "12 hex chars, for debugging" in placeholder -> 12
        else -> null
    }

    /** The kind of file the field names, so it can be chosen, or null when it takes no file. */
    val fileKind: FileKind? get() = when {
        ".dic" in placeholder -> FileKind.KEY
        placeholder == "path" || placeholder.startsWith("path,") -> FileKind.ANY
        else -> null
    }

    /** [raw] without the spaces or colons hex is often written with: the tools stop at the first. */
    fun packed(raw: String): String =
        if (isHex && !multiToken) raw.filterNot { it.isWhitespace() || it == ':' } else raw
}

/**
 * One bundled native host tool (built by native/build.py's `_tools()`, run as `lib<binary>.so`
 * through [dev.proxmark.pocket.nativebridge.Pm3Engine.runTool]). [usage] is always the tool's own
 * real syntax line; [params] gives it labelled fields built from that usage when the argument
 * count is fixed. Tools whose exact argv shape is variadic, or that this app could not safely
 * re-confirm, fall back to one freeform "Arguments" field ([freeform]) instead of guessed fields.
 */
data class HostTool(
    val binary: String,
    val family: HostToolFamily,
    val title: String,
    val summary: String,
    val usage: String,
    val params: List<HostToolParam> = emptyList(),
    val notes: String? = null,
    /** What running it costs, asked about before it starts. */
    val runWarning: String? = null,
    /** A freeform tool that must not be started empty, such as a shell, which would wait for input. */
    val needsArguments: Boolean = false
) {
    val freeform: Boolean get() = params.isEmpty()

    fun missingRequired(values: Map<String, String>): Boolean =
        if (freeform) needsArguments && values["args"].isNullOrBlank()
        else params.any { it.required && values[it.id].isNullOrBlank() }

    /** Hex fields holding something else, which the tool would read as a shorter or different number. */
    fun problems(values: Map<String, String>): List<String> = params.filter { it.isHex }.mapNotNull { p ->
        val value = p.packed(values[p.id].orEmpty().trim())
        val words = if (p.multiToken) value.split(Regex("\\s+")) else listOf(value)
        val wrong = value.isNotEmpty() && words.any { word ->
            val digits = word.removePrefix("0x").removePrefix("0X")
            digits.isEmpty() || digits.any { it !in "0123456789abcdefABCDEF" }
        }
        val digits = p.exactDigits
        when {
            wrong -> "${p.label} takes hex digits only (0-9, A-F)"
            digits != null && value.isNotEmpty() && value.removePrefix("0x").removePrefix("0X").length != digits ->
                "${p.label} takes exactly $digits hex digits"
            else -> null
        }
    }

    /**
     * Builds the argv for `runTool`: ordered field values for a fixed-shape tool (dropping a
     * blank trailing optional field, since every optional argument here is last in its usage),
     * or the freeform field split on whitespace.
     */
    fun buildArgs(values: Map<String, String>): List<String> {
        if (freeform) {
            return values["args"].orEmpty().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        }
        val tokens = mutableListOf<String>()
        for (param in params) {
            val raw = param.packed(values[param.id].orEmpty().trim())
            if (raw.isEmpty()) {
                if (param.required) break else continue
            }
            param.flag?.let { tokens += it }
            if (param.multiToken) tokens += raw.split(Regex("\\s+")).filter { it.isNotEmpty() } else tokens += raw
        }
        return tokens
    }
}

/**
 * Every tool name native/build.py's `_tools()` can bundle, with real usage lines read from the
 * patched upstream sources (`app/build/pm3-host/src/tools/...`). [forBinary] always returns a
 * usable entry, including for a name this catalog does not recognise, so a future bundled tool
 * is never silently missing from the Host Tools screen.
 */
object HostToolCatalog {
    private fun hex(label: String) = HostToolParam(label.lowercase().replace(' ', '_'), label, "hex")

    val known: List<HostTool> = listOf(
        HostTool(
            binary = "mfkey32",
            family = HostToolFamily.MIFARE_CLASSIC,
            title = "mfkey32",
            summary = "Recovers a MIFARE Classic key from two reader authentications sniffed against the same tag nonce (32-bit keystream attack).",
            usage = "mfkey32 <uid> <nt> <{nr}_0> <{ar}_0> <{nr}_1> <{ar}_1>",
            params = listOf(
                hex("uid"), hex("nt"), hex("nr_0"), hex("ar_0"), hex("nr_1"), hex("ar_1")
            )
        ),
        HostTool(
            binary = "mfkey32v2",
            family = HostToolFamily.MIFARE_CLASSIC,
            title = "mfkey32v2 (Moebius)",
            summary = "Like mfkey32, but for two authentications sniffed against two different tag nonces.",
            usage = "mfkey32v2 <uid> <nt_0> <{nr}_0> <{ar}_0> <nt_1> <{nr}_1> <{ar}_1>",
            params = listOf(
                hex("uid"), hex("nt_0"), hex("nr_0"), hex("ar_0"), hex("nt_1"), hex("nr_1"), hex("ar_1")
            )
        ),
        HostTool(
            binary = "mfkey32nested",
            family = HostToolFamily.MIFARE_CLASSIC,
            title = "mfkey32nested (known nT)",
            summary = "32-bit keystream recovery for the \"known nT\" scenario, where the tag nonce is known in clear as well as encrypted.",
            usage = "mfkey32nested <uid> <nt> <{nt}> <{nr}> <{ar}>",
            params = listOf(hex("uid"), hex("nt"), HostToolParam("nt_enc", "{nt} (encrypted)", "hex"), hex("nr"), hex("ar"))
        ),
        HostTool(
            binary = "mfkey64",
            family = HostToolFamily.MIFARE_CLASSIC,
            title = "mfkey64",
            summary = "Recovers a key from one complete sniffed authentication (reader and tag responses both present).",
            usage = "mfkey64 <uid> <nt> <{nr}> <{ar}> <{at}> [<enc_cmd>...]",
            params = listOf(
                hex("uid"), hex("nt"), hex("nr"), hex("ar"), hex("at"),
                HostToolParam("enc", "Encrypted comm blocks (optional)", "hex, space-separated", required = false, multiToken = true)
            ),
            notes = "Optional trailing hex blocks decrypt the rest of that session's traffic."
        ),
        HostTool(
            binary = "mf_nonce_brute",
            family = HostToolFamily.MIFARE_CLASSIC,
            title = "mf_nonce_brute",
            summary = "Multi-threaded nonce+key brute force from a single authentication attempt, even with a parity-corrupted nonce.",
            usage = "mf_nonce_brute <uid> <{nt}> <nt_par_err> <{nr}> <{ar}> <ar_par_err> <{at}> <at_par_err> [<{next_cmd}>]",
            params = listOf(
                hex("uid"), hex("nt"),
                HostToolParam("nt_par_err", "nt parity errors", "4 bits, e.g. 1011, or clear"),
                hex("nr"), hex("ar"),
                HostToolParam("ar_par_err", "ar parity errors", "4 bits, e.g. 1011"),
                hex("at"),
                HostToolParam("at_par_err", "at parity errors", "4 bits, e.g. 1011"),
                HostToolParam("next_cmd", "Next encrypted command (optional)", "hex", required = false)
            ),
            notes = "Use \"clear\" for nt_par_err when the nonce was sniffed unencrypted."
        ),
        HostTool(
            binary = "mf_trace_brute",
            family = HostToolFamily.MIFARE_CLASSIC,
            title = "mf_trace_brute",
            summary = "Recovers the rest of a key from its last 4 known bytes plus one sniffed authentication and the encrypted command right after it.",
            usage = "mf_trace_brute <uid> <partial key> <{nt}> <{nr}> <{next_cmd + 18 bytes}>",
            params = listOf(
                hex("uid"),
                HostToolParam("partial_key", "Partial key (last 4 bytes)", "8 hex chars"),
                hex("nt"), hex("nr"),
                HostToolParam("next_cmd", "Next command + 18 bytes", "hex")
            ),
            notes = "All five arguments are required: the tool reads the fifth one unconditionally and crashes without it."
        ),
        HostTool(
            binary = "nonce2key",
            family = HostToolFamily.MIFARE_CLASSIC,
            title = "nonce2key",
            summary = "Single-shot key recovery from a uid/nonce/parity/keystream quartet (no multi-threading).",
            usage = "nonce2key <uid> <nt> <par> <ks>",
            params = listOf(hex("uid"), hex("nt"), HostToolParam("par", "par", "16 hex chars"), HostToolParam("ks", "ks", "16 hex chars"))
        ),
        HostTool(
            binary = "staticnested_1nt",
            family = HostToolFamily.MIFARE_CLASSIC,
            title = "staticnested_1nt",
            summary = "Static-nested key recovery for one sector from a single sniffed nested-authentication nonce.",
            usage = "staticnested_1nt <uid:hex> <sector:dec> <nt:hex> <nt_enc:hex> <nt_par_err:bin>",
            params = listOf(
                hex("uid"), HostToolParam("sector", "sector", "decimal"), hex("nt"),
                HostToolParam("nt_enc", "nt_enc", "hex"), HostToolParam("nt_par_err", "nt_par_err", "binary, e.g. 0110")
            ),
            notes = "Writes a candidate-key dictionary file in the working directory."
        ),
        HostTool(
            binary = "staticnested_2nt",
            family = HostToolFamily.MIFARE_CLASSIC,
            title = "staticnested_2nt",
            summary = "Static-nested key recovery from two Proxmark3/Chameleon-Ultra-style nonce+keystream pairs.",
            usage = "staticnested_2nt <uid> <nt1> <ks1> <nt2> <ks2>",
            params = listOf(hex("uid"), hex("nt1"), HostToolParam("ks1", "ks1", "hex"), hex("nt2"), HostToolParam("ks2", "ks2", "hex"))
        ),
        HostTool(
            binary = "staticnested_0nt",
            family = HostToolFamily.MIFARE_CLASSIC,
            title = "staticnested_0nt",
            summary = "Static-nested key recovery across many sniffed nonces with no known plaintext nonce.",
            usage = "staticnested_0nt <uid1> <nt_enc1> <nt_par_err1> [<uid2|.> <nt_enc2> <nt_par_err2> ...]",
            notes = "Needs at least 2 nonce sets (\".\" repeats the previous uid); writes keys.dic in the working directory."
        ),
        HostTool(
            binary = "staticnested_2x1nt_rf08s",
            family = HostToolFamily.MIFARE_CLASSIC,
            title = "staticnested_2x1nt_rf08s",
            summary = "Filters two staticnested_1nt candidate-key dictionaries against each other to find the real key.",
            usage = "staticnested_2x1nt_rf08s keys_<uid:08x>_<sector:02>_<nt1:08x>.dic keys_<uid:08x>_<sector:02>_<nt2:08x>.dic",
            params = listOf(
                HostToolParam("dict1", "First .dic file", "keys_xxxxxxxx_00_xxxxxxxx.dic"),
                HostToolParam("dict2", "Second .dic file", "keys_xxxxxxxx_00_xxxxxxxx.dic")
            )
        ),
        HostTool(
            binary = "staticnested_2x1nt_rf08s_1key",
            family = HostToolFamily.MIFARE_CLASSIC,
            title = "staticnested_2x1nt_rf08s_1key",
            summary = "Filters one candidate-key dictionary against an already-known key and nonce from another sector.",
            usage = "staticnested_2x1nt_rf08s_1key <nt1:08x> <key1:012x> keys_<uid:08x>_<sector:02>_<nt2:08x>.dic",
            params = listOf(
                hex("nt1"), HostToolParam("key1", "key1", "12 hex chars"),
                HostToolParam("dict2", ".dic file", "keys_xxxxxxxx_00_xxxxxxxx.dic")
            )
        ),
        HostTool(
            binary = "mfd_aes_brute",
            family = HostToolFamily.MIFARE_OTHER,
            title = "mfd_aes_brute",
            summary = "Recovers a MIFARE DESFire AES key generated from a Unix timestamp seed (Telenot-style access systems), by searching forward in time from a starting timestamp.",
            usage = "mfd_aes_brute <unix timestamp> <16 byte tag challenge> <32 byte reader response+challenge>",
            params = listOf(
                HostToolParam("timestamp", "Earliest Unix timestamp to try", "decimal"),
                HostToolParam("tag_challenge", "Tag challenge", "16 bytes, 32 hex chars"),
                HostToolParam("reader_challenge", "Reader response + challenge", "32 bytes, 64 hex chars")
            ),
            notes = "Multi-threaded; searches forward from the given timestamp for the moment the key was generated."
        ),
        HostTool(
            binary = "brute_key",
            family = HostToolFamily.MIFARE_OTHER,
            title = "brute_key",
            summary = "Single-threaded variant of mfd_aes_brute for the same Unix-timestamp-seeded DESFire AES key recovery.",
            usage = "brute_key <unix timestamp> <16 byte tag challenge> <32 byte lock challenge>",
            params = listOf(
                HostToolParam("timestamp", "Earliest Unix timestamp to try", "decimal"),
                HostToolParam("tag_challenge", "Tag challenge", "16 bytes, 32 hex chars"),
                HostToolParam("lock_challenge", "Lock response + challenge", "32 bytes, 64 hex chars")
            )
        ),
        HostTool(
            binary = "mfd_multi_brute",
            family = HostToolFamily.MIFARE_OTHER,
            title = "mfd_multi_brute",
            summary = "Multi-crypto, multi-generator variant of mfd_aes_brute: brute-forces a DES/2TDEA/3TDEA/AES key seeded from a Unix timestamp through one of several LCG random generators.",
            usage = "mfd_multi_brute <crypto algo> <generator> <unix timestamp> <tag challenge> <reader response+challenge>",
            params = listOf(
                HostToolParam("algo", "Crypto algo", "DES, 2TDEA, 3TDEA or AES"),
                HostToolParam("generator", "LCG generator", "0-5"),
                HostToolParam("timestamp", "Earliest Unix timestamp to try", "decimal"),
                HostToolParam("tag_challenge", "Tag challenge", "hex; 16 bytes for DES/2TDEA, 32 for 3TDEA/AES"),
                HostToolParam("reader_challenge", "Reader response + challenge", "hex; 32 bytes for DES/2TDEA, 64 for 3TDEA/AES")
            ),
            notes = "The algo must be DES, 2TDEA, 3TDEA or AES (the tool's own banner says 2KDES/3KDES, but only 2TDEA/3TDEA are accepted)."
        ),
        HostTool(
            binary = "mfulc_des_brute",
            family = HostToolFamily.MIFARE_OTHER,
            title = "mfulc_des_brute",
            summary = "Recovers a MIFARE Ultralight-C 3DES key from a counterfeit-card capture or a sniffed reader authentication, by brute-forcing the key's lower bytes against a known base key.",
            usage = "mfulc_des_brute -c|-r <ciphertext 1> <ciphertext 2> <3DES base key> <key segment> <threads>",
            params = listOf(
                HostToolParam("mode", "Mode", "-c (counterfeit key) or -r (reader nonce)"),
                HostToolParam("ct1", "Ciphertext 1 (hex)", "8 hex chars \u2014 -c: null-key ERndB  \u00b7  -r: ERndB"),
                HostToolParam("ct2", "Ciphertext 2 (hex)", "-c: target-key ERndB  \u00b7  -r: ERndA\u2016ERndB'"),
                HostToolParam("basekey", "3DES base key", "32 hex chars"),
                HostToolParam("segment", "Key segment", "1-4"),
                HostToolParam("threads", "Thread count", "e.g. 4")
            ),
            notes = "-c compares two ERndB values (null key vs. the card's real key); -r uses one sniffed reader authentication instead."
        ),
        HostTool(
            binary = "cm",
            family = HostToolFamily.CRYPTORF,
            title = "cm",
            summary = "CryptoMemory authentication simulator: from a known secret seed, computes the main and session challenge/response values (a protocol reference tool, not a key-recovery attack).",
            usage = "cm <Gc> <Ci> <Q> <Q(s)>",
            params = listOf(
                HostToolParam("gc", "Gc (secret seed)", "16 hex chars"),
                HostToolParam("ci", "Ci (card random)", "16 hex chars"),
                HostToolParam("q", "Q (reader random)", "16 hex chars"),
                HostToolParam("qs", "Q(s) (session reader random)", "16 hex chars")
            )
        ),
        HostTool(
            binary = "sm",
            family = HostToolFamily.CRYPTORF,
            title = "sm",
            summary = "SecureMemory authentication simulator: from a known secret seed, computes the challenge/response and keystream for one authentication (a protocol reference tool, not a key-recovery attack).",
            usage = "sm <Gc> <Ci> <Q>",
            params = listOf(
                HostToolParam("gc", "Gc (secret seed)", "16 hex chars"),
                HostToolParam("ci", "Ci (card random)", "16 hex chars"),
                HostToolParam("q", "Q (reader random)", "16 hex chars")
            )
        ),
        HostTool(
            binary = "sma",
            family = HostToolFamily.CRYPTORF,
            title = "sma",
            summary = "SecureMemory key recovery: finds the secret seed Gc from one real Ci/Q/Ch/Ci+1 authentication.",
            usage = "sma simulate\nsma <Ci> <Q> <Ch> <Ci+1>",
            notes = "Freeform because the argument count is either 1 (the word \"simulate\", which self-tests with random values) or 4 real hex values; type one of those shapes below."
        ),
        HostTool(
            binary = "sma_multi",
            family = HostToolFamily.CRYPTORF,
            title = "sma_multi",
            summary = "Multi-threaded variant of sma.",
            usage = "sma_multi simulate\nsma_multi <Ci> <Q> <Ch> <Ci+1>",
            notes = "Freeform because the argument count is either 1 (the word \"simulate\", which self-tests with random values) or 4 real hex values; type one of those shapes below."
        ),
        HostTool(
            binary = "ht2crack2buildtable",
            family = HostToolFamily.HITAG2,
            title = "ht2crack2buildtable",
            summary = "Hitag2 key recovery (crack2 method): builds the precomputed rainbow-style table under table/ and sorted/ in the working directory.",
            usage = "ht2crack2buildtable",
            runWarning = "This needs about 13 GB of memory and 1.5 TB of free storage, far more than a phone has. " +
                "It would fill the phone's storage before Android stops it.",
            notes = "Needs roughly 1.5 TB of free storage and about a day to finish \u2014 not practical on a phone. Build it on a desktop and copy only the finished sorted/ folder into the workspace to use with ht2crack2search."
        ),
        HostTool(
            binary = "ht2crack2search",
            family = HostToolFamily.HITAG2,
            title = "ht2crack2search",
            summary = "Hitag2 key recovery (crack2 method): looks up one captured keystream file in the precomputed table from ht2crack2buildtable.",
            usage = "ht2crack2search <rngdatafile> <UID> <nR>",
            params = listOf(
                HostToolParam("rngdatafile", "Keystream data file", "path"),
                HostToolParam("uid", "UID", "8 hex digits"),
                HostToolParam("nr", "nR", "8 hex digits")
            ),
            notes = "Needs the sorted/ table from ht2crack2buildtable in the working directory. The table is too large to " +
                "build or import on a phone."
        ),
        HostTool(
            binary = "ht2crack2gentest",
            family = HostToolFamily.HITAG2,
            title = "ht2crack2gentest",
            summary = "Hitag2 key recovery (crack2 method): writes synthetic keystream test files for ht2crack2search, for trying the method without a real capture.",
            usage = "ht2crack2gentest <number>",
            params = listOf(HostToolParam("number", "Number of test files", "decimal"))
        ),
        HostTool(
            binary = "ht2crack2search_multi",
            family = HostToolFamily.HITAG2,
            title = "ht2crack2search_multi",
            summary = "Multi-threaded variant of ht2crack2search.",
            usage = "ht2crack2search_multi <rngdatafile> <UID> <nR>",
            params = listOf(
                HostToolParam("rngdatafile", "Keystream data file", "path"),
                HostToolParam("uid", "UID", "8 hex digits"),
                HostToolParam("nr", "nR", "8 hex digits")
            ),
            notes = "Needs the sorted/ table from ht2crack2buildtable in the working directory. The table is too large to " +
                "build or import on a phone."
        ),
        HostTool(
            binary = "ht2crack3",
            family = HostToolFamily.HITAG2,
            title = "ht2crack3",
            summary = "Hitag2 key recovery (crack3 method): recovers a key from a file of captured nR/aR pairs.",
            usage = "ht2crack3 <uid> <nRaRfile>",
            params = listOf(
                HostToolParam("uid", "UID", "8 hex digits"),
                HostToolParam("nrarfile", "nR/aR pairs file", "path, one \"nR aR\" pair per line")
            ),
            notes = "A few dozen pairs is enough; more pairs finish faster."
        ),
        HostTool(
            binary = "ht2crack3test",
            family = HostToolFamily.HITAG2,
            title = "ht2crack3test",
            summary = "Hitag2 key recovery (crack3 method): checks a file of nR/aR pairs against an already-known key and UID, for validating a capture or test file before running ht2crack3.",
            usage = "ht2crack3test <nRaRfile> <KEY> <UID>",
            params = listOf(
                HostToolParam("nrarfile", "nR/aR pairs file", "path, one \"nR aR\" pair per line"),
                HostToolParam("key", "Known key", "12 hex chars"),
                HostToolParam("uid", "UID", "8 hex digits")
            )
        ),
        HostTool(
            binary = "ht2crack4",
            family = HostToolFamily.HITAG2,
            title = "ht2crack4",
            summary = "Hitag2 key recovery (crack4 method): a fast correlation attack using 4-16 captured nR/aR pairs.",
            usage = "ht2crack4 -u <UID> -n <nRaR pairs file> [-N count] [-t tablesize] [-T test key]",
            params = listOf(
                HostToolParam("uid", "UID", "8 hex digits", flag = "-u"),
                HostToolParam("noncefile", "nR/aR pairs file", "path, one \"nR aR\" pair per line", flag = "-n"),
                HostToolParam("count", "Pairs to use", "optional, default 32", required = false, flag = "-N"),
                HostToolParam("tablesize", "Table size", "optional, default 800000", required = false, flag = "-t"),
                HostToolParam("testkey", "Known test key", "optional, 12 hex chars, for debugging", required = false, flag = "-T")
            ),
            notes = "Success is probabilistic \u2014 if it fails, capture a fresh set of pairs and try again."
        ),
        HostTool(
            binary = "ht2crack5",
            family = HostToolFamily.HITAG2,
            title = "ht2crack5",
            summary = "Hitag2 key recovery (crack5 method): a bitsliced brute force using two captured nR/aR pairs.",
            usage = "ht2crack5 <UID> <nR1> <aR1> <nR2> <aR2>",
            params = listOf(
                HostToolParam("uid", "UID", "8 hex digits"),
                HostToolParam("nr1", "nR1", "8 hex digits"), HostToolParam("ar1", "aR1", "hex"),
                HostToolParam("nr2", "nR2", "8 hex digits"), HostToolParam("ar2", "aR2", "hex")
            )
        )
    )

    /** A tool this app could not safely pin exact arguments for: freeform entry, run with no
     *  arguments first to see its own usage banner (every tool in this bundle prints one). */
    private fun generic(binary: String, family: HostToolFamily, summary: String) = HostTool(
        binary = binary,
        family = family,
        title = binary,
        summary = summary,
        usage = "Run with no arguments to see $binary's own usage/syntax line.",
        notes = "This app does not pin exact flags for $binary; type raw arguments below, same as at a command line."
    )

    /** Not recovery tools of their own: interpreters and OCR that bundled scripts start. */
    private val helpers = mapOf(
        "awk" to "Text processing, used by some scripts.",
        "bash" to "Shell, used by some scripts. It takes a script file here; there is no prompt to type into.",
        "tesseract" to "Reads text from pictures, used by some scripts."
    )

    private val byBinary = known.associateBy { it.binary }

    /** Looks up a tool by its bundled binary name, from [Pm3Engine.toolNames] or [Pm3Launcher].
     *  Always returns something runnable, even for a name this catalog has never seen. */
    fun forBinary(name: String): HostTool = byBinary[name]
        ?: helpers[name]?.let { generic(name, HostToolFamily.HELPERS, it).copy(needsArguments = true) }
        ?: generic(name, HostToolFamily.MIFARE_OTHER, "Bundled native helper tool.")
}
