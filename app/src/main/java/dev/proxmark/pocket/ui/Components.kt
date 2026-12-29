package dev.proxmark.pocket.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.R

// Building blocks shared by every screen. They take plain values and callbacks and never
// see PocketModel, so any screen can use them. The gallery in docs/UI.md shows each one.

@Composable
fun Symbol(id: Int, description: String? = null, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current) {
    Icon(painterResource(id), description, modifier.size(24.dp), tint)
}

@Composable
fun TopBar(title: String, modifier: Modifier = Modifier, back: (() -> Unit)? = null,
           actions: @Composable RowScope.() -> Unit = {}) {
    Row(modifier.fillMaxWidth().heightIn(min = 64.dp)
        .padding(start = if (back == null) Space.edge else 8.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (back != null) IconButton(onClick = back) { Symbol(R.drawable.ic_arrow_back, "Back") }
        Text(title, Modifier.weight(1f).padding(start = if (back == null) 0.dp else 4.dp).semantics { heading() },
            style = typography.titleLarge)
        actions()
    }
}

/** Page content inside the screen margins. Leave [ListRow]s outside it. */
@Composable
fun Body(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().padding(horizontal = Space.edge), content = content)
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(modifier.fillMaxWidth().padding(top = Space.section, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f).semantics { heading() }, style = typography.titleMedium,
            fontWeight = FontWeight.SemiBold)
        trailing()
    }
}

/** Supporting text. */
@Composable
fun Note(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = typography.bodyMedium, color = colorScheme.onSurfaceVariant)
}

/** The one filled container: artwork, output, anything that needs setting apart from the page. */
@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = Corner.panel, color = colorScheme.surfaceContainer, content = content)
}

/** A button. Show at most one filled action per screen and make the others [quiet]. */
@Composable
fun Action(label: String, modifier: Modifier = Modifier.fillMaxWidth(), quiet: Boolean = false,
           enabled: Boolean = true, onClick: () -> Unit) {
    val text = @Composable { Text(label, style = typography.titleMedium, textAlign = TextAlign.Center) }
    val size = modifier.heightIn(min = 52.dp)
    val padding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)
    if (quiet) OutlinedButton(onClick, size, enabled, Corner.control, contentPadding = padding,
        border = BorderStroke(1.dp, colorScheme.outline.copy(alpha = if (enabled) 1f else .38f)),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = colorScheme.onSurface)) { text() }
    else Button(onClick, size, enabled, Corner.control, contentPadding = padding) { text() }
}

/** Pick one of a few short options. Wraps after [columns] and becomes a [Select] past six. */
@Composable
fun <T> Choice(options: List<T>, selected: T, label: (T) -> String, modifier: Modifier = Modifier,
               columns: Int = options.size, enabled: Boolean = true, select: (T) -> Unit) {
    if (options.size > 6) return Select(options, selected, label, modifier, enabled, select)
    // With large text on a narrow phone, words side by side break apart ("Syste/m"), so they stack.
    val configuration = LocalConfiguration.current
    val perLine = if (columns > 2 && LocalDensity.current.fontScale >= 1.6f && configuration.screenWidthDp < 400) 1
        else columns
    Column(modifier.alpha(if (enabled) 1f else .5f).background(colorScheme.surfaceContainer, Corner.control)
        .padding(2.dp).selectableGroup(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        options.chunked(perLine).forEach { line ->
            Row {
                line.forEach { option ->
                    val chosen = option == selected
                    Box(Modifier.weight(1f).clip(Corner.chip)
                        .then(if (!chosen) Modifier else Modifier.background(colorScheme.surfaceBright)
                            .border(1.dp, colorScheme.outline, Corner.chip))
                        .selectable(chosen, enabled = enabled, role = Role.RadioButton) { select(option) }
                        .heightIn(min = 48.dp).padding(8.dp), contentAlignment = Alignment.Center) {
                        Text(label(option), style = typography.labelLarge, textAlign = TextAlign.Center,
                            fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (chosen) colorScheme.onSurface else colorScheme.onSurfaceVariant)
                    }
                }
                repeat(perLine - line.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** Pick one of many options from a [Sheet]. */
@Composable
fun <T> Select(options: List<T>, selected: T, label: (T) -> String, modifier: Modifier = Modifier,
               enabled: Boolean = true, select: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(modifier.fillMaxWidth().alpha(if (enabled) 1f else .5f).clip(Corner.control)
        .border(1.dp, colorScheme.outline, Corner.control)
        .clickable(enabled, role = Role.DropdownList) { open = true }
        .heightIn(min = 52.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label(selected), Modifier.weight(1f), style = typography.titleMedium)
        Symbol(R.drawable.ic_expand_more, tint = colorScheme.onSurfaceVariant)
    }
    if (open) Sheet("Choose", { open = false }) {
        Column(Modifier.padding(top = 8.dp).selectableGroup()) {
            options.forEach { option ->
                Row(Modifier.fillMaxWidth().selectable(option == selected, role = Role.RadioButton) {
                    open = false
                    select(option)
                }.heightIn(min = 52.dp).padding(horizontal = Space.edge), verticalAlignment = Alignment.CenterVertically) {
                    Text(label(option), Modifier.weight(1f), style = typography.bodyLarge)
                    if (option == selected) Symbol(R.drawable.ic_check, tint = colorScheme.primary)
                }
            }
        }
    }
}

/** One line of text input. The label stays visible while typing. */
@Composable
fun Field(value: String, label: String, modifier: Modifier = Modifier, icon: Int? = null, error: String? = null,
          onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
        shape = Corner.control, isError = error != null, supportingText = error?.let { { Text(it) } },
        leadingIcon = icon?.let { { Symbol(it, tint = colorScheme.onSurfaceVariant) } },
        trailingIcon = if (value.isEmpty()) null else {
            { IconButton(onClick = { onChange("") }) { Symbol(R.drawable.ic_close, "Clear") } }
        })
}

/** Something to know before acting. Use [Note] for ordinary explanations. */
@Composable
fun Banner(text: String, modifier: Modifier = Modifier, icon: Int = R.drawable.ic_info) {
    Surface(modifier.fillMaxWidth(), shape = Corner.control, color = colorScheme.primaryContainer) {
        Row(Modifier.padding(14.dp), Arrangement.spacedBy(12.dp)) {
            Symbol(icon, modifier = Modifier.size(20.dp))
            Text(text, style = typography.bodyMedium)
        }
    }
}

/** A short label for state that isn't a connection, such as sample data. */
@Composable
fun Tag(text: String, modifier: Modifier = Modifier) {
    Surface(modifier, shape = Corner.chip, color = colorScheme.primaryContainer) {
        Text(text, Modifier.padding(horizontal = 10.dp, vertical = 5.dp), style = typography.labelLarge)
    }
}

/** Lays out [ListRow]s with dividers between them. */
@Composable
fun <T> RowList(items: List<T>, row: @Composable (T) -> Unit) {
    Column {
        items.forEachIndexed { index, item ->
            if (index > 0) HorizontalDivider(Modifier.padding(start = Space.edge + 40.dp, end = Space.edge),
                color = colorScheme.outlineVariant)
            row(item)
        }
    }
}

@Composable
fun ListRow(icon: Int, title: String, detail: String, meta: String? = null, enabled: Boolean = true,
            onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().alpha(if (enabled) 1f else .5f).clickable(enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = Space.edge, vertical = Space.row), verticalAlignment = Alignment.CenterVertically) {
        Symbol(icon, tint = colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            Text(title, style = typography.titleMedium)
            Text(detail, style = typography.bodyMedium,
                color = if (meta == null) colorScheme.onSurfaceVariant else colorScheme.onSurface)
            if (meta != null) Text(meta, style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
        }
        Symbol(R.drawable.ic_chevron_right, modifier = Modifier.size(20.dp), tint = colorScheme.onSurfaceVariant)
    }
}

/** An on/off setting. Without an [icon] the text still lines up with [ListRow]s around it. */
@Composable
fun SwitchRow(title: String, detail: String, checked: Boolean, icon: Int? = null, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange)
        .padding(horizontal = Space.edge, vertical = Space.row), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) Symbol(icon, tint = colorScheme.onSurfaceVariant) else Spacer(Modifier.width(24.dp))
        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            Text(title, style = typography.titleMedium)
            Note(detail)
        }
        Switch(checked, onCheckedChange = null)
    }
}

/** A labelled reading. Set [block] for long or multi-line values. */
@Composable
fun Fact(label: String, value: String, block: Boolean = false) {
    HorizontalDivider(color = colorScheme.outlineVariant)
    if (block) Column(Modifier.fillMaxWidth().padding(vertical = Space.row)) {
        Note(label)
        Text(value, Modifier.padding(top = 6.dp), fontFamily = FontFamily.Monospace, style = typography.bodySmall)
    } else if (LocalDensity.current.fontScale >= 1.6f) Column(Modifier.fillMaxWidth().padding(vertical = Space.row)) {
        // beside each other, large text breaks a label mid-word
        Note(label)
        Text(value, style = typography.titleSmall)
    } else Row(Modifier.fillMaxWidth().padding(vertical = Space.row)) {
        Note(label, Modifier.weight(1f))
        Text(value, Modifier.weight(1.2f), style = typography.titleSmall, textAlign = TextAlign.End)
    }
}

enum class Signal { Off, Busy, Demo, On }

/** Connection state. The words carry the meaning and the dot only supports them. */
@Composable
fun Status(signal: Signal, text: String, modifier: Modifier = Modifier, detail: String? = null) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (signal == Signal.Busy) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
        else Box(Modifier.size(8.dp).background(when (signal) {
            Signal.Demo -> colorScheme.primary
            Signal.On -> colorScheme.tertiary
            else -> colorScheme.outline
        }, CircleShape))
        Text(text, style = typography.bodyMedium, fontWeight = FontWeight.Medium)
        if (detail != null) Note(detail, Modifier.weight(1f, fill = false))
    }
}

@Composable
fun Progress(text: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(text, Modifier.padding(top = Space.gap).semantics { liveRegion = LiveRegionMode.Polite },
            style = typography.labelLarge)
    }
}

@Composable
fun EmptyState(title: String, text: String, action: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Space.edge).padding(top = 96.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, style = typography.titleLarge)
        Text(text, Modifier.padding(top = 6.dp, bottom = 20.dp), style = typography.bodyMedium,
            textAlign = TextAlign.Center, color = colorScheme.onSurfaceVariant)
        Action(action, Modifier, quiet = true, onClick = onClick)
    }
}

/** A two-button dialog, or with no [dismiss] a single one. Set [danger] when confirming loses something. */
@Composable
fun Confirm(title: String, text: String, confirm: String, dismiss: String?, danger: Boolean = false,
            other: String? = null, onOther: () -> Unit = {}, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, shape = Corner.panel,
        title = { Text(title, style = typography.titleLarge) },
        // a long warning has to be readable to its end on a small phone
        text = { Note(text, Modifier.verticalScroll(rememberScrollState())) },
        dismissButton = dismiss?.let { label -> {
            // a second way on sits beside Close, which stays what a tap outside does
            Row {
                TextButton(onClick = onDismiss) { Text(label) }
                if (other != null) TextButton(onClick = onOther) { Text(other) }
            }
        } },
        confirmButton = { TextButton(onClick = onConfirm) {
            Text(confirm, color = if (danger) colorScheme.error else Color.Unspecified)
        } })
}

/** A bottom sheet with a title. Wrap anything but [ListRow]s in [Body]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheet(title: String, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = Space.section)) {
            Text(title, Modifier.padding(horizontal = Space.edge).semantics { heading() }, style = typography.headlineSmall)
            content()
        }
    }
}

/** A checkbox and its words as one control, so a tap on either works and a screen reader names it. */
@Composable
fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier,
             detail: String? = null) {
    Row(modifier.toggleable(checked, role = Role.Checkbox, onValueChange = onChange).heightIn(min = 48.dp)
        .padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null, Modifier.padding(start = 2.dp, end = 10.dp))
        Column(Modifier.weight(1f, fill = false)) {
            Text(label, style = typography.bodyMedium)
            if (detail != null) Note(detail)
        }
    }
}
