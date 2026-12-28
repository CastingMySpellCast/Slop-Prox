package dev.proxmark.pocket.flow

import dev.proxmark.pocket.tools.DetectedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagFrequency
import dev.proxmark.pocket.tools.WorkflowContext
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// org.json.JSONObject/JSONArray are stubbed ("not mocked") outside Robolectric, same as NoticesTest.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutomationRulesTest {
    private fun tempFile(): File = Files.createTempDirectory("automation-rules-test-").toFile()
        .resolve("rules.json")

    private fun mifareTag() = DetectedTag(
        family = TagFamily.MIFARE_CLASSIC,
        frequency = TagFrequency.HF_13_56,
        title = "MIFARE Classic 1K",
        summaryBadge = "UID 04A1B2C3",
        uidOrId = "04A1B2C3"
    )

    @Test fun rulesRoundTripThroughJson() {
        val file = tempFile()
        val rules = listOf(
            AutomationRule(
                label = "Save every card", condition = RuleCondition.ANY_CARD, action = RuleAction.SAVE_CARD
            ),
            AutomationRule(
                label = "Dump MIFARE", condition = RuleCondition.FAMILY, conditionFamily = TagFamily.MIFARE_CLASSIC,
                action = RuleAction.DUMP, autoRun = false
            ),
            AutomationRule(
                label = "Run my script", condition = RuleCondition.WRITE_SUCCEEDED, action = RuleAction.SCRIPT,
                scriptName = "my_script", autoRun = true
            )
        )
        AutomationRuleStore(file).save(rules)
        val loaded = AutomationRuleStore(file).load()
        assertEquals(rules.size, loaded.size)
        assertEquals(rules.map { it.label }, loaded.map { it.label })
        assertEquals(rules.map { it.condition }, loaded.map { it.condition })
        assertEquals(rules.map { it.action }, loaded.map { it.action })
        assertEquals(TagFamily.MIFARE_CLASSIC, loaded[1].conditionFamily)
        assertEquals("my_script", loaded[2].scriptName)
        assertTrue(loaded[2].autoRun)
    }

    @Test fun loadOfMissingFileIsEmptyNotAnError() {
        val file = tempFile()
        assertTrue(AutomationRuleStore(file).load().isEmpty())
    }

    @Test fun conditionsMatchExpectedContexts() {
        val anyCard = AutomationRule(label = "x", condition = RuleCondition.ANY_CARD, action = RuleAction.SAVE_CARD)
        val family = AutomationRule(
            label = "x", condition = RuleCondition.FAMILY, conditionFamily = TagFamily.MIFARE_CLASSIC, action = RuleAction.SAVE_CARD
        )
        val missingKeys = AutomationRule(label = "x", condition = RuleCondition.MISSING_KEYS, action = RuleAction.SAVE_CARD)
        val writeOk = AutomationRule(label = "x", condition = RuleCondition.WRITE_SUCCEEDED, action = RuleAction.SAVE_CARD)
        val writeFail = AutomationRule(label = "x", condition = RuleCondition.WRITE_FAILED, action = RuleAction.SAVE_CARD)

        val withTag = WorkflowContext(detectedTag = mifareTag())
        assertTrue(AutomationEngine.matches(anyCard, withTag, false, false))
        assertFalse(AutomationEngine.matches(anyCard, WorkflowContext(), false, false))
        assertTrue(AutomationEngine.matches(family, withTag, false, false))
        assertFalse(
            AutomationEngine.matches(
                family.copy(conditionFamily = TagFamily.NTAG_ULTRALIGHT), withTag, false, false
            )
        )
        assertTrue(AutomationEngine.matches(missingKeys, withTag, false, false))
        assertFalse(AutomationEngine.matches(missingKeys, withTag.copy(lastKeyFile = "key.bin"), false, false))
        assertTrue(AutomationEngine.matches(writeOk, withTag, true, false))
        assertFalse(AutomationEngine.matches(writeOk, withTag, false, false))
        assertTrue(AutomationEngine.matches(writeFail, withTag, false, true))
    }

    @Test fun disabledRulesNeverMatch() {
        val rule = AutomationRule(
            label = "x", enabled = false, condition = RuleCondition.ANY_CARD, action = RuleAction.SAVE_CARD
        )
        assertFalse(AutomationEngine.matches(rule, WorkflowContext(detectedTag = mifareTag()), false, false))
    }

    @Test fun commandActionUsesItsStoredCommand() {
        val rule = AutomationRule(
            label = "x", condition = RuleCondition.ANY_CARD, action = RuleAction.COMMAND, command = "hf mf info"
        )
        assertEquals("hf mf info", AutomationEngine.commandFor(rule, WorkflowContext()))
    }

    @Test fun scriptActionBuildsAScriptRunCommandAndRejectsInjection() {
        val good = AutomationRule(
            label = "x", condition = RuleCondition.ANY_CARD, action = RuleAction.SCRIPT, scriptName = "my_script"
        )
        assertEquals("script run my_script", AutomationEngine.commandFor(good, WorkflowContext()))

        val bad = good.copy(scriptName = "my_script; hf mf wipe")
        assertNull(AutomationEngine.commandFor(bad, WorkflowContext()))
    }

    @Test fun dumpActionDelegatesToTheWorkflowEnginesSuggestions() {
        val rule = AutomationRule(label = "x", condition = RuleCondition.ANY_CARD, action = RuleAction.DUMP)
        val withoutTag = AutomationEngine.commandFor(rule, WorkflowContext())
        assertNull(withoutTag)

        val withTag = AutomationEngine.commandFor(rule, WorkflowContext(detectedTag = mifareTag()))
        assertEquals("hf mf autopwn --1k -f pocket_smart_keys", withTag)
    }

    @Test fun saveCardActionNeedsNoCommand() {
        val rule = AutomationRule(label = "x", condition = RuleCondition.ANY_CARD, action = RuleAction.SAVE_CARD)
        assertNull(AutomationEngine.commandFor(rule, WorkflowContext(detectedTag = mifareTag())))
    }

    @Test fun autoRunNeedsBothTheRulesWishAndCommandSafetysApproval() {
        val safeRule = AutomationRule(
            label = "x", condition = RuleCondition.ANY_CARD, action = RuleAction.COMMAND, command = "lf search -1", autoRun = true
        )
        assertTrue(AutomationEngine.mayAutoRun(safeRule, "lf search -1"))

        val destructiveRule = safeRule.copy(command = "hf mf cload -f dump.bin")
        assertFalse(AutomationEngine.mayAutoRun(destructiveRule, "hf mf cload -f dump.bin"))

        val notRequested = safeRule.copy(autoRun = false)
        assertFalse(AutomationEngine.mayAutoRun(notRequested, "lf search -1"))

        // A rule flagging autoRun=true on an unrecognized/script command must still never auto-run.
        val scriptRule = AutomationRule(
            label = "x", condition = RuleCondition.ANY_CARD, action = RuleAction.SCRIPT,
            scriptName = "anything", autoRun = true
        )
        assertFalse(AutomationEngine.mayAutoRun(scriptRule, "script run anything"))
    }
}
