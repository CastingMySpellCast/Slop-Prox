package dev.proxmark.pocket.tools

import android.content.SharedPreferences
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent user-saved tag/credential record for the Tag Wallet.
 * Holds everything needed to jump straight back into Clone, Emulate, or Dump Inspect
 * across app restarts without re-scanning the original card.
 */
data class SavedTag(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val notes: String = "",
    val family: TagFamily,
    val frequency: TagFrequency,
    val title: String,
    val summaryBadge: String,
    val uidOrId: String,
    val fields: List<Pair<String, String>> = emptyList(),
    val mifareSizeFlag: String? = null,
    val prngStrength: String? = null,
    val cloneCommand: String? = null,
    val simCommand: String? = null,
    val rawHex: String? = null,
    val dumpFile: String? = null,
    val keyFile: String? = null,
    val savedAt: Long = System.currentTimeMillis(),
    val demo: Boolean = false,
    val readCommand: String? = null,
    val infoCommand: String? = null,
    val cloneTarget: String = "T5577",
    val magicType: MagicCardType? = null,
    val passwordLocked: Boolean = false,
    val t55xxPassword: String? = null
) {
    fun toDetectedTag(): DetectedTag = DetectedTag(
        family = family,
        frequency = frequency,
        title = title,
        summaryBadge = summaryBadge,
        uidOrId = uidOrId,
        fields = fields,
        mifareSizeFlag = mifareSizeFlag,
        prngStrength = prngStrength,
        cloneCommand = cloneCommand,
        simCommand = simCommand,
        rawHex = rawHex,
        readCommand = readCommand,
        infoCommand = infoCommand,
        cloneTarget = cloneTarget,
        magicType = magicType,
        passwordLocked = passwordLocked,
        t55xxPassword = t55xxPassword
    )

    fun toWorkflowContext(currentCapabilities: DeviceCapabilities): WorkflowContext {
        val detected = toDetectedTag()
        return WorkflowContext(
            detectedTag = detected,
            lastCloneableLfTag = if (detected.cloneCommand != null && detected.frequency != TagFrequency.HF_13_56) detected else null,
            lastDumpFile = dumpFile,
            lastKeyFile = keyFile,
            // a blank scanned next is offered this card's dump
            lastHfDump = dumpFile?.takeIf {
                family == TagFamily.MIFARE_CLASSIC || family == TagFamily.NTAG_ULTRALIGHT
            }?.let { HfDumpArtifact(family, title, uidOrId, it, keyFile, mifareSizeFlag) },
            capabilities = currentCapabilities
        )
    }

    companion object {
        fun fromWorkflow(
            ctx: WorkflowContext,
            label: String,
            notes: String = "",
            demo: Boolean = false
        ): SavedTag? {
            // a tag that was not read has nothing to keep
            val tag = ctx.detectedTag?.takeUnless { it.uidOrId == TagParser.T55XX_UNREAD } ?: return null
            val cleanLabel = label.trim().ifEmpty { "${tag.title} (${tag.uidOrId})" }
            return SavedTag(
                label = cleanLabel,
                notes = notes.trim(),
                family = tag.family,
                frequency = tag.frequency,
                title = tag.title,
                summaryBadge = tag.summaryBadge,
                uidOrId = tag.uidOrId,
                fields = tag.fields,
                mifareSizeFlag = tag.mifareSizeFlag,
                prngStrength = tag.prngStrength,
                cloneCommand = tag.cloneCommand,
                simCommand = tag.simCommand,
                rawHex = tag.rawHex,
                dumpFile = ctx.lastDumpFile,
                keyFile = ctx.lastKeyFile,
                demo = demo,
                readCommand = tag.readCommand,
                infoCommand = tag.infoCommand,
                cloneTarget = tag.cloneTarget,
                magicType = tag.magicType,
                passwordLocked = tag.passwordLocked,
                t55xxPassword = tag.t55xxPassword
            )
        }
    }
}

/**
 * Private SharedPreferences persistence for real hardware SavedTags.
 * Demo-mode saves are never persisted to disk so sample data stays separate from real captures.
 */
class TagWalletStore(private val prefs: SharedPreferences) {
    fun load(): List<SavedTag> = runCatching {
        val raw = prefs.getString(KEY_WALLET, "[]") ?: "[]"
        val arr = JSONArray(raw)
        buildList {
            for (i in 0 until arr.length()) {
                parseItem(arr.optJSONObject(i) ?: continue)?.let { add(it) }
            }
        }
    }.getOrDefault(emptyList())

    /**
     * Writes the whole wallet. Nothing is dropped to make room, and what this version cannot read is kept: an
     * entry it does not understand stays in the list, and an unreadable store is set aside before being replaced.
     */
    fun save(tags: List<SavedTag>) {
        val stored = prefs.getString(KEY_WALLET, null)
        val previous = stored?.let { runCatching { JSONArray(it) }.getOrNull() }
        val arr = JSONArray()
        var unwritable = false
        tags.filterNot { it.demo }.forEach { tag ->
            arr.put(JSONObject().apply {
                put("id", tag.id)
                put("label", tag.label)
                put("notes", tag.notes)
                put("family", tag.family.name)
                put("frequency", tag.frequency.name)
                put("title", tag.title)
                put("summaryBadge", tag.summaryBadge)
                put("uidOrId", tag.uidOrId)
                put("fields", JSONArray(tag.fields.map { listOf(it.first, it.second) }))
                tag.mifareSizeFlag?.let { put("mifareSizeFlag", it) }
                tag.prngStrength?.let { put("prngStrength", it) }
                tag.cloneCommand?.let { put("cloneCommand", it) }
                tag.simCommand?.let { put("simCommand", it) }
                tag.rawHex?.let { put("rawHex", it) }
                tag.dumpFile?.let { put("dumpFile", it) }
                tag.keyFile?.let { put("keyFile", it) }
                put("savedAt", tag.savedAt)
                tag.readCommand?.let { put("readCommand", it) }
                tag.infoCommand?.let { put("infoCommand", it) }
                put("cloneTarget", tag.cloneTarget)
                tag.magicType?.let { put("magicType", it.name) }
                put("passwordLocked", tag.passwordLocked)
                tag.t55xxPassword?.let { put("t55xxPassword", it) }
            })
        }
        if (previous != null) {
            for (i in 0 until previous.length()) {
                val item = previous.get(i)
                if (item is JSONObject && parseItem(item) != null) continue
                // org.json reads a number such as 1e999 but cannot write it, and would write nothing at all
                if (JSONArray().put(item).toString() as String? != null) arr.put(item) else unwritable = true
            }
        }
        val editor = prefs.edit()
        if (stored != null && (previous == null || unwritable)) editor.putString(KEY_UNREADABLE, stored)
        editor.putString(KEY_WALLET, arr.toString()).apply()
    }

    private fun parseItem(obj: JSONObject): SavedTag? = runCatching {
        val fieldsArr = obj.optJSONArray("fields")
        val fields = if (fieldsArr != null) {
            List(fieldsArr.length()) { idx ->
                val pair = fieldsArr.getJSONArray(idx)
                pair.getString(0) to pair.getString(1)
            }
        } else emptyList()
        SavedTag(
            id = obj.getString("id"),
            label = obj.getString("label"),
            notes = obj.optString("notes", ""),
            family = TagFamily.valueOf(obj.getString("family")),
            frequency = TagFrequency.valueOf(obj.getString("frequency")),
            title = obj.getString("title"),
            summaryBadge = obj.getString("summaryBadge"),
            uidOrId = obj.getString("uidOrId"),
            fields = fields,
            mifareSizeFlag = obj.optString("mifareSizeFlag").takeIf { it.isNotEmpty() },
            prngStrength = obj.optString("prngStrength").takeIf { it.isNotEmpty() },
            cloneCommand = obj.optString("cloneCommand").takeIf { it.isNotEmpty() },
            simCommand = obj.optString("simCommand").takeIf { it.isNotEmpty() },
            rawHex = obj.optString("rawHex").takeIf { it.isNotEmpty() },
            dumpFile = obj.optString("dumpFile").takeIf { it.isNotEmpty() },
            keyFile = obj.optString("keyFile").takeIf { it.isNotEmpty() },
            savedAt = obj.optLong("savedAt", System.currentTimeMillis()),
            demo = false,
            readCommand = obj.optString("readCommand").takeIf { it.isNotEmpty() },
            infoCommand = obj.optString("infoCommand").takeIf { it.isNotEmpty() },
            cloneTarget = obj.optString("cloneTarget").ifEmpty { "T5577" },
            magicType = MagicCardType.entries.firstOrNull { it.name == obj.optString("magicType") },
            passwordLocked = obj.optBoolean("passwordLocked"),
            t55xxPassword = obj.optString("t55xxPassword").takeIf { it.isNotEmpty() }
        ).let(::repaired)
    }.getOrNull()

    /**
     * Earlier versions saved commands that do not do what they say: Jablotron ones that write another
     * credential (rebuilt from the frame), and ones the client refuses or has not implemented (dropped).
     */
    private fun repaired(saved: SavedTag): SavedTag {
        val tag = saved.copy(
            cloneCommand = saved.cloneCommand?.takeUnless { it.startsWith("lf awid clone --fmt 36 ") },
            simCommand = saved.simCommand?.takeUnless {
                it == "lf motorola sim" || it.startsWith("lf awid sim --fmt 36 ")
            }
        )
        if (tag.family != TagFamily.JABLOTRON) return tag
        val data = tag.rawHex?.let(TagParser::jablotronData)
        return tag.copy(
            cloneCommand = data?.let { "lf jablotron clone --cn $it" },
            simCommand = data?.let { "lf jablotron sim --cn $it" }
        )
    }

    companion object {
        private const val KEY_WALLET = "saved_tag_wallet"
        private const val KEY_UNREADABLE = "saved_tag_wallet_unreadable"
    }
}
