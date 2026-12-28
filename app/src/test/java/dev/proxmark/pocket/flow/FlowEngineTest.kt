package dev.proxmark.pocket.flow

import dev.proxmark.pocket.tools.SavedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagFrequency
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Deterministic double: every coroutine launched against [Dispatchers.Unconfined] runs to completion synchronously. */
private class FakeFlowRunner : FlowRunner {
    override var connected = true
    private val responses = mutableMapOf<String, FlowRunResult>()
    var defaultResult = FlowRunResult(0, "")
    val ranCommands = mutableListOf<String>()
    var cancelCount = 0
    var killCount = 0

    fun respond(command: String, output: String, status: Int = 0) {
        responses[command] = FlowRunResult(status, output)
    }

    override suspend fun run(command: String, onChunk: (String) -> Unit): FlowRunResult {
        ranCommands += command
        return responses[command] ?: defaultResult
    }

    override fun cancel() { cancelCount++ }
    override fun kill() { killCount++ }
}

private fun unconfinedScope() = CoroutineScope(Dispatchers.Unconfined)

private const val MIFARE_SCAN = "[+] UID: 04 11 22 33\n[+] SAK: 08\n[+] MIFARE Classic 1K"
private const val AUTOPWN_DONE =
    "[+] Saved 192 bytes to binary file `hf-mf-04112233-key.bin`\n" +
        "[+] Saved 1024 bytes to binary file `hf-mf-04112233-dump.bin`"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FlowEngineTest {
    private fun tempRulesFile(): File = Files.createTempDirectory("flow-engine-test-").toFile().resolve("rules.json")

    @Test fun scanFindsATagAndFinishesSuccessfully() {
        val runner = FakeFlowRunner().apply { respond("auto", MIFARE_SCAN) }
        val engine = FlowEngine(runner, scope = unconfinedScope())

        engine.start(FlowTask.SCAN)

        val phase = engine.state.value.phase
        assertTrue(phase is FlowPhase.Finished)
        assertTrue((phase as FlowPhase.Finished).success)
        assertNotNull(engine.state.value.tag)
        assertEquals("MIFARE Classic 1K", engine.state.value.tag!!.title)
    }

    @Test fun scanFindingNothingOffersTroubleshootingChoicesNotPhoneNfcWhenConnected() {
        val runner = FakeFlowRunner().apply { respond("auto", "[+] No known tags found") }
        val engine = FlowEngine(runner, scope = unconfinedScope())

        engine.start(FlowTask.SCAN)

        val phase = engine.state.value.phase
        assertTrue(phase is FlowPhase.AwaitingChoice)
        val ids = (phase as FlowPhase.AwaitingChoice).choices.map { it.id }
        assertTrue(ids.containsAll(listOf("scan_retry", "scan_tune", "scan_sniff_lf", "scan_sniff_hf")))
        assertFalse(ids.contains("scan_phone_nfc"))
    }

    @Test fun scanFindingNothingOffersPhoneNfcWhenDisconnected() {
        val runner = FakeFlowRunner().apply { respond("auto", "[+] No known tags found") }
        val engine = FlowEngine(runner, scope = unconfinedScope())
        engine.setConnected(false)

        engine.start(FlowTask.SCAN)

        val phase = engine.state.value.phase as FlowPhase.AwaitingChoice
        val phoneChoice = phase.choices.first { it.id == "scan_phone_nfc" }
        assertNotNull(phoneChoice.phoneNfcKind)
        assertTrue(phoneChoice.command.isBlank())
    }

    @Test fun destructiveChoiceWaitsForConfirmationBeforeRunning() {
        val runner = FakeFlowRunner().apply {
            respond("auto", MIFARE_SCAN)
            respond("hf mf autopwn --1k -f pocket_smart_keys", AUTOPWN_DONE)
        }
        val engine = FlowEngine(runner, scope = unconfinedScope())
        engine.start(FlowTask.COPY)
        engine.choose("mf_step1_autopwn")

        // Now offered the generic step-2 clone choices; picking the destructive one must pause for confirmation.
        val offered = (engine.state.value.phase as FlowPhase.AwaitingChoice).choices
        assertTrue(offered.any { it.id == "mf_step2_cload" })
        engine.choose("mf_step2_cload")

        val phase = engine.state.value.phase
        assertTrue(phase is FlowPhase.AwaitingConfirmation)
        assertEquals("mf_step2_cload", (phase as FlowPhase.AwaitingConfirmation).choice.id)
        assertFalse(runner.ranCommands.any { it.startsWith("hf mf cload") })
    }

    @Test fun confirmFalseCancelsWithoutRunningAnything() {
        val runner = FakeFlowRunner().apply {
            respond("auto", MIFARE_SCAN)
            respond("hf mf autopwn --1k -f pocket_smart_keys", AUTOPWN_DONE)
        }
        val engine = FlowEngine(runner, scope = unconfinedScope())
        engine.start(FlowTask.COPY)
        engine.choose("mf_step1_autopwn")
        engine.choose("mf_step2_cload")

        engine.confirm(false)

        assertEquals(FlowPhase.Idle, engine.state.value.phase)
        assertFalse(runner.ranCommands.any { it.startsWith("hf mf cload") })
    }

    @Test fun stopEndsTheRunAndCancelsTheRunner() {
        val runner = FakeFlowRunner().apply { respond("auto", MIFARE_SCAN) }
        val engine = FlowEngine(runner, scope = unconfinedScope())
        engine.start(FlowTask.SCAN)

        engine.stop()

        val phase = engine.state.value.phase
        assertTrue(phase is FlowPhase.Finished)
        assertFalse((phase as FlowPhase.Finished).success)
        assertFalse(engine.state.value.canStop)
        assertTrue(runner.cancelCount >= 1)
    }

    @Test fun writeWithoutASavedCardFailsCleanly() {
        val runner = FakeFlowRunner()
        val engine = FlowEngine(runner, scope = unconfinedScope())

        engine.start(FlowTask.WRITE, savedCard = null)

        val phase = engine.state.value.phase
        assertTrue(phase is FlowPhase.Finished)
        assertFalse((phase as FlowPhase.Finished).success)
    }

    @Test fun sniffOffersThreeKindsThenRunsTheChosenOne() {
        val runner = FakeFlowRunner().apply { respond("lf sniff", "[+] Done, saved 4000 samples") }
        val engine = FlowEngine(runner, scope = unconfinedScope())

        engine.start(FlowTask.SNIFF)
        val phase = engine.state.value.phase as FlowPhase.AwaitingChoice
        assertEquals(setOf("sniff_hf14a", "sniff_iclass", "sniff_lf"), phase.choices.map { it.id }.toSet())

        engine.choose("sniff_lf")

        assertTrue(runner.ranCommands.contains("lf sniff"))
    }

    @Test fun copyBlankMismatchIsCaughtBeforeWritingAndOffersWhatActuallyMatches() {
        val runner = FakeFlowRunner().apply {
            respond("auto", MIFARE_SCAN)
            respond("hf mf autopwn --1k -f pocket_smart_keys", AUTOPWN_DONE)
            // The blank actually on the antenna is a Gen2/CUID card, not the Gen1A the user tapped for.
            respond(
                "hf mf info",
                "[+] UID: AA BB CC DD\n[+] SAK: 08\n[+] MIFARE Classic 1K\n[+] Magic capabilities................ Gen 2 / CUID"
            )
        }
        val engine = FlowEngine(runner, scope = unconfinedScope())
        engine.start(FlowTask.COPY)
        engine.choose("mf_step1_autopwn")
        engine.choose("mf_step2_cload") // destructive -> awaits confirmation
        engine.confirm(true) // confirmed -> triggers the blank pre-check, not the write itself

        assertFalse("the Gen1A cload must never run against a Gen2 blank", runner.ranCommands.any { it.startsWith("hf mf cload") })
        assertTrue(runner.ranCommands.contains("hf mf info"))

        val phase = engine.state.value.phase
        assertTrue(phase is FlowPhase.AwaitingChoice)
        val awaiting = (phase as FlowPhase.AwaitingChoice)
        assertTrue(awaiting.prompt.contains("Gen1A", ignoreCase = true))
        // Having actually identified the real blank, the engine now offers the one command that fits it.
        assertTrue(awaiting.choices.any { it.command.startsWith("hf mf restore") })
    }

    @Test fun customAutomationRuleCommandStillNeedsConfirmationEvenWhenAutoRunIsRequested() {
        val rulesFile = tempRulesFile()
        val store = AutomationRuleStore(rulesFile)
        store.save(
            listOf(
                AutomationRule(
                    label = "Wipe every card I see", condition = RuleCondition.ANY_CARD,
                    action = RuleAction.COMMAND, command = "hf mf cload -f pwned.bin", autoRun = true
                )
            )
        )
        val runner = FakeFlowRunner().apply { respond("auto", MIFARE_SCAN) }
        val engine = FlowEngine(runner, ruleStore = store, scope = unconfinedScope())

        engine.start(FlowTask.SCAN)

        // The destructive rule command must NEVER have run on its own, autoRun=true notwithstanding.
        assertFalse(runner.ranCommands.any { it.startsWith("hf mf cload") })
        val phase = engine.state.value.phase
        assertTrue(phase is FlowPhase.AwaitingChoice)
        val ruleChoice = (phase as FlowPhase.AwaitingChoice).choices.first { it.id.startsWith("rule_") }
        assertTrue(ruleChoice.destructive)

        engine.choose(ruleChoice.id)
        assertTrue("a destructive rule command must still stop for confirmation", engine.state.value.phase is FlowPhase.AwaitingConfirmation)
        assertFalse(runner.ranCommands.any { it.startsWith("hf mf cload") })
    }

    @Test fun autoRunEligibleRuleRunsWithoutAnyUserTap() {
        val rulesFile = tempRulesFile()
        val store = AutomationRuleStore(rulesFile)
        store.save(
            listOf(
                AutomationRule(
                    label = "Always check PRNG", condition = RuleCondition.ANY_CARD,
                    action = RuleAction.COMMAND, command = "hf mf info", autoRun = true
                )
            )
        )
        val runner = FakeFlowRunner().apply {
            respond("auto", MIFARE_SCAN)
            respond("hf mf info", "[+] UID: 04 11 22 33\n[+] SAK: 08\n[+] MIFARE Classic 1K")
        }
        val engine = FlowEngine(runner, ruleStore = store, scope = unconfinedScope())

        engine.start(FlowTask.SCAN)

        assertTrue("a safe, allow-listed, autoRun rule should run without any tap", runner.ranCommands.contains("hf mf info"))
    }

    @Test fun writeSeedsThePendingHfDumpSoScanningTheBlankOffersTheOneMatchingCommand() {
        val saved = SavedTag(
            label = "Office Badge", family = TagFamily.MIFARE_CLASSIC, frequency = TagFrequency.HF_13_56,
            title = "MIFARE Classic 1K", summaryBadge = "UID 04112233", uidOrId = "04112233",
            dumpFile = "hf-mf-04112233-dump.bin", keyFile = "hf-mf-04112233-key.bin", mifareSizeFlag = "--1k"
        )
        val runner = FakeFlowRunner().apply {
            respond(
                "hf mf info",
                "[+] UID: AA BB CC DD\n[+] SAK: 08\n[+] MIFARE Classic 1K\n[+] Magic capabilities................ Gen 1a"
            )
        }
        val engine = FlowEngine(runner, scope = unconfinedScope())

        engine.start(FlowTask.WRITE, savedCard = saved)

        val phase = engine.state.value.phase as FlowPhase.AwaitingChoice
        val ready = phase.choices.first { it.id == "mf_write_pending_gen1a" }
        assertEquals("hf mf cload -f hf-mf-04112233-dump.bin", ready.command)
        assertTrue(ready.destructive)
    }

    /** Drives WRITE up to (not through) the verify choice; caller then sets the read-back response and chooses it. */
    private fun writeThroughToVerifyOffer(runner: FakeFlowRunner): FlowEngine {
        val saved = SavedTag(
            label = "Office Badge", family = TagFamily.MIFARE_CLASSIC, frequency = TagFrequency.HF_13_56,
            title = "MIFARE Classic 1K", summaryBadge = "UID 04112233", uidOrId = "04112233",
            dumpFile = "hf-mf-04112233-dump.bin", keyFile = "hf-mf-04112233-key.bin", mifareSizeFlag = "--1k"
        )
        runner.respond(
            "hf mf info",
            "[+] UID: AA BB CC DD\n[+] SAK: 08\n[+] MIFARE Classic 1K\n[+] Magic capabilities................ Gen 1a"
        )
        runner.respond("hf mf cload -f hf-mf-04112233-dump.bin", "[+] Uploading to card\n[+] Done!")
        val engine = FlowEngine(runner, scope = unconfinedScope())
        engine.start(FlowTask.WRITE, savedCard = saved)
        engine.choose("mf_write_pending_gen1a") // destructive -> awaits confirmation
        engine.confirm(true) // runs the cload
        return engine
    }

    @Test fun writeVerifyMatchingUidReportsSuccess() {
        val runner = FakeFlowRunner()
        val engine = writeThroughToVerifyOffer(runner)
        val phase = engine.state.value.phase as FlowPhase.AwaitingChoice
        val verifyChoice = phase.choices.first { it.id.startsWith("verify_") }
        // The write succeeded: the blank now reads back the source's own UID.
        runner.respond("hf mf info", "[+] UID: 04 11 22 33\n[+] SAK: 08\n[+] MIFARE Classic 1K")

        engine.choose(verifyChoice.id)

        val finished = engine.state.value.phase
        assertTrue(finished is FlowPhase.Finished)
        assertTrue("a matching read-back must report success", (finished as FlowPhase.Finished).success)
        assertTrue(finished.message.contains("04112233", ignoreCase = true))
    }

    @Test fun writeVerifyMismatchedUidReportsFailureInsteadOfClaimingSuccess() {
        val runner = FakeFlowRunner()
        val engine = writeThroughToVerifyOffer(runner)
        val phase = engine.state.value.phase as FlowPhase.AwaitingChoice
        val verifyChoice = phase.choices.first { it.id.startsWith("verify_") }
        // The blank still reads back its OLD UID: the write didn't actually take.
        runner.respond("hf mf info", "[+] UID: AA BB CC DD\n[+] SAK: 08\n[+] MIFARE Classic 1K")

        engine.choose(verifyChoice.id)

        val finished = engine.state.value.phase
        assertTrue(finished is FlowPhase.Finished)
        assertFalse("a mismatched read-back must never report success", (finished as FlowPhase.Finished).success)
        assertTrue(finished.message.contains("mismatch", ignoreCase = true))
    }

    @Test fun writeFailedRuleFiresWhenTheWriteCommandItselfFails() {
        // Regression test: FlowEngine always passed writeJustFailed = false into
        // AutomationEngine.matches, so a WRITE_FAILED rule could never fire no matter what.
        val rulesFile = tempRulesFile()
        val store = AutomationRuleStore(rulesFile)
        store.save(
            listOf(
                AutomationRule(
                    label = "Notify me when a write fails", condition = RuleCondition.WRITE_FAILED,
                    action = RuleAction.COMMAND, command = "hf mf info", autoRun = false
                )
            )
        )
        val saved = SavedTag(
            label = "Office Badge", family = TagFamily.MIFARE_CLASSIC, frequency = TagFrequency.HF_13_56,
            title = "MIFARE Classic 1K", summaryBadge = "UID 04112233", uidOrId = "04112233",
            dumpFile = "hf-mf-04112233-dump.bin", keyFile = "hf-mf-04112233-key.bin", mifareSizeFlag = "--1k"
        )
        val runner = FakeFlowRunner().apply {
            respond(
                "hf mf info",
                "[+] UID: AA BB CC DD\n[+] SAK: 08\n[+] MIFARE Classic 1K\n[+] Magic capabilities................ Gen 1a"
            )
            // The write itself fails outright (e.g. the card was lifted mid-write).
            respond("hf mf cload -f hf-mf-04112233-dump.bin", "[+] Error writing block 0", status = 1)
        }
        val engine = FlowEngine(runner, ruleStore = store, scope = unconfinedScope())
        engine.start(FlowTask.WRITE, savedCard = saved)
        engine.choose("mf_write_pending_gen1a")

        engine.confirm(true) // runs the (failing) cload

        val phase = engine.state.value.phase
        assertTrue(phase is FlowPhase.AwaitingChoice)
        val ruleChoice = (phase as FlowPhase.AwaitingChoice).choices.firstOrNull { it.id.startsWith("rule_") }
        assertNotNull("a WRITE_FAILED rule must fire once the write command itself fails", ruleChoice)
    }

    @Test fun writeVerifyReadFailureReportsFailureInsteadOfClaimingSuccess() {
        val runner = FakeFlowRunner()
        val engine = writeThroughToVerifyOffer(runner)
        val phase = engine.state.value.phase as FlowPhase.AwaitingChoice
        val verifyChoice = phase.choices.first { it.id.startsWith("verify_") }
        // The read-back command itself fails outright (e.g. card lifted off the antenna).
        runner.respond("hf mf info", "[+] No card found", status = 1)

        engine.choose(verifyChoice.id)

        val finished = engine.state.value.phase
        assertTrue(finished is FlowPhase.Finished)
        assertFalse("a failed read-back must never report success", (finished as FlowPhase.Finished).success)
        assertTrue(finished.message.contains("failed", ignoreCase = true))
    }
}
