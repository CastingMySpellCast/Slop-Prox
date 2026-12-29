package dev.proxmark.pocket.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.R
import dev.proxmark.pocket.ui.*

/** The parts list: every token, component and icon with its name in code. Debug builds only. */
@Composable
fun KitScreen() {
    var choice by rememberSaveable { mutableStateOf("One") }
    var many by rememberSaveable { mutableStateOf("Option 1") }
    var on by rememberSaveable { mutableStateOf(true) }
    var search by rememberSaveable { mutableStateOf("") }
    var sheet by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    Body {
        Note("Every part, named as it is in code. Details are in docs/UI.md.")

        SectionTitle("Actions")
        Row(horizontalArrangement = Arrangement.spacedBy(Space.gap)) {
            Action("Action", Modifier.weight(1f)) {}
            Action("Action, quiet", Modifier.weight(1f), quiet = true) {}
        }
        Row(Modifier.padding(top = Space.gap), Arrangement.spacedBy(Space.gap)) {
            Action("Sheet", Modifier.weight(1f), quiet = true) { sheet = true }
            Action("Confirm", Modifier.weight(1f), quiet = true) { confirm = true }
        }

        SectionTitle("Inputs")
        Column(verticalArrangement = Arrangement.spacedBy(Space.gap)) {
            Choice(listOf("One", "Two", "Three", "Four", "Choice"), choice, { it }, columns = 3) { choice = it }
            Select(List(8) { "Option ${it + 1}" }, many, { "Select: $it" }) { many = it }
            Field("Text", "Field") {}
            Field("Text", "Field with an error", error = "What went wrong and how to fix it") {}
            CodeField("L898902C3", "CodeField") {}
            Output("Output: preformatted text\nthat scrolls sideways instead of wrapping")
        }
    }
    SwitchRow("SwitchRow", "detail", on, R.drawable.ic_tune) { on = it }
        CheckRow("CheckRow", on, { on = it }, Modifier.padding(horizontal = Space.edge))

    Body {
        SectionTitle("Messages")
        Column(verticalArrangement = Arrangement.spacedBy(Space.gap)) {
            Status(Signal.Off, "Status", detail = "Signal.Off")
            Status(Signal.Demo, "Status", detail = "Signal.Demo")
            Status(Signal.On, "Status", detail = "Signal.On")
            Tag("Tag")
            Banner("Banner. Something to know before acting.")
            Note("Note. Ordinary supporting text.")
        }
        SectionTitle("Content") { TextButton(onClick = {}) { Text("trailing") } }
        Panel { Note("Panel", Modifier.padding(16.dp)) }
    }
    RowList(listOf("detail" to null, "detail" to "meta")) { (detail, meta) ->
        ListRow(R.drawable.ic_sensors, "ListRow", detail, meta) {}
    }
    Body {
        Fact("Fact", "value")
        Fact("Fact, block", "Long or multi-line value", block = true)

        SectionTitle("LineChart")
        LineChart(List(60) { Offset(it.toFloat(), 40f / (1f + (it - 18) * (it - 18) / 30f)) }, "start", "end", "Example curve")
        SectionTitle("BarChart")
        BarChart(listOf(29, 34, 26, 38, 33), Modifier.padding(top = 6.dp))

        SectionTitle("Text styles")
        typeCatalog.forEach { (name, style) -> Text(name, Modifier.padding(vertical = 3.dp), style = style()) }

        SectionTitle("Colors")
        colorCatalog.chunked(2).forEach { pair ->
            Row(Modifier.padding(vertical = 5.dp)) {
                pair.forEach { (name, color) ->
                    Row(Modifier.weight(1f), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                        Box(Modifier.size(28.dp).background(color(), Corner.chip)
                            .border(1.dp, colorScheme.outlineVariant, Corner.chip))
                        Text(name, style = typography.bodySmall)
                    }
                }
            }
        }

        SectionTitle("Icons")
        Field(search, "Find an icon", icon = R.drawable.ic_search) { search = it }
        Spacer(Modifier.height(Space.gap))
        val resources = LocalContext.current.resources
        iconCatalog.map { it to resources.getResourceEntryName(it) }.filter { search.trim() in it.second }.chunked(4).forEach { line ->
            Row(Modifier.padding(vertical = 8.dp)) {
                line.forEach { (icon, name) ->
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Symbol(icon)
                        Text(name.removePrefix("ic_").replace("_", "_\u200B"), Modifier.padding(top = 4.dp), style = typography.labelSmall,
                            textAlign = TextAlign.Center, color = colorScheme.onSurfaceVariant)
                    }
                }
                repeat(4 - line.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
    if (sheet) Sheet("Sheet", { sheet = false }) { Body { Note("Short tasks that keep the page behind them in view.") } }
    if (confirm) Confirm("Confirm", "For actions that lose something or can't be undone.", "Delete", "Cancel", danger = true,
        onDismiss = { confirm = false }) { confirm = false }
}

private val typeCatalog = listOf<Pair<String, @Composable () -> TextStyle>>(
    "headlineMedium: a result" to { typography.headlineMedium },
    "headlineSmall: page lead" to { typography.headlineSmall },
    "titleLarge: top bar" to { typography.titleLarge },
    "titleMedium: rows, buttons, sections" to { typography.titleMedium },
    "titleSmall: values" to { typography.titleSmall },
    "bodyLarge: introductions" to { typography.bodyLarge },
    "bodyMedium: everything else" to { typography.bodyMedium },
    "bodySmall: metadata, output" to { typography.bodySmall },
    "labelLarge: compact controls" to { typography.labelLarge },
    "labelMedium: chart axes" to { typography.labelMedium }
)

private val colorCatalog = listOf<Pair<String, @Composable () -> Color>>(
    "surface" to { colorScheme.surface }, "onSurface" to { colorScheme.onSurface },
    "surfaceContainer" to { colorScheme.surfaceContainer }, "onSurfaceVariant" to { colorScheme.onSurfaceVariant },
    "surfaceBright" to { colorScheme.surfaceBright }, "outline" to { colorScheme.outline },
    "secondaryContainer" to { colorScheme.secondaryContainer }, "outlineVariant" to { colorScheme.outlineVariant },
    "primary" to { colorScheme.primary }, "onPrimary" to { colorScheme.onPrimary },
    "primaryContainer" to { colorScheme.primaryContainer }, "onPrimaryContainer" to { colorScheme.onPrimaryContainer },
    "tertiary" to { colorScheme.tertiary }, "error" to { colorScheme.error }
)
