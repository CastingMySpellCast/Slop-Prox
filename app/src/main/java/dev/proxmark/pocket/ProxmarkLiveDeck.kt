package dev.proxmark.pocket

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.screens.cramped
import java.util.Locale

/**
 * Live RF Instrument Deck rendered on the Device screen whenever a real Proxmark3 / Proxmark5
 * is connected — transforming the home view from a static connect card into an active hardware bench
 * with live LF/HF antenna health bars, board capability badges, and Proxmark-exclusive RF shortcuts.
 */
@Composable
internal fun ProxmarkLiveDeck(
    model: PocketModel,
    explore3d: () -> Unit
) {
    var disconnecting by remember { mutableStateOf(false) }
    if (disconnecting) ConfirmDisconnect(model) { disconnecting = false }
    val extras = LocalPocketExtras.current
    val tel = model.telemetry

    // 1. Compact Glowing Hardware Telemetry Hero Card
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = colorScheme.primaryContainer,
        border = BorderStroke(1.5.dp, extras.statusConnected.copy(alpha = 0.65f))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            CappedTextScale(1.3f) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // the pill takes what the buttons leave, or large text pushes them off the card
                Box(Modifier.weight(1f).padding(end = 6.dp)) {
                Surface(shape = CircleShape, color = colorScheme.surface.copy(alpha = 0.85f)) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.size(8.dp).background(extras.statusConnected, CircleShape))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "LIVE · ${model.linkLabel}" + (model.latency?.let { " · ${it}ms" } ?: ""),
                            fontFamily = FontFamily.Monospace,
                            style = typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = colorScheme.onSurface
                        )
                    }
                }
                }
                FilledTonalButton(
                    onClick = explore3d,
                    enabled = model.canOpen(Page.VIEWER),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    shape = CircleShape
                ) {
                    Symbol(R.drawable.ic_view3d, "Explore in 3D", modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("3D", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
                IconButton(
                    onClick = { model.runTerminalCommand("hw status", switchToTerminal = false) },
                    enabled = !model.busy
                ) {
                    Symbol(R.drawable.ic_refresh, "Refresh hardware status", modifier = Modifier.size(18.dp))
                }
            }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                val icon = when (model.transport) {
                    TransportKind.USB_OTG -> R.drawable.ic_usb
                    TransportKind.WIFI_TCP -> R.drawable.ic_wifi
                    else -> R.drawable.ic_bluetooth_connected
                }
                Box(
                    Modifier
                        .size(42.dp)
                        .background(colorScheme.primary, RoundedCornerShape(13.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Symbol(icon, tint = colorScheme.onPrimary, modifier = Modifier.size(22.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        model.deviceName,
                        style = typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        listOfNotNull(tel.boardLabel, tel.mcuLabel, tel.osVersion ?: model.clientVersion)
                            .joinToString(" · "),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Hardware capability badges
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                HwChip("HF 13.56 MHz", active = true)
                HwChip("LF 125/134 kHz", active = true)
                if (tel.hasFlash || model.workflow.capabilities.hasRdv4Flash) HwChip("RDV4 Flash", active = true)
                if (tel.hasSmartcard || model.workflow.capabilities.hasRdv4Smartcard) HwChip("ISO-7816 Smartcard", active = true)
                if (tel.hasBtAddon) HwChip("Blue Shark BT", active = true)
                if (tel.isPm5 || model.isPm5) HwChip("PM5 BWM", active = true)
                tel.fpgaMode?.let { HwChip("FPGA: $it", active = true) }
            }

            val stacked = cramped()
            CappedTextScale {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                maxItemsInEachRow = if (stacked) 1 else 2
            ) {
                Button(
                    onClick = { model.setFieldMode(true) },
                    modifier = Modifier.weight(1.4f).heightIn(min = 48.dp),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                ) {
                    Symbol(R.drawable.ic_sensors, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Open Field Cockpit", fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
                        textAlign = TextAlign.Center)
                }
                OutlinedButton(
                    onClick = { if (model.busy) disconnecting = true else model.disconnect() },
                    modifier = Modifier.weight(0.9f).heightIn(min = 48.dp),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                ) {
                    Text("Disconnect", fontSize = 13.sp, textAlign = TextAlign.Center)
                }
            }
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    // 2. Dual-Band Antenna Health Deck (LF 125 kHz + HF 13.56 MHz visual voltage bars)
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // capped, or the title breaks mid-word beside its button
            CappedTextScale(1.3f) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Symbol(R.drawable.ic_equalizer, tint = colorScheme.primary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Dual-Band Antenna Meters", style = typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                TextButton(
                    onClick = { model.runTerminalCommand("hw tune", switchToTerminal = false) },
                    enabled = !model.busy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) { Text("Tune Both", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
            }
            }

            AntennaBarRow(
                label = "LF 125 kHz",
                mv = tel.lf125Mv,
                grade = tel.lfGrade.takeIf { tel.lf125Mv == tel.lfTuneMv } ?: AntennaGrade.UNKNOWN,
                subtext = tel.lfOptimalKhz ?: tel.lf134Mv?.let { "134 kHz: %.2f V".format(Locale.US, it / 1000.0) },
                accent = extras.statusConnected
            )
            AntennaBarRow(
                label = "HF 13.56 MHz",
                mv = tel.hfMv,
                grade = tel.hfGrade.takeIf { tel.hfMv == tel.hfTuneMv } ?: AntennaGrade.UNKNOWN,
                subtext = null,
                accent = colorScheme.primary
            )

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = { model.runTerminalCommand("lf tune", switchToTerminal = true) },
                    enabled = !model.busy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                ) { Text("Live LF Meter", fontSize = 12.sp) }
                FilledTonalButton(
                    onClick = { model.runTerminalCommand("hf tune", switchToTerminal = true) },
                    enabled = !model.busy,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                ) { Text("Live HF Meter", fontSize = 12.sp) }
            }
        }
    }

    // Active tag / command live status bar if present
    model.workflow.detectedTag?.let { tag ->
        Spacer(Modifier.height(10.dp))
        Surface(
            onClick = {
                model.navigate(Page.HOME)
            },
            Modifier.fillMaxWidth().alpha(if (model.canOpen(Page.HOME)) 1f else .5f),
            enabled = model.canOpen(Page.HOME),
            shape = RoundedCornerShape(16.dp),
            color = colorScheme.secondaryContainer,
            border = BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.4f))
        ) {
            Row(
                Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Active Tag · ${tag.title}",
                        style = typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = colorScheme.onSecondaryContainer
                    )
                    Text(
                        tag.summaryBadge,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                    )
                }
                Text("Next Steps →", style = typography.labelMedium, fontWeight = FontWeight.Bold, color = colorScheme.primary)
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // 3. Proxmark-Exclusive RF Superpowers Grid (capabilities beyond phone NFC)
    Text(
        "Proxmark RF Bench",
        Modifier.padding(start = 4.dp, bottom = 8.dp),
        style = typography.titleMedium,
        fontWeight = FontWeight.SemiBold
    )
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        maxItemsInEachRow = if (cramped()) 1 else 2
    ) {
        BenchActionTile(
            title = "Auto Scan",
            subtitle = "Dual HF + LF",
            badge = "AUTO",
            modifier = Modifier.weight(1f),
            enabled = !model.busy
        ) { model.startGuidedScan("auto") }
        BenchActionTile(
            title = "MIFARE Crack",
            subtitle = "Autopwn / Hardnested",
            badge = "HF",
            modifier = Modifier.weight(1f),
            enabled = !model.busy
        ) { model.runTerminalCommand("hf mf autopwn", switchToTerminal = true) }
        BenchActionTile(
            title = "LF 125 kHz",
            subtitle = "EM / HID / T5577",
            badge = "LF",
            modifier = Modifier.weight(1f),
            enabled = !model.busy
        ) { model.startGuidedScan("lf search") }
        BenchActionTile(
            title = "RF Sniff",
            subtitle = "14A Trace Capture",
            badge = "SNIFF",
            modifier = Modifier.weight(1f),
            enabled = !model.busy
        ) { model.runTerminalCommand("hf 14a sniff -i", switchToTerminal = true) }
        BenchActionTile(
            title = "Oscilloscope",
            subtitle = "LF Graph + Demod",
            badge = "SCOPE",
            modifier = Modifier.weight(1f),
            enabled = !model.busy
        ) { model.runTerminalCommand("lf read", switchToTerminal = true) }
        BenchActionTile(
            title = "pm3> Console",
            subtitle = "Full Iceman CLI",
            badge = "CLI",
            modifier = Modifier.weight(1f),
            enabled = true
        ) { model.navigate(Page.COMMANDS) }
    }
}

@Composable
private fun HwChip(label: String, active: Boolean) {
    Surface(
        shape = CircleShape,
        color = if (active) colorScheme.surface.copy(alpha = 0.72f) else colorScheme.surfaceContainer
    ) {
        Text(
            label,
            Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = colorScheme.onSurface
        )
    }
}

@Composable
private fun AntennaBarRow(
    label: String,
    mv: Int?,
    grade: AntennaGrade,
    subtext: String?,
    accent: Color
) {
    val fraction = ((mv ?: 0) / 45_000f).coerceIn(0f, 1f)
    val barColor = when (grade) {
        AntennaGrade.STRONG -> accent
        AntennaGrade.OK -> Color(0xFFF59E0B)
        AntennaGrade.WEAK -> colorScheme.error
        AntennaGrade.UNKNOWN -> colorScheme.outlineVariant
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = typography.labelMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Text(
                if (mv != null) "%.2f V  ·  %s".format(Locale.US, mv / 1000.0, grade.label) else "Tap Tune Both",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = if (mv != null) barColor else colorScheme.onSurfaceVariant
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(7.dp)
                .clip(CircleShape)
                .background(colorScheme.surfaceContainerHighest)
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(if (mv != null) fraction.coerceAtLeast(0.05f) else 0f)
                    .clip(CircleShape)
                    .background(barColor)
            )
        }
        if (!subtext.isNullOrBlank()) {
            Text(subtext, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun BenchActionTile(
    title: String,
    subtitle: String,
    badge: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val extras = LocalPocketExtras.current
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(18.dp),
        color = colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = extras.cardBorderAlpha)),
        modifier = modifier
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    style = typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Surface(shape = CircleShape, color = colorScheme.primaryContainer) {
                    Text(
                        badge,
                        Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        color = colorScheme.onPrimaryContainer
                    )
                }
            }
            Text(
                subtitle,
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
