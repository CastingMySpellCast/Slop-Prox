package dev.proxmark.pocket

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily

@Composable
fun CheckScreen(model: PocketModel, kind: TestKind, connect: () -> Unit) {
    val report = model.result
    if (model.demo || report?.demo == true) DemoNotice()
    if (report != null) {
        Reading(report)
    } else {
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp), color = colorScheme.surfaceContainerLowest) {
            Column(Modifier.padding(22.dp)) {
                BadgeIcon(kind)
                Spacer(Modifier.height(18.dp))
                Text(kind.summary, style = typography.titleLarge)
                Text(kind.hint, Modifier.padding(top = 8.dp), color = colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(24.dp))
                if (model.busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(model.progress ?: "Checking connection…", Modifier.padding(top = 10.dp), style = typography.labelLarge)
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val icon = when {
                            !model.connected -> R.drawable.ic_bluetooth_disabled
                            model.transport == dev.proxmark.pocket.transport.TransportKind.USB_OTG -> R.drawable.ic_usb
                            model.transport == dev.proxmark.pocket.transport.TransportKind.WIFI_TCP -> R.drawable.ic_wifi
                            else -> R.drawable.ic_bluetooth_connected
                        }
                        Symbol(icon, tint = colorScheme.primary)
                        Spacer(Modifier.width(10.dp))
                        Text(if (model.connected) model.deviceName else "Connect a reader to continue",
                            style = typography.bodyMedium)
                    }
                }
            }
        }
    }
    if (model.test == null) return
    Spacer(Modifier.height(20.dp))
    when {
        model.busy -> Action(if (model.connecting || model.demo) "Cancel" else "Cancel and disconnect",
            R.drawable.ic_close, model::cancel)
        !model.connected -> {
            Action("Connect device", R.drawable.ic_bluetooth, connect)
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                TextButton(onClick = model::startDemo) { Text("Try demo") }
            }
        }
        else -> {
            if (report != null && kind == TestKind.ANTENNA) {
                Text(kind.hint, Modifier.padding(bottom = 14.dp), color = colorScheme.onSurfaceVariant, style = typography.bodyMedium)
            }
            Action(if (report == null) kind.action else "Run again", if (report == null) kind.icon else R.drawable.ic_refresh,
                model::runCheck)
        }
    }
}

@Composable
private fun Reading(report: Report) {
    Surface(Modifier.fillMaxWidth(), color = colorScheme.surfaceContainerLowest, shape = RoundedCornerShape(28.dp)) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BadgeIcon(report.kind)
                Column(Modifier.padding(start = 12.dp)) {
                    Text(report.device, style = typography.titleMedium)
                    Text(report.date(), style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(22.dp))
            Text(report.summary, style = typography.titleLarge, fontWeight = FontWeight.Medium)
            if (report.kind == TestKind.ANTENNA && report.samples.size == 256) {
                Text("LF sweep", Modifier.padding(top = 20.dp), style = typography.labelLarge)
                Sweep(report.samples)
            }
            if (report.kind == TestKind.LINK) Pings(report.samples)
            Spacer(Modifier.height(16.dp))
            SelectionContainer {
                Column {
                    report.lines.forEach { (key, value) ->
                        HorizontalDivider(color = colorScheme.outlineVariant)
                        if (key == "Build") {
                            Text(key, Modifier.padding(top = 14.dp), color = colorScheme.onSurfaceVariant)
                            Text(value, Modifier.padding(top = 8.dp), fontFamily = FontFamily.Monospace, style = typography.bodySmall)
                        } else {
                            Row(Modifier.fillMaxWidth().padding(vertical = 13.dp)) {
                                Text(key, Modifier.weight(1f), style = typography.bodyMedium, color = colorScheme.onSurfaceVariant)
                                Text(value, Modifier.weight(1.2f), style = typography.titleSmall, textAlign = TextAlign.End)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Pings(samples: List<Int>) {
    val max = samples.max().coerceAtLeast(1)
    Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Bottom) {
        samples.forEachIndexed { index, value ->
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("$value", style = typography.labelMedium)
                Box(Modifier.padding(vertical = 5.dp).fillMaxWidth(.6f).height((60f * value / max).coerceAtLeast(1f).dp)
                    .background(colorScheme.primary, RoundedCornerShape(6.dp)))
                Text("#${index + 1}", style = typography.labelSmall, color = colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun Sweep(samples: List<Int>) {
    val color = colorScheme.primary
    val grid = colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().height(126.dp).padding(vertical = 12.dp)) {
        for (i in 0..3) {
            val y = i * size.height / 3
            drawLine(grid, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
        }
        // Plot the measured samples against frequency, not the linear divider index.
        val low = 12000f / 256
        val high = 12000f / 20
        val maximum = samples.subList(19, 256).max().coerceAtLeast(1)
        val line = Path()
        for (d in 255 downTo 19) {
            val x = (12000f / (d + 1) - low) * size.width / (high - low)
            val y = size.height * (1f - samples[d].toFloat() / maximum)
            if (d == 255) line.moveTo(x, y) else line.lineTo(x, y)
        }
        drawPath(line, color, style = Stroke(2.dp.toPx()))
        line.lineTo(size.width, size.height)
        line.lineTo(0f, size.height)
        line.close()
        drawPath(line, Brush.verticalGradient(listOf(color.copy(alpha = .32f), color.copy(alpha = .03f))))
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("47 kHz", style = typography.labelSmall)
        Text("600 kHz", style = typography.labelSmall)
    }
}

@Composable
private fun DemoNotice() {
    Text("Demo mode  ·  Sample data", Modifier.fillMaxWidth().padding(bottom = 12.dp)
        .background(colorScheme.primaryContainer, CircleShape).padding(horizontal = 16.dp, vertical = 10.dp),
        color = colorScheme.onPrimaryContainer, style = typography.labelLarge, textAlign = TextAlign.Center)
}

private enum class HistoryTab(val label: String) {
    REPORTS("Diagnostics"),
    WALLET("Saved Wallet")
}

@Composable
fun HistoryScreen(model: PocketModel) {
    if (model.demo) DemoNotice()
    val wallet = model.visibleSavedTags
    var tab by remember { mutableStateOf(HistoryTab.REPORTS) }

    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(bottom = 14.dp)) {
        HistoryTab.entries.forEachIndexed { idx, option ->
            val label = when (option) {
                HistoryTab.REPORTS -> "${option.label} (${model.visibleHistory.size})"
                HistoryTab.WALLET -> "${option.label} (${wallet.size})"
            }
            SegmentedButton(
                selected = tab == option,
                onClick = { tab = option },
                shape = SegmentedButtonDefaults.itemShape(idx, HistoryTab.entries.size),
                icon = {}
            ) {
                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }

    if (tab == HistoryTab.WALLET) {
        if (wallet.isEmpty()) {
            Column(Modifier.fillMaxWidth().padding(top = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(84.dp).background(colorScheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                    Symbol(R.drawable.ic_sensors, modifier = Modifier.size(40.dp), tint = colorScheme.primary)
                }
                Text("No saved cards yet", Modifier.padding(top = 20.dp), style = typography.titleLarge)
                Text(
                    "Scan any HF or LF tag in Guided mode and tap Save to Wallet for 1-tap cloning or emulation later.",
                    Modifier.padding(top = 8.dp, bottom = 14.dp),
                    textAlign = TextAlign.Center,
                    color = colorScheme.onSurfaceVariant
                )
                FilledTonalButton(onClick = { model.startGuidedScan("auto") }) { Text("Scan a tag") }
            }
        } else {
            SavedTagWalletSection(
                tags = wallet,
                onLoad = model::loadSavedTagIntoWorkflow,
                onDelete = model::deleteSavedTag,
                showHeading = false
            )
        }
        return
    }

    val items = model.visibleHistory
    if (items.isEmpty()) {
        Column(Modifier.fillMaxWidth().padding(top = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(84.dp).background(colorScheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                Symbol(R.drawable.ic_history, modifier = Modifier.size(40.dp), tint = colorScheme.primary)
            }
            Text("No reports yet", Modifier.padding(top = 20.dp), style = typography.titleLarge)
            Text("Run a diagnostic to save your first report.", Modifier.padding(top = 8.dp, bottom = 14.dp),
                textAlign = TextAlign.Center, color = colorScheme.onSurfaceVariant)
            FilledTonalButton(onClick = { model.navigate(Page.DEVICE) }) { Text("Go to device") }
        }
    } else {
        items.forEachIndexed { index, item ->
            Surface(onClick = { model.view(item) }, shape = groupShape(index, items.size), color = colorScheme.surfaceContainerLowest) {
                Row(Modifier.fillMaxWidth().padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                    BadgeIcon(item.kind)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(item.kind.title, style = typography.titleMedium)
                        Text(item.summary, style = typography.bodyMedium, color = colorScheme.primary)
                        Text(item.device + "  ·  " + item.date(), style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
                    }
                    Symbol(R.drawable.ic_chevron_right)
                }
            }
            Spacer(Modifier.height(3.dp))
        }
    }
}
