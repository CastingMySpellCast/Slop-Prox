package dev.proxmark.pocket.tools

/** Families used only to group the Host Tools screen's list; mirrors native/build.py's tools/ layout. */
enum class HostToolFamily(val title: String) {
    MIFARE_CLASSIC("MIFARE Classic key recovery"),
    MIFARE_OTHER("MIFARE Ultralight / DESFire brute-force"),
    CRYPTORF("CryptoRF"),
    HITAG2("Hitag2")
}

data class HostToolParam(
    val id: String,
    val label: String,
    val placeholder: String = "",
    val required: Boolean = true,
    /** Splits the field's text on whitespace into several argv tokens, for a trailing `[x...]` in the real usage line. */
    val multiToken: Boolean = false
)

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
    val notes: String? = null
) {
    val freeform: Boolean get() = params.isEmpty()

    fun missingRequired(values: Map<String, String>): Boolean =
        !freeform && params.any { it.required && values[it.id].isNullOrBlank() }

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
            val raw = values[param.id].orEmpty().trim()
            if (raw.isEmpty()) {
                if (param.required) break else continue
            }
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
            summary = "Recovers the rest of a key from a partially known key plus one sniffed authentication from a trace.",
            usage = "mf_trace_brute <uid> <partial key> <{nt}> <{nr}> [<{next_cmd + 18 bytes}>]",
            params = listOf(
                hex("uid"),
                HostToolParam("partial_key", "Partial key", "hex, unknown nibbles as _ or ."),
                hex("nt"), hex("nr"),
                HostToolParam("next_cmd", "Next command + 18 bytes (optional)", "hex", required = false)
            )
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
        generic("mfd_aes_brute", HostToolFamily.MIFARE_OTHER, "AES key brute-force helper for MIFARE Ultralight/NTAG-AES tags."),
        generic("mfd_multi_brute", HostToolFamily.MIFARE_OTHER, "Runs the mfd_aes_brute family's AES brute-force against multiple keys or targets at once."),
        generic("brute_key", HostToolFamily.MIFARE_OTHER, "Generic AES/DES key brute-force helper bundled alongside mfd_aes_brute."),
        generic("mfulc_des_brute", HostToolFamily.MIFARE_OTHER, "Brute-forces a MIFARE Ultralight C 3DES key."),
        generic("cm", HostToolFamily.CRYPTORF, "CryptoRF key-recovery helper (cm method)."),
        generic("sm", HostToolFamily.CRYPTORF, "CryptoRF key-recovery helper (sm method)."),
        generic("sma", HostToolFamily.CRYPTORF, "CryptoRF key-recovery helper (sma method)."),
        generic("sma_multi", HostToolFamily.CRYPTORF, "CryptoRF key-recovery helper (sma method) against multiple targets at once."),
        generic("ht2crack2buildtable", HostToolFamily.HITAG2, "Hitag2 key recovery (crack2 method): builds a precomputed table from sniffed nonces."),
        generic("ht2crack2search", HostToolFamily.HITAG2, "Hitag2 key recovery (crack2 method): searches a table built by ht2crack2buildtable."),
        generic("ht2crack2gentest", HostToolFamily.HITAG2, "Hitag2 key recovery (crack2 method): generates test data for the crack2 table/search pair."),
        generic("ht2crack2search_multi", HostToolFamily.HITAG2, "Hitag2 key recovery (crack2 method): searches a crack2 table against multiple captures at once."),
        generic("ht2crack3", HostToolFamily.HITAG2, "Hitag2 key recovery (crack3 method)."),
        generic("ht2crack3test", HostToolFamily.HITAG2, "Hitag2 key recovery (crack3 method): self-test / test-vector generator."),
        generic("ht2crack4", HostToolFamily.HITAG2, "Hitag2 key recovery (crack4 method)."),
        generic("ht2crack5", HostToolFamily.HITAG2, "Hitag2 key recovery (crack5 method).")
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

    private val byBinary = known.associateBy { it.binary }

    /** Looks up a tool by its bundled binary name, from [Pm3Engine.toolNames] or [Pm3Launcher].
     *  Always returns something runnable, even for a name this catalog has never seen. */
    fun forBinary(name: String): HostTool = byBinary[name] ?: generic(name, HostToolFamily.MIFARE_OTHER, "Bundled native helper tool.")
}
