package dev.proxmark.pocket

import dev.proxmark.pocket.tools.HfDumpArtifact
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.tools.AutopwnStageState
import dev.proxmark.pocket.tools.DumpIntelReport
import dev.proxmark.pocket.tools.IntelSeverity
import dev.proxmark.pocket.tools.KnownVaultCard
import kotlinx.coroutines.delay

/**
 * Live multi-core ARM NEON stage HUD rendered during `hf mf autopwn`, `hardnested`,
 * `staticnested`, `darkside`, `fchk`, and `hf iclass loclass`.
 */
@Composable
internal fun AutopwnStageCard(
    state: AutopwnStageState,
    cancelRequested: Boolean,
    onStop: () -> Unit,
    onForceReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    var elapsedSec by remember(state.startedAtMs) { mutableLongStateOf(0L) }
    LaunchedEffect(state.active, state.startedAtMs) {
        while (state.active && state.startedAtMs > 0L) {
            elapsedSec = ((System.currentTimeMillis() - state.startedAtMs) / 1000L).coerceAtLeast(0L)
            delay(500L)
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colorScheme.primaryContainer.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.45f))
    ) {
        Column(
            Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    state.commandTitle.ifBlank { "Key Recovery" },
                    Modifier.weight(1f),
                    style = typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colorScheme.onPrimaryContainer
                )
                Surface(
                    shape = CircleShape,
                    color = colorScheme.primary.copy(alpha = 0.16f)
                ) {
                    val hwTag = buildString {
                        append("${state.cpuCores} cores")
                        state.simdLabel?.let { append(" · $it") }
                        append(" · ${elapsedSec}s")
                    }
                    Text(
                        hwTag,
                        Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colorScheme.primary
                    )
                }
            }
            Text(
                state.stageLabel,
                style = typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = colorScheme.onSurface
            )
            if (state.detail.isNotBlank()) {
                Text(
                    state.detail,
                    style = typography.bodySmall,
                    color = colorScheme.onSurfaceVariant
                )
            }
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (state.keysRecovered > 0) {
                    Text(
                        "${state.keysRecovered} key(s) recovered",
                        Modifier.weight(1f),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colorScheme.primary
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                val armed = forceResetArmed(cancelRequested)
                if (cancelRequested) {
                    FilledTonalButton(
                        onClick = onForceReset,
                        enabled = armed,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colorScheme.errorContainer,
                            contentColor = colorScheme.onErrorContainer
                        ),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        modifier = Modifier.heightIn(min = 32.dp)
                    ) { Text(if (armed) "Force Reset" else "Stopping…", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
                } else {
                    OutlinedButton(
                        onClick = onStop,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        modifier = Modifier.heightIn(min = 32.dp)
                    ) { Text("Stop", fontSize = 11.sp) }
                }
            }
        }
    }
}

/**
 * Offline post-dump intelligence card showing weaknesses, value blocks, text hints,
 * and exact clone-blank guidance immediately after any MIFARE/NTAG dump finishes.
 */
@Composable
internal fun DumpIntelCard(
    intel: DumpIntelReport,
    autoHarvestedKeys: Int = 0,
    onOpenEditor: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, colorScheme.outlineVariant.copy(alpha = 0.7f))
    ) {
        Column(
            Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Instant Dump Intelligence",
                    Modifier.weight(1f),
                    style = typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                if (autoHarvestedKeys > 0) {
                    Surface(shape = CircleShape, color = colorScheme.primaryContainer) {
                        Text(
                            "+$autoHarvestedKeys key(s) saved",
                            Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            style = typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = colorScheme.onPrimaryContainer
                        )
                    }
                }
                if (onOpenEditor != null) {
                    TextButton(
                        onClick = onOpenEditor,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) { Text("Inspect", fontSize = 12.sp) }
                }
            }
            Surface(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = colorScheme.secondaryContainer.copy(alpha = 0.6f)
            ) {
                Text(
                    "Copying this card: ${intel.cloneRecommendation}",
                    Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    style = typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = colorScheme.onSecondaryContainer
                )
            }
            intel.findings.take(4).forEach { f ->
                val dotColor = when (f.severity) {
                    IntelSeverity.WARN -> colorScheme.error
                    IntelSeverity.GOOD -> colorScheme.primary
                    IntelSeverity.INFO -> colorScheme.onSurfaceVariant
                }
                Column(Modifier.padding(top = 2.dp)) {
                    Text(
                        "• ${f.label}",
                        style = typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = dotColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        f.detail,
                        style = typography.bodySmall,
                        color = colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * Shown in Guided Flow when a newly scanned UID already has a saved dump in `~/.proxmark3/`,
 * letting operators reload the existing dump instantly instead of re-cracking from scratch.
 */
@Composable
internal fun KnownVaultCardBanner(
    known: KnownVaultCard,
    onUseExisting: () -> Unit,
    onOpenVault: () -> Unit,
    modifier: Modifier = Modifier,
    /** The saved dump of another card, which loading this one stops offering to copy. */
    replaces: HfDumpArtifact? = null
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = colorScheme.tertiaryContainer.copy(alpha = 0.65f),
        border = BorderStroke(1.dp, colorScheme.tertiary.copy(alpha = 0.4f))
    ) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                "Already saved · UID ${known.uidCompact}",
                style = typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = colorScheme.onTertiaryContainer
            )
            Text(
                "Found saved dump `${known.dumpFile.name}`${known.keyFile?.let { " + `${it.name}`" }.orEmpty()}. Skip re-cracking and jump straight to Clone / Emulate.",
                style = typography.bodySmall,
                color = colorScheme.onTertiaryContainer.copy(alpha = 0.9f)
            )
            if (known.differs) Text(
                "Another saved dump of this ID holds something else. It may be of a copy: check the Vault first.",
                style = typography.bodySmall,
                color = colorScheme.error
            )
            if (replaces != null && !known.uidCompact.equals(replaces.uidOrId, ignoreCase = true)) Text(
                "Loading it replaces the saved ${replaces.title} (UID ${replaces.uidOrId}) as the card to copy.",
                style = typography.bodySmall,
                color = colorScheme.error
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onUseExisting,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = 34.dp)
                ) { Text("Load Existing Dump", fontSize = 12.sp) }
                OutlinedButton(
                    onClick = onOpenVault,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = 34.dp)
                ) { Text("Open in Editor", fontSize = 12.sp) }
            }
        }
    }
}
