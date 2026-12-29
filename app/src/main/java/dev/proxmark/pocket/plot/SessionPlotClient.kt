package dev.proxmark.pocket.plot

import dev.proxmark.pocket.SessionController
import dev.proxmark.pocket.nativebridge.Pm3Graph
import dev.proxmark.pocket.nativebridge.Pm3Result
import kotlinx.coroutines.CancellationException

/** The plot window's edits go through the session, queued behind any running command. */
internal class SessionPlotClient(private val controller: SessionController) : PlotClient {
    override val demo get() = controller.demo
    override val stopped get() = controller.clientStopped
    override val lastGraph get() = controller.plotGraph

    // a progress label covers multi step commands between their steps too
    override val busy get() = controller.progress != null || controller.session.isBusy

    override suspend fun execute(command: String): Pm3Result {
        val result = controller.session.execute(command) {}
        if (command.startsWith("data save ")) controller.onResourcesChanged?.invoke()
        return result
    }

    override suspend fun export(): Pm3Graph? = try {
        controller.session.graph()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
