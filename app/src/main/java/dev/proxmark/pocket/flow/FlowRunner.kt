package dev.proxmark.pocket.flow

import dev.proxmark.pocket.nativebridge.Pm3Engine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Outcome of one command run through [FlowRunner.run]. */
data class FlowRunResult(val status: Int, val output: String, val error: String? = null) {
    val ok: Boolean get() = status == 0
}

/**
 * The thin, test-doubleable seam between [FlowEngine] and the real client. [Pm3Engine.execute] is
 * a blocking call, so [run] hops to [Dispatchers.IO] itself — callers never block their own thread.
 */
interface FlowRunner {
    val connected: Boolean
    suspend fun run(command: String, onChunk: (String) -> Unit = {}): FlowRunResult
    fun cancel()
    fun kill()
}

/** Splits a `;`-joined [dev.proxmark.pocket.tools.NextStepAction]-style command and runs each part in turn. */
suspend fun FlowRunner.runChain(command: String, onChunk: (String) -> Unit = {}): FlowRunResult {
    val parts = command.split(';').map { it.trim() }.filterNot { it.isEmpty() }
    if (parts.isEmpty()) return FlowRunResult(0, "")
    var last = FlowRunResult(0, "")
    val combined = StringBuilder()
    for (part in parts) {
        last = run(part, onChunk)
        combined.append(last.output)
        if (!last.ok) break
    }
    return FlowRunResult(last.status, combined.toString(), last.error)
}

class EngineFlowRunner(private val engine: Pm3Engine) : FlowRunner {
    override val connected: Boolean get() = engine.isConnected()

    override suspend fun run(command: String, onChunk: (String) -> Unit): FlowRunResult =
        withContext(Dispatchers.IO) {
            val result = engine.execute(command, onChunk)
            FlowRunResult(result.status, result.output, result.error)
        }

    override fun cancel() = engine.cancel()
    override fun kill() = engine.kill()
}
