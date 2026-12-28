package dev.proxmark.pocket.flow

import dev.proxmark.pocket.tools.DetectedTag
import dev.proxmark.pocket.tools.PhoneNfcStepKind

/**
 * The seven "if this, then that" tasks the Home page drives. Each is a chain of steps: run a
 * command, read its parsed outcome, then either continue automatically or offer choices with one
 * recommended.
 */
enum class FlowTask(val label: String) {
    SCAN("Scan"),
    COPY("Copy"),
    WRITE("Write"),
    EMULATE("Emulate"),
    SNIFF("Sniff"),
    UNLOCK("Unlock"),
    WIPE("Wipe")
}

/**
 * One offered next action. [command] may be several `;`-joined commands, same convention as
 * [dev.proxmark.pocket.tools.NextStepAction]. A blank [command] means this choice has no pm3
 * command at all — [dev.proxmark.pocket.flow.FlowEngine.choose] is then a no-op, and the screen is
 * expected to recognize the choice specially instead: [phoneNfcKind] non-null means "launch the
 * phone-NFC flow for this"; otherwise it is a `SAVE_CARD` automation rule, meaning "save the
 * current tag/dump to the Tag Wallet". Either way, once the screen has done its own work it should
 * call [dev.proxmark.pocket.flow.FlowEngine.acknowledge] with this choice's [id] so the trail and
 * the rest of the flow can continue.
 */
data class FlowChoice(
    val id: String,
    val title: String,
    val subtitle: String,
    val command: String,
    val destructive: Boolean = false,
    val recommended: Boolean = false,
    val placementPrompt: String? = null,
    val phoneNfcKind: PhoneNfcStepKind? = null,
    val fileArg: String? = null
)

enum class TrailStatus { RUNNING, OK, ERROR, STOPPED }

/** One executed step, kept so the screen can show the whole history of a run. */
data class TrailEntry(
    val id: String,
    val label: String,
    val command: String,
    val status: TrailStatus,
    val summary: String = "",
    val startedAtMs: Long = System.currentTimeMillis()
)

/** Where a running flow currently stands. */
sealed interface FlowPhase {
    data object Idle : FlowPhase
    data object Running : FlowPhase
    data class AwaitingChoice(val prompt: String, val choices: List<FlowChoice>) : FlowPhase
    data class AwaitingConfirmation(val choice: FlowChoice) : FlowPhase
    data class Finished(val message: String, val success: Boolean) : FlowPhase
    data class Failed(val message: String) : FlowPhase
}

/** Observable snapshot the screen renders; emitted on a [kotlinx.coroutines.flow.StateFlow]. */
data class FlowState(
    val task: FlowTask? = null,
    val phase: FlowPhase = FlowPhase.Idle,
    val trail: List<TrailEntry> = emptyList(),
    val tag: DetectedTag? = null,
    val progressText: String = "",
    val canStop: Boolean = false
)
