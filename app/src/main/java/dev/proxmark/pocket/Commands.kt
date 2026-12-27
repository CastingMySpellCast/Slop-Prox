package dev.proxmark.pocket

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun Commands(model: PocketModel, connect: () -> Unit) {
    val kind = model.command
    val status = when {
        model.demo -> "Demo mode  ·  Sample data"
        model.connecting -> "Checking connection…"
        model.connected -> model.deviceName
        else -> "No reader connected"
    }
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 8.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Symbol(if (model.connected && !model.demo) R.drawable.ic_bluetooth_connected else R.drawable.ic_commands,
            tint = colorScheme.primary)
        Text(status, Modifier.weight(1f).padding(horizontal = 10.dp), style = typography.titleSmall)
        if (!model.busy) {
            when {
                model.demo -> TextButton(onClick = model::disconnect) { Text("Exit demo") }
                model.connected -> TextButton(onClick = model::disconnect) { Text("Disconnect") }
                else -> TextButton(onClick = model::startDemo) { Text("Try demo") }
            }
        }
    }
    Surface(color = colorScheme.surfaceContainerLowest, shape = RoundedCornerShape(26.dp)) {
        Column(Modifier.padding(16.dp)) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                TestKind.entries.forEachIndexed { index, option ->
                    SegmentedButton(selected = kind == option, onClick = { model.choose(option) },
                        enabled = !model.busy,
                        shape = SegmentedButtonDefaults.itemShape(index, TestKind.entries.size),
                        icon = {}) {
                        Text(option.command.substringAfter("hw ").replaceFirstChar { it.uppercase() })
                    }
                }
            }
            Text(kind.command, Modifier.padding(top = 16.dp, bottom = 6.dp),
                fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
            if (kind == TestKind.LINK) {
                Text("Measure round-trip time over Bluetooth.", style = typography.bodyMedium,
                    color = colorScheme.onSurfaceVariant)
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Pings", style = typography.labelLarge)
                    listOf(1, 5, 10).forEach { count ->
                        FilterChip(model.pingCount == count, onClick = { model.setRepetitions(count) },
                            enabled = !model.busy, label = { Text(count.toString()) })
                    }
                }
            } else {
                Text(kind.hint, style = typography.bodyMedium, color = colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(14.dp))
            when {
                model.busy -> {
                    model.progress?.let {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(it, Modifier.padding(vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                            style = typography.labelMedium)
                    }
                    Action(if (model.demo || model.connecting) "Cancel" else "Cancel and disconnect",
                        R.drawable.ic_close, model::cancel)
                }
                model.connected -> Action("Run " + kind.command, R.drawable.ic_play_arrow, model::runCheck)
                else -> Action("Connect device", R.drawable.ic_bluetooth, connect)
            }
        }
    }
    Spacer(Modifier.height(14.dp))
    Output(model.output, !model.busy, model::clearOutput)
}

@Composable
private fun Output(text: String, idle: Boolean, clear: () -> Unit) {
    val scroll = rememberScrollState()
    val context = LocalContext.current
    var copied by remember(text) { mutableStateOf(false) }
    LaunchedEffect(text, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Surface(Modifier.fillMaxWidth(), color = Color(0xFF211D1B), contentColor = Color(0xFFFFF8F4),
        shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(horizontal = 18.dp).padding(top = 4.dp, bottom = 18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Output", Modifier.weight(1f), style = typography.titleMedium)
                val colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFFB693),
                    disabledContentColor = Color(0xFF968D87))
                TextButton(onClick = {
                    context.getSystemService(ClipboardManager::class.java)?.let { clipboard ->
                        clipboard.setPrimaryClip(ClipData.newPlainText("Proxmark Pocket", text.trimEnd()))
                        copied = true
                    }
                }, enabled = text.isNotBlank(), colors = colors) {
                    Text(if (copied) "Copied" else "Copy")
                }
                TextButton(onClick = clear, enabled = text.isNotBlank() && idle, colors = colors) { Text("Clear") }
            }
            HorizontalDivider(color = Color(0xFF504944))
            SelectionContainer {
                Text(text.trimEnd().ifBlank { "Waiting for a command…" },
                    Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 100.dp, max = 214.dp)
                        .verticalScroll(scroll).semantics { liveRegion = LiveRegionMode.Polite },
                    style = typography.bodySmall, fontFamily = FontFamily.Monospace, lineHeight = 19.sp,
                    color = if (text.isBlank()) Color(0xFFC4B9B1) else Color(0xFFF4EEE8))
            }
        }
    }
}
