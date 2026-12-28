package dev.proxmark.pocket.flow

import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.WorkflowContext
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** What has to be true about the current scan for a rule to fire. */
enum class RuleCondition { ANY_CARD, FAMILY, MISSING_KEYS, WRITE_SUCCEEDED, WRITE_FAILED }

/** What happens when it fires. */
enum class RuleAction { SAVE_CARD, DUMP, COMMAND, SCRIPT }

/**
 * One user-authored "if this, then that" rule: *when a scan finds [condition] then [action]*.
 * Persisted as JSON via [AutomationRuleStore]. [autoRun] is the user's wish, not a guarantee —
 * [AutomationEngine.mayAutoRun] still runs every command through [CommandSafety] before honoring it.
 */
data class AutomationRule(
    val id: String = UUID.randomUUID().toString(),
    val enabled: Boolean = true,
    val label: String,
    val condition: RuleCondition,
    val conditionFamily: TagFamily? = null,
    val action: RuleAction,
    val command: String? = null,
    val scriptName: String? = null,
    val autoRun: Boolean = false
)

/** Reads/writes the rule list as a JSON array in [file]. No Android Context dependency: the caller picks the path. */
class AutomationRuleStore(private val file: File) {
    fun load(): List<AutomationRule> = runCatching {
        if (!file.isFile) return emptyList()
        val array = JSONArray(file.readText())
        buildList {
            for (i in 0 until array.length()) parseRule(array.optJSONObject(i) ?: continue)?.let { add(it) }
        }
    }.getOrDefault(emptyList())

    fun save(rules: List<AutomationRule>) {
        val array = JSONArray()
        rules.forEach { rule ->
            array.put(
                JSONObject().apply {
                    put("id", rule.id)
                    put("enabled", rule.enabled)
                    put("label", rule.label)
                    put("condition", rule.condition.name)
                    rule.conditionFamily?.let { put("conditionFamily", it.name) }
                    put("action", rule.action.name)
                    rule.command?.let { put("command", it) }
                    rule.scriptName?.let { put("scriptName", it) }
                    put("autoRun", rule.autoRun)
                }
            )
        }
        file.parentFile?.mkdirs()
        file.writeText(array.toString())
    }

    private fun parseRule(obj: JSONObject): AutomationRule? = runCatching {
        AutomationRule(
            id = obj.optString("id").ifEmpty { UUID.randomUUID().toString() },
            enabled = obj.optBoolean("enabled", true),
            label = obj.optString("label"),
            condition = RuleCondition.valueOf(obj.getString("condition")),
            conditionFamily = obj.optString("conditionFamily").takeIf { it.isNotEmpty() }?.let { TagFamily.valueOf(it) },
            action = RuleAction.valueOf(obj.getString("action")),
            command = obj.optString("command").takeIf { it.isNotEmpty() },
            scriptName = obj.optString("scriptName").takeIf { it.isNotEmpty() },
            autoRun = obj.optBoolean("autoRun", false)
        )
    }.getOrNull()
}

/** Matches rules against a [WorkflowContext] and turns a fired rule into a command, safely. */
object AutomationEngine {
    fun matches(rule: AutomationRule, ctx: WorkflowContext, writeJustSucceeded: Boolean, writeJustFailed: Boolean): Boolean {
        if (!rule.enabled) return false
        return when (rule.condition) {
            RuleCondition.ANY_CARD -> ctx.detectedTag != null
            RuleCondition.FAMILY -> ctx.detectedTag?.family != null && ctx.detectedTag.family == rule.conditionFamily
            RuleCondition.MISSING_KEYS -> ctx.detectedTag != null && ctx.lastKeyFile == null
            RuleCondition.WRITE_SUCCEEDED -> writeJustSucceeded
            RuleCondition.WRITE_FAILED -> writeJustFailed
        }
    }

    fun matching(rules: List<AutomationRule>, ctx: WorkflowContext, writeJustSucceeded: Boolean = false, writeJustFailed: Boolean = false) =
        rules.filter { matches(it, ctx, writeJustSucceeded, writeJustFailed) }

    /**
     * The command [rule] wants to run, or null when it needs no pm3 command (SAVE_CARD is handled
     * by the caller against the Tag Wallet) or can't be built right now. A SCRIPT rule's stored
     * name is rejected like any other value spliced into a generated command.
     */
    fun commandFor(rule: AutomationRule, ctx: WorkflowContext): String? = when (rule.action) {
        RuleAction.SAVE_CARD -> null
        RuleAction.COMMAND -> rule.command?.takeIf { it.isNotBlank() }
        RuleAction.SCRIPT -> rule.scriptName
            ?.takeIf { it.isNotBlank() && CommandSafety.rejectInjection(it) == null }
            ?.let { "script run $it" }
        RuleAction.DUMP -> firstReadOnlySuggestedCommand(ctx)
    }

    private fun firstReadOnlySuggestedCommand(ctx: WorkflowContext): String? =
        if (ctx.detectedTag == null) null
        else TagWorkflowEngine.suggestNextSteps(ctx).firstOrNull { !it.isDestructive }?.command

    /** True only when the user asked for auto-run AND [CommandSafety] independently agrees it's safe to. */
    fun mayAutoRun(rule: AutomationRule, command: String): Boolean = rule.autoRun && CommandSafety.isAutoRunEligible(command)
}
