package dev.proxmark.pocket.screens

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.PocketModel
import dev.proxmark.pocket.TestKind
import dev.proxmark.pocket.ui.*

@Composable
fun CommandsScreen(app: AppScope) {
    val model = app.model
    val kind = model.command
    Body {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Status(model.signal, when (model.signal) {
                Signal.Demo -> "Demo mode"
                Signal.Busy -> "Connecting…"
                Signal.On -> model.deviceName
                Signal.Off -> "No reader connected"
            }, Modifier.weight(1f), detail = if (model.demo) "Sample data" else null)
            if (!model.busy) when (model.signal) {
                Signal.Demo -> TextButton(onClick = model::disconnect) { Text("Exit demo") }
                Signal.On -> TextButton(onClick = model::disconnect) { Text("Disconnect") }
                else -> TextButton(onClick = model::startDemo) { Text("Try demo") }
            }
        }
        Choice(TestKind.entries, kind, { it.command.substringAfter("hw ").replaceFirstChar(Char::uppercase) },
            Modifier.fillMaxWidth().padding(top = 8.dp), columns = 3, enabled = !model.busy, select = model::choose)
        Options(model, kind)
        Spacer(Modifier.height(20.dp))
        when {
            model.busy -> {
                model.progress?.let { Progress(it, Modifier.padding(bottom = 16.dp)) }
                Action(if (model.demo || model.connecting) "Cancel" else "Cancel and disconnect",
                    quiet = true, onClick = model::cancel)
            }
            model.connected -> Action("Run " + kind.command, onClick = model::runCheck)
            else -> Action("Connect device", onClick = app.connect)
        }
        Output(model.output, !model.busy, model::clearOutput)
    }
}

/** What each command does and any settings it takes. */
@Composable
private fun Options(model: PocketModel, kind: TestKind) {
    val top = Modifier.padding(top = 16.dp)
    when (kind) {
        TestKind.LINK -> {
            Note("Measure round-trip time over Bluetooth.", top)
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Pings", Modifier.weight(1f), style = typography.titleSmall)
                Choice(listOf(1, 5, 10), model.pingCount, Int::toString, Modifier.width(180.dp),
                    enabled = !model.busy, select = model::setRepetitions)
            }
        }
        TestKind.ANTENNA -> Banner(kind.hint, top)
        TestKind.FIRMWARE -> Note(kind.hint, top)
    }
}

@Composable
private fun Output(text: String, idle: Boolean, clear: () -> Unit) {
    val scroll = rememberScrollState()
    val context = LocalContext.current
    var copied by remember(text) { mutableStateOf(false) }
    LaunchedEffect(text, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    SectionTitle("Output") {
        TextButton(onClick = {
            context.getSystemService(ClipboardManager::class.java)?.let { clipboard ->
                clipboard.setPrimaryClip(ClipData.newPlainText("Proxmark Pocket", text.trimEnd()))
                copied = true
            }
        }, enabled = text.isNotBlank()) { Text(if (copied) "Copied" else "Copy") }
        TextButton(onClick = clear, enabled = text.isNotBlank() && idle) { Text("Clear") }
    }
    Panel {
        SelectionContainer {
            Text(text.trimEnd().ifBlank { "Waiting for a command…" },
                Modifier.padding(16.dp).heightIn(min = 100.dp, max = 220.dp)
                    .verticalScroll(scroll).semantics { liveRegion = LiveRegionMode.Polite },
                style = typography.bodySmall, fontFamily = FontFamily.Monospace,
                color = if (text.isBlank()) colorScheme.onSurfaceVariant else colorScheme.onSurface)
        }
    }
}
