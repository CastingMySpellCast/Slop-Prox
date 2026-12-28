package dev.proxmark.pocket.flow

import dev.proxmark.pocket.tools.DetectedTag
import dev.proxmark.pocket.tools.HfDumpArtifact
import dev.proxmark.pocket.tools.MagicCardType
import dev.proxmark.pocket.tools.SavedTag
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagFrequency
import dev.proxmark.pocket.tools.TagParser
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.WorkflowContext
import dev.proxmark.pocket.terminal.AnsiParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The Home page's "if this, then that" driver: picks a [FlowTask], runs its commands one at a
 * time through [FlowRunner], and turns each result into either the next automatic step or a
 * choice menu with one recommendation — never continuing into a write by itself.
 *
 * Builds on [TagWorkflowEngine]/[TagParser][dev.proxmark.pocket.tools.TagParser] for parsing and
 * per-family next-step suggestions rather than duplicating them; this class adds the task
 * framing, the choice/confirmation state machine, the blank-identification step Copy/Write need,
 * and [AutomationRule] evaluation.
 *
 * Every command this engine runs — whatever produced it — passes through [requestRun], which
 * re-checks [CommandSafety] itself rather than trusting a caller's flag; that is what makes the
 * "no chain continues into a write by itself" rule hold for custom automation-rule commands too.
 *
 * Not internally synchronized: [start], [choose], [confirm], [stop] and [acknowledge] are meant to
 * be called from one thread (the UI/main thread, like a ViewModel). [scope] defaults to
 * [Dispatchers.Main.immediate], so every mutation this class makes to its own state happens back
 * on that same thread even though [FlowRunner.run] itself hops to [Dispatchers.IO] — only the
 * actual blocking client call leaves the calling thread. A test can pass an unconfined/synchronous
 * scope instead, as [FlowRunner]'s own doc notes.
 */
class FlowEngine(
    private val runner: FlowRunner,
    private val ruleStore: AutomationRuleStore? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
) {
    private val _state = MutableStateFlow(FlowState())
    val state: StateFlow<FlowState> = _state.asStateFlow()

    private var ctx: WorkflowContext = WorkflowContext()
    private var job: Job? = null
    private var currentTask: FlowTask? = null
    private var pendingWriteChoice: FlowChoice? = null
    // The source card's UID/ID a `verify_*` read-back must match. Set once per run — from the
    // saved card at [start] for Write/Emulate, or the first tag Copy sees, which is always the
    // source since the blank isn't scanned until later in that chain — and never overwritten
    // after, so a later re-identification of the blank can't quietly replace it.
    private var verifyAgainstUid: String? = null
    // Whether the command that just ran was itself a write/clone verb that did not succeed, for
    // RuleCondition.WRITE_FAILED. Read by offeredRuleChoices()/runEligibleRules() right after
    // being set in executeAndAdvance(), so it always reflects only the step just completed.
    private var writeJustFailed = false
    private var blankConfirmedForThisWrite = false
    private var connected = true
    private var rules: List<AutomationRule> = ruleStore?.load().orEmpty()

    /** Whether a reader is attached; drives Scan's phone-NFC fallback, same convention as [TagWorkflowEngine.suggestNextSteps]. */
    fun setConnected(value: Boolean) {
        connected = value
    }

    fun reloadRules() {
        rules = ruleStore?.load().orEmpty()
    }

    /**
     * A snapshot of the engine's current [WorkflowContext] (tag, dump/key files and all), for a
     * `SAVE_CARD` rule choice: pass it to `SavedTag.fromWorkflow(engine.workflowSnapshot(), label)`
     * to save exactly what's on the antenna right now to the Tag Wallet, then call [acknowledge].
     */
    fun workflowSnapshot(): WorkflowContext = ctx

    /** [savedCard] is required for WRITE and optional (HF dump-replay) for EMULATE; ignored otherwise. */
    fun start(task: FlowTask, savedCard: SavedTag? = null) {
        job?.cancel()
        this.currentTask = task
        this.pendingWriteChoice = null
        this.blankConfirmedForThisWrite = false
        this.autoRunDepth = 0
        this.verifyAgainstUid = savedCard?.uidOrId
        this.writeJustFailed = false
        this.ctx = initialContext(task, savedCard)
        _state.value = FlowState(
            task = task,
            phase = FlowPhase.Running,
            trail = emptyList(),
            tag = ctx.detectedTag,
            progressText = "Starting ${task.label}…",
            canStop = true
        )
        job = scope.launch { runInitialStep(task, savedCard) }
    }

    /** Picks one of the current [FlowPhase.AwaitingChoice] choices by id; a stale/unknown id is ignored. */
    fun choose(choiceId: String) {
        val phase = _state.value.phase
        if (phase !is FlowPhase.AwaitingChoice) return
        val choice = phase.choices.firstOrNull { it.id == choiceId } ?: return
        requestRun(choice, confirmed = false)
    }

    /** Answers a [FlowPhase.AwaitingConfirmation]. `false` backs out to Idle without running anything. */
    fun confirm(proceed: Boolean) {
        val phase = _state.value.phase
        if (phase !is FlowPhase.AwaitingConfirmation) return
        if (!proceed) {
            _state.update { it.copy(phase = FlowPhase.Idle, progressText = "Cancelled.") }
            return
        }
        requestRun(phase.choice, confirmed = true)
    }

    /** Stops the in-flight command (first a soft cancel, same as tapping Stop in the console) and ends the run. */
    fun stop() {
        job?.cancel()
        runner.cancel()
        _state.update {
            it.copy(phase = FlowPhase.Finished("Stopped.", success = false), canStop = false, progressText = "Stopped.")
        }
    }

    /**
     * Call after performing a blank-[FlowChoice.command] choice's own action outside the engine
     * (a phone-NFC scan, or saving the current tag to the Tag Wallet for a `SAVE_CARD` rule).
     * [succeeded] false records the attempt without treating it as progress.
     */
    fun acknowledge(choiceId: String, succeeded: Boolean = true, note: String = "") {
        val phase = _state.value.phase
        val choice = (phase as? FlowPhase.AwaitingChoice)?.choices?.firstOrNull { it.id == choiceId } ?: return
        val task = currentTask ?: return
        appendTrail(
            TrailEntry(
                choice.id, choice.title, "",
                if (succeeded) TrailStatus.OK else TrailStatus.ERROR,
                note.ifBlank { if (succeeded) "Done." else "Not completed." }
            )
        )
        advance(task, lastChoiceId = choice.id, cleanOutput = "", ok = succeeded)
    }

    // ---------------------------------------------------------------------------------------
    // The one execution chokepoint. Every command — a built-in recipe step, a suggestNextSteps
    // action, or a custom AutomationRule command line — ends up here before it ever runs.
    // ---------------------------------------------------------------------------------------
    private fun requestRun(choice: FlowChoice, confirmed: Boolean) {
        if (choice.command.isBlank()) return // informational-only choice (e.g. "check the blank again"); screen re-drives it
        if (!confirmed && CommandSafety.isDestructive(choice.command)) {
            _state.update {
                it.copy(phase = FlowPhase.AwaitingConfirmation(choice), progressText = "Confirm to continue.")
            }
            return
        }
        if (interceptForBlankCheck(choice)) return
        _state.update { it.copy(phase = FlowPhase.Running, progressText = choice.title, canStop = true) }
        job = scope.launch { executeAndAdvance(choice) }
    }

    private suspend fun executeAndAdvance(choice: FlowChoice) {
        val result = runner.runChain(choice.command)
        ctx = TagWorkflowEngine.ingest(ctx, choice.command, result.output)
        val clean = AnsiParser.stripAnsi(result.output)
        val status = if (result.ok) TrailStatus.OK else TrailStatus.ERROR
        appendTrail(TrailEntry(choice.id, choice.title, choice.command, status, summarize(clean, result.ok)))

        val task = currentTask ?: return
        // Only a command that is itself a write/clone verb and did not succeed counts as a failed
        // write for RuleCondition.WRITE_FAILED — a failed *read* step must not trip it.
        writeJustFailed = !result.ok && TagParser.isWriteCommand(choice.command)
        advance(task, lastChoiceId = choice.id, cleanOutput = clean, ok = result.ok)
    }

    private fun appendTrail(entry: TrailEntry) {
        _state.update { it.copy(trail = it.trail + entry, tag = ctx.detectedTag) }
    }

    private fun summarize(clean: String, ok: Boolean): String {
        val firstUseful = clean.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
        return firstUseful ?: if (ok) "Done." else "No output."
    }

    // ---------------------------------------------------------------------------------------
    // Initial step per task.
    // ---------------------------------------------------------------------------------------
    private fun initialContext(task: FlowTask, savedCard: SavedTag?): WorkflowContext {
        if (savedCard == null) return WorkflowContext()
        return when (task) {
            FlowTask.WRITE -> if (savedCard.frequency == TagFrequency.HF_13_56) {
                val dumpFile = savedCard.dumpFile
                if (dumpFile == null) WorkflowContext()
                else WorkflowContext(
                    lastHfDump = HfDumpArtifact(
                        family = savedCard.family,
                        title = savedCard.title,
                        uidOrId = savedCard.uidOrId,
                        dumpFile = dumpFile,
                        keyFile = savedCard.keyFile,
                        mifareSizeFlag = savedCard.mifareSizeFlag
                    )
                )
            } else {
                WorkflowContext(detectedTag = savedCard.toDetectedTag())
            }
            FlowTask.EMULATE -> WorkflowContext(
                detectedTag = savedCard.toDetectedTag(),
                lastDumpFile = savedCard.dumpFile,
                lastKeyFile = savedCard.keyFile
            )
            else -> WorkflowContext()
        }
    }

    private suspend fun runInitialStep(task: FlowTask, savedCard: SavedTag?) {
        when (task) {
            FlowTask.SCAN -> requestRun(scanChoice(), confirmed = true)
            FlowTask.COPY -> requestRun(
                FlowChoice(
                    id = "copy_scan_source", title = "Scan Source Card",
                    subtitle = "Identifies the card you want to copy.", command = "auto",
                    recommended = true, placementPrompt = "Place the SOURCE card on the antenna."
                ),
                confirmed = true
            )
            FlowTask.UNLOCK -> requestRun(
                FlowChoice(
                    id = "unlock_scan", title = "Scan Card",
                    subtitle = "Identifies the card before offering key-recovery attacks.", command = "auto",
                    recommended = true
                ),
                confirmed = true
            )
            FlowTask.WIPE -> requestRun(
                FlowChoice(
                    id = "wipe_scan", title = "Scan Card",
                    subtitle = "Identifies what's on the antenna before offering a wipe.", command = "auto",
                    recommended = true
                ),
                confirmed = true
            )
            FlowTask.WRITE -> {
                if (savedCard == null) {
                    finish("Write needs a saved card — pick one from the Tag Wallet first.", success = false)
                    return
                }
                if (savedCard.frequency == TagFrequency.HF_13_56) {
                    if (savedCard.dumpFile == null) {
                        finish("`${savedCard.title}` has no saved dump file, so it can't be written.", success = false)
                        return
                    }
                    // `auto`/`hf 14a info` don't print magic-capability text — only the deeper
                    // family probe does — so the blank's magic type (Gen1A/Gen2/Gen4) is actually
                    // known for the write-command choice below.
                    val probeCommand = if (savedCard.family == TagFamily.NTAG_ULTRALIGHT) "hf mfu info" else "hf mf info"
                    requestRun(
                        FlowChoice(
                            id = "write_scan_blank", title = "Scan the Blank",
                            subtitle = "Identifies the blank before offering the matching write command.",
                            command = probeCommand, recommended = true,
                            placementPrompt = "Place the BLANK card on the antenna."
                        ),
                        confirmed = true
                    )
                } else {
                    offerLfWrite(savedCard)
                }
            }
            FlowTask.EMULATE -> {
                if (savedCard != null) {
                    offerFromSuggestions(prompt = "Ready to emulate ${savedCard.title}.")
                } else {
                    requestRun(
                        FlowChoice(
                            id = "emulate_scan", title = "Scan Card to Emulate",
                            subtitle = "Identifies the card so it can be loaded into the emulator.", command = "auto",
                            recommended = true
                        ),
                        confirmed = true
                    )
                }
            }
            FlowTask.SNIFF -> offerSniffChoices()
        }
    }

    private fun scanChoice() = FlowChoice(
        id = "scan_auto", title = "Identify Card",
        subtitle = "Runs auto-detect for LF and HF tags.", command = "auto", recommended = true
    )

    // ---------------------------------------------------------------------------------------
    // What happens after each command, per task.
    // ---------------------------------------------------------------------------------------
    private fun advance(task: FlowTask, lastChoiceId: String, cleanOutput: String, ok: Boolean) {
        val firedAutomatically = runEligibleRules()
        if (firedAutomatically) return // the auto-run itself re-enters advance() when it completes

        val outcome = when (task) {
            FlowTask.SCAN -> scanOutcome()
            FlowTask.COPY -> copyOutcome(lastChoiceId, ok)
            FlowTask.UNLOCK -> unlockOutcome()
            FlowTask.WIPE -> wipeOutcome()
            FlowTask.WRITE -> writeOutcome(lastChoiceId, ok)
            FlowTask.EMULATE -> emulateOutcome(lastChoiceId)
            FlowTask.SNIFF -> sniffOutcome(lastChoiceId)
        }
        applyOutcome(outcome)
    }

    private fun applyOutcome(outcome: FlowOutcome) {
        when (outcome) {
            is FlowOutcome.RunNow -> requestRun(outcome.choice, confirmed = false)
            is FlowOutcome.Offer -> offerChoices(outcome.prompt, outcome.choices, doneSuccessIfNone = true)
            // A matching rule that isn't auto-run-eligible must still reach the user as a button
            // even when the task itself has nothing further to suggest.
            is FlowOutcome.Done -> offerChoices(outcome.message, emptyList(), doneSuccessIfNone = outcome.success)
        }
    }

    private fun offerChoices(prompt: String, choices: List<FlowChoice>, doneSuccessIfNone: Boolean) {
        val merged = choices + offeredRuleChoices()
        if (merged.isEmpty()) {
            finish(prompt, success = doneSuccessIfNone)
        } else {
            _state.update {
                it.copy(phase = FlowPhase.AwaitingChoice(prompt, merged), progressText = prompt, canStop = true)
            }
        }
    }

    private fun finish(message: String, success: Boolean) {
        _state.update { it.copy(phase = FlowPhase.Finished(message, success), progressText = message, canStop = false) }
    }

    private fun offerFromSuggestions(prompt: String, filter: (dev.proxmark.pocket.tools.NextStepAction) -> Boolean = { true }) {
        val steps = TagWorkflowEngine.suggestNextSteps(ctx, connected).filter(filter)
        if (steps.isEmpty()) {
            finish("$prompt Nothing further to suggest right now.", success = true)
            return
        }
        applyOutcome(FlowOutcome.Offer(prompt, steps.map { it.toFlowChoice() }))
    }

    // --- Scan -------------------------------------------------------------------------------
    private fun scanOutcome(): FlowOutcome {
        val tag = ctx.detectedTag
        if (tag != null) {
            return FlowOutcome.Done("Found ${tag.title} — ${tag.summaryBadge}.", success = true)
        }
        return noTagFoundOutcome(nextIdPrefix = "scan")
    }

    private fun noTagFoundOutcome(nextIdPrefix: String): FlowOutcome {
        val choices = mutableListOf(
            FlowChoice(
                id = "${nextIdPrefix}_retry", title = "Scan Again",
                subtitle = "Re-center the card and try once more.", command = "auto", recommended = true
            ),
            FlowChoice(
                id = "${nextIdPrefix}_tune", title = "Tune the Antenna",
                subtitle = "Measure LF/HF antenna resonance — low readings mean weak coupling.", command = "hw tune"
            ),
            FlowChoice(
                id = "${nextIdPrefix}_sniff_lf", title = "Sniff for a Weak LF Signal",
                subtitle = "Capture raw LF samples even if they can't be auto-decoded yet.", command = "lf sniff"
            ),
            FlowChoice(
                id = "${nextIdPrefix}_sniff_hf", title = "Sniff for HF Traffic",
                subtitle = "Capture raw ISO14443-A traffic between a reader and a tag.", command = "hf 14a sniff -i"
            )
        )
        if (!connected) {
            choices += FlowChoice(
                id = "${nextIdPrefix}_phone_nfc", title = "Use Phone NFC Instead",
                subtitle = "No reader connected — identify an HF card with the phone's own NFC radio.",
                command = "", phoneNfcKind = dev.proxmark.pocket.tools.PhoneNfcStepKind.IDENTIFY_VERIFY
            )
        }
        return FlowOutcome.Offer(
            "Nothing found. Reposition the card on the antenna, or try one of these.", choices
        )
    }

    // --- Copy -------------------------------------------------------------------------------
    private val blankCheckIds = setOf("mf_step2_cload", "mf_step2_restore", "mf_step2_gload")

    private fun copyOutcome(lastChoiceId: String, ok: Boolean): FlowOutcome {
        if (lastChoiceId.startsWith("verify_")) return verifyOutcome(ok, "Copy")
        val tag = ctx.detectedTag ?: return noTagFoundOutcome(nextIdPrefix = "copy")
        clonabilityGap(tag)?.let { reason ->
            return FlowOutcome.Offer(
                "`${tag.title}` can't be cloned directly — $reason",
                nonCloneAlternatives(tag)
            )
        }
        if (verifyAgainstUid == null) verifyAgainstUid = tag.uidOrId
        val steps = TagWorkflowEngine.suggestNextSteps(ctx, connected)
        if (steps.isEmpty()) return FlowOutcome.Done("Copy finished.", success = true)
        return FlowOutcome.Offer("What's next for ${tag.title}?", steps.map { it.toFlowChoice() })
    }

    /**
     * The read-back after a write/clone step: fails outright if the read itself failed, otherwise
     * compares the just-read UID/ID against [verifyAgainstUid] (the source card's, stashed when
     * the verify choice was first offered) rather than claiming a match was never checked.
     */
    private fun verifyOutcome(ok: Boolean, taskLabel: String): FlowOutcome {
        val expected = verifyAgainstUid
        verifyAgainstUid = null
        if (!ok) {
            return FlowOutcome.Done("$taskLabel verify failed — the read-back command didn't complete. Re-check the card is on the antenna and try again.", success = false)
        }
        val actual = ctx.detectedTag?.uidOrId
        if (expected == null || actual == null) {
            return FlowOutcome.Done("$taskLabel finished, but the read-back didn't show a UID/ID to compare — check it manually.", success = false)
        }
        return if (actual.equals(expected, ignoreCase = true)) {
            FlowOutcome.Done("$taskLabel finished — read back `$actual`, matching the source.", success = true)
        } else {
            FlowOutcome.Done("$taskLabel verify mismatch — read back `$actual`, expected `$expected`. The write may not have taken; try again.", success = false)
        }
    }

    /** Null when [tag]'s family has a known clone/sim/restore path; otherwise why it doesn't. */
    private fun clonabilityGap(tag: DetectedTag): String? {
        if (tag.cloneCommand != null || tag.simCommand != null) return null
        return when (tag.family) {
            TagFamily.MIFARE_CLASSIC, TagFamily.NTAG_ULTRALIGHT, TagFamily.T55XX, TagFamily.EM4X05, TagFamily.ICLASS, TagFamily.HID_PROX -> null
            TagFamily.NEXWATCH -> "its raw ID is scrambled and can't be recovered from what the reader shows."
            TagFamily.DESFIRE -> "DESFire uses per-key AES/3DES authentication the client can't brute force; only a dump/probe is possible."
            else -> "this card doesn't have a known clone or simulate command yet."
        }
    }

    private fun nonCloneAlternatives(tag: DetectedTag): List<FlowChoice> {
        val choices = mutableListOf<FlowChoice>()
        if (tag.frequency == TagFrequency.HF_13_56) {
            choices += FlowChoice(
                id = "copy_sniff_instead", title = "Sniff Reader/Tag Traffic",
                subtitle = "Capture the conversation between a real reader and this card instead.",
                command = "hf 14a sniff -i"
            )
        } else {
            choices += FlowChoice(
                id = "copy_sniff_instead", title = "Sniff Raw LF Traffic",
                subtitle = "Capture the raw waveform instead of cloning.", command = "lf sniff"
            )
        }
        choices += FlowChoice(
            id = "copy_dump_instead", title = "Dump for Analysis",
            subtitle = "Save what can be read, even without a path to write it onto a blank.",
            command = TagWorkflowEngine.suggestNextSteps(ctx, connected).firstOrNull()?.command ?: "hf 14a info"
        )
        return choices
    }

    // --- Write (and the blank-identification sub-stage Copy's MIFARE clone steps feed into) --
    private fun writeOutcome(lastChoiceId: String, ok: Boolean): FlowOutcome {
        if (lastChoiceId == "write_scan_blank") {
            val tag = ctx.detectedTag ?: return noTagFoundOutcome(nextIdPrefix = "write")
            // Scanning the blank with `lastHfDump` still set drives TagWorkflowEngine's own
            // "Ready · 1-Tap Clone" pendingHf branch straight to the one matching write command.
            val steps = TagWorkflowEngine.suggestNextSteps(ctx, connected)
                .filter { it.id.startsWith("mf_write_pending_") || it.id == "mfu_write_pending" }
            if (steps.isEmpty()) {
                return FlowOutcome.Offer(
                    "`${tag.title}` doesn't look like a recognized magic blank. Scan again once the right blank is on the antenna, " +
                        "or pick a clone command manually.",
                    listOf(scanChoice().copy(id = "write_retry_blank", title = "Scan Again")) + manualWriteChoices()
                )
            }
            return FlowOutcome.Offer("Blank identified as ${tag.title}.", steps.map { it.toFlowChoice() })
        }
        if (lastChoiceId.startsWith("verify_")) return verifyOutcome(ok, "Write")
        // Normally already set from the saved card at `start`; this is only a safety net for a
        // Write run that somehow started without one.
        if (verifyAgainstUid == null) verifyAgainstUid = ctx.detectedTag?.uidOrId
        val steps = TagWorkflowEngine.suggestNextSteps(ctx, connected)
        return FlowOutcome.Offer("What's next?", steps.map { it.toFlowChoice() })
    }

    private fun manualWriteChoices(): List<FlowChoice> {
        val pending = ctx.lastHfDump ?: return emptyList()
        val safe = quoteArgPublic(pending.dumpFile)
        val size = pending.mifareSizeFlag ?: "--1k"
        // without a key file of the source's, the client looks for its own hf-mf-<UID>-key.bin
        val keys = pending.keyFile?.let { "-k ${quoteArgPublic(it)}" } ?: "--uid ${pending.uidOrId}"
        return listOf(
            FlowChoice(
                id = "write_manual_cload", title = "Write to Gen1A Blank",
                subtitle = "Assumes a Gen1A magic backdoor blank regardless of what the last scan reported.",
                command = "hf mf cload ${TagWorkflowEngine.loadSize(size)}-f $safe", destructive = true,
                placementPrompt = "Keep the Gen1A blank on the HF (flat) antenna."
            ),
            FlowChoice(
                id = "write_manual_restore", title = "Write to Gen2 / CUID Blank",
                subtitle = "Assumes a Gen2/CUID writable-UID blank.",
                command = "hf mf restore $size -f $safe $keys", destructive = true,
                placementPrompt = "Keep the Gen2 / CUID blank on the HF (flat) antenna."
            )
        )
    }

    private fun offerLfWrite(saved: SavedTag) {
        val tag = saved.toDetectedTag()
        val command = tag.cloneCommand
        if (command == null) {
            finish("`${saved.title}` has no clone command for this family — it can only be simulated, not written to a blank.", success = false)
            return
        }
        ctx = ctx.copy(detectedTag = tag, lastCloneableLfTag = tag)
        applyOutcome(
            FlowOutcome.Offer(
                "Ready to write ${saved.title} onto a blank.",
                listOf(
                    FlowChoice(
                        id = "write_lf_clone", title = "Write to Blank",
                        subtitle = "Runs `$command`.", command = command, destructive = true, recommended = true,
                        placementPrompt = "Place a blank T5577/compatible card on the LF antenna."
                    )
                )
            )
        )
    }

    // --- Emulate ----------------------------------------------------------------------------
    private fun emulateOutcome(lastChoiceId: String): FlowOutcome {
        val tag = ctx.detectedTag ?: return noTagFoundOutcome(nextIdPrefix = "emulate")
        return FlowOutcome.Offer(
            "Emulate ${tag.title}?",
            TagWorkflowEngine.suggestNextSteps(ctx, connected)
                .filter { step -> step.command.split(';').any { part -> part.trim().split(Regex("\\s+")).contains("sim") } }
                .map { it.toFlowChoice() }
                .ifEmpty { listOfNotNull(tag.simCommand?.let { simChoice(tag, it) }) }
        )
    }

    private fun simChoice(tag: DetectedTag, command: String) = FlowChoice(
        id = "emulate_sim_${tag.family.name}", title = "Emulate ${tag.title}",
        subtitle = "Runs `$command`.", command = command, recommended = true
    )

    // --- Sniff ------------------------------------------------------------------------------
    private fun offerSniffChoices() {
        _state.update {
            it.copy(
                phase = FlowPhase.AwaitingChoice(
                    "What do you want to sniff?",
                    listOf(
                        FlowChoice(
                            id = "sniff_hf14a", title = "Sniff HF (ISO14443-A)",
                            subtitle = "Capture MIFARE/NTAG reader-tag traffic. Stop ends the capture.",
                            command = "hf 14a sniff -i", recommended = true
                        ),
                        FlowChoice(
                            id = "sniff_iclass", title = "Sniff iCLASS",
                            subtitle = "Capture iCLASS reader traffic. No Stop key — end it from the device or disconnect.",
                            command = "hf iclass sniff"
                        ),
                        FlowChoice(
                            id = "sniff_lf", title = "Sniff LF",
                            subtitle = "Capture raw low-frequency traffic. Stop ends the capture.",
                            command = "lf sniff"
                        )
                    )
                ),
                progressText = "Choose what to sniff.",
                canStop = true
            )
        }
    }

    private fun sniffOutcome(lastChoiceId: String): FlowOutcome {
        val steps = TagWorkflowEngine.suggestNextSteps(ctx, connected)
        if (steps.isEmpty()) {
            return FlowOutcome.Done("Capture finished. Nothing auto-decodable — try `trace list` manually.", success = true)
        }
        return FlowOutcome.Offer("Capture finished. Decode it?", steps.map { it.toFlowChoice() })
    }

    // --- Unlock -----------------------------------------------------------------------------
    private fun unlockOutcome(): FlowOutcome {
        val tag = ctx.detectedTag ?: return noTagFoundOutcome(nextIdPrefix = "unlock")
        val steps = TagWorkflowEngine.suggestNextSteps(ctx, connected).filter { !CommandSafety.isDestructive(it.command) }
        if (steps.isEmpty()) {
            return FlowOutcome.Done("No automatic key-recovery step is available for ${tag.title}.", success = false)
        }
        return FlowOutcome.Offer("Recover keys for ${tag.title}?", steps.map { it.toFlowChoice() })
    }

    // --- Wipe -------------------------------------------------------------------------------
    private fun wipeOutcome(): FlowOutcome {
        val tag = ctx.detectedTag ?: return noTagFoundOutcome(nextIdPrefix = "wipe")
        val steps = TagWorkflowEngine.suggestNextSteps(ctx, connected)
            .filter { step -> step.command.split(';').any { part -> part.trim().split(Regex("\\s+")).contains("wipe") } }
        if (steps.isEmpty()) {
            return FlowOutcome.Done("No wipe command is available for ${tag.title}.", success = false)
        }
        return FlowOutcome.Offer("Wipe ${tag.title}?", steps.map { it.toFlowChoice() })
    }

    // ---------------------------------------------------------------------------------------
    // Copy's blank pre-check: interposed in front of the three MIFARE "Step 2" write choices so
    // the command that actually runs matches what's physically on the antenna, not just whichever
    // button the user tapped.
    // ---------------------------------------------------------------------------------------
    private fun interceptForBlankCheck(choice: FlowChoice): Boolean {
        if (currentTask != FlowTask.COPY || blankConfirmedForThisWrite) return false
        if (choice.id !in blankCheckIds) return false
        pendingWriteChoice = choice
        _state.update { it.copy(phase = FlowPhase.Running, progressText = "Checking the blank you placed…", canStop = true) }
        job = scope.launch {
            val probe = runner.runChain("hf mf info")
            ctx = TagWorkflowEngine.ingest(ctx, "hf mf info", probe.output)
            advanceBlankCheck(AnsiParser.stripAnsi(probe.output))
        }
        return true
    }

    private fun advanceBlankCheck(cleanOutput: String) {
        val choice = pendingWriteChoice ?: return
        val blank = BlankIdentifier.fromHfInfo(cleanOutput)
        val expected = when (choice.id) {
            "mf_step2_cload" -> MagicCardType.GEN1A
            "mf_step2_gload" -> MagicCardType.GEN4
            else -> MagicCardType.GEN2_CUID
        }
        val matches = when (expected) {
            MagicCardType.GEN2_CUID -> blank != null && blank.kind != BlankKind.MIFARE_GEN1A && blank.kind != BlankKind.MIFARE_GEN4
            MagicCardType.GEN1A -> blank?.kind == BlankKind.MIFARE_GEN1A
            MagicCardType.GEN4 -> blank?.kind == BlankKind.MIFARE_GEN4
            else -> false
        }
        pendingWriteChoice = null
        if (matches) {
            // Already confirmed once by the user to get here; run it now rather than ask again.
            blankConfirmedForThisWrite = true
            requestRun(choice, confirmed = true)
        } else {
            // The probe itself re-identified whatever's actually on the antenna, so ctx now
            // reflects the real blank; suggestNextSteps already offers the one matching command
            // for it (via its own pendingHf branch) rather than the generic three-way choice we
            // started from — show that instead of a stale, now-empty blankCheckIds filter.
            applyOutcome(
                FlowOutcome.Offer(
                    "Expected a ${expected.label} blank, but found ${blank?.kind?.label ?: "no magic capability"}. " +
                        "Place the right blank, or use what's actually here:",
                    TagWorkflowEngine.suggestNextSteps(ctx, connected).map { it.toFlowChoice() }
                )
            )
        }
    }

    // ---------------------------------------------------------------------------------------
    // AutomationRule integration.
    // ---------------------------------------------------------------------------------------
    private var autoRunDepth = 0

    /** Runs every eligible rule's command through [requestRun] (so CommandSafety still gates it); returns true if it launched one. */
    private fun runEligibleRules(): Boolean {
        if (autoRunDepth >= 3) return false // guards against a rule whose own effect re-triggers itself
        val firing = rules.firstNotNullOfOrNull { rule ->
            if (!AutomationEngine.matches(rule, ctx, ctx.lastWriteSucceeded, writeJustFailed)) return@firstNotNullOfOrNull null
            val command = AutomationEngine.commandFor(rule, ctx) ?: return@firstNotNullOfOrNull null
            if (!AutomationEngine.mayAutoRun(rule, command)) return@firstNotNullOfOrNull null
            rule to command
        } ?: return false
        autoRunDepth++
        val (rule, command) = firing
        requestRun(
            FlowChoice(id = "rule_${rule.id}", title = "Rule: ${rule.label}", subtitle = "Ran automatically.", command = command),
            confirmed = true
        )
        return true
    }

    /** Non-auto-run-eligible rule matches become extra, clearly-labeled choices the user can still tap. */
    private fun offeredRuleChoices(): List<FlowChoice> {
        autoRunDepth = 0
        return rules.mapNotNull { rule ->
            if (!AutomationEngine.matches(rule, ctx, ctx.lastWriteSucceeded, writeJustFailed)) return@mapNotNull null
            val command = AutomationEngine.commandFor(rule, ctx)
            if (rule.action != RuleAction.SAVE_CARD && command == null) return@mapNotNull null
            if (command != null && AutomationEngine.mayAutoRun(rule, command)) return@mapNotNull null // already handled automatically
            FlowChoice(
                id = "rule_${rule.id}", title = "Rule: ${rule.label}",
                subtitle = if (rule.action == RuleAction.SAVE_CARD) "Save the current card to the Tag Wallet." else "Runs `$command`.",
                command = command ?: "", destructive = command?.let { CommandSafety.isDestructive(it) } ?: false
            )
        }
    }

    private fun quoteArgPublic(arg: String): String =
        if (arg.any { it.isWhitespace() } && !arg.startsWith("\"")) "\"$arg\"" else arg
}

private sealed interface FlowOutcome {
    data class RunNow(val choice: FlowChoice) : FlowOutcome
    data class Offer(val prompt: String, val choices: List<FlowChoice>) : FlowOutcome
    data class Done(val message: String, val success: Boolean) : FlowOutcome
}

private fun dev.proxmark.pocket.tools.NextStepAction.toFlowChoice() = FlowChoice(
    id = id,
    title = title,
    subtitle = subtitle,
    command = command,
    destructive = isDestructive,
    recommended = isPrimary,
    placementPrompt = placementPrompt,
    phoneNfcKind = phoneNfcKind,
    fileArg = fileArg
)
