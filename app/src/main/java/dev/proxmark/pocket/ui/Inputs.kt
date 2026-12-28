package dev.proxmark.pocket.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType

/** A [Field] for codes copied from a document: digits only, or capitals without autocorrect. */
@Composable
fun CodeField(value: String, label: String, modifier: Modifier = Modifier, digits: Boolean = false,
              enabled: Boolean = true, onChange: (String) -> Unit) {
    val keyboard = if (digits) KeyboardOptions(keyboardType = KeyboardType.Number)
    else KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false,
        keyboardType = KeyboardType.Ascii)
    OutlinedTextField(value, onChange, modifier.fillMaxWidth(), enabled = enabled, label = { Text(label) },
        singleLine = true, shape = Corner.control, keyboardOptions = keyboard)
}

/** Preformatted text: command output, dumps, code. Scrolls sideways instead of wrapping. */
@Composable
fun Output(text: String, modifier: Modifier = Modifier) {
    Panel(modifier) {
        SelectionContainer {
            Text(text, Modifier.horizontalScroll(rememberScrollState()).padding(Space.row),
                fontFamily = FontFamily.Monospace, style = typography.bodySmall, softWrap = false)
        }
    }
}
