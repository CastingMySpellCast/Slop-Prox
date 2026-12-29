package dev.proxmark.pocket

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.proxmark.pocket.terminal.TerminalMacro
import dev.proxmark.pocket.terminal.followOutput
import dev.proxmark.pocket.terminal.rememberTerminalUriHandler
import kotlinx.coroutines.launch

/**
 * Virtualized ANSI terminal console and Saved Command Macros sheet extracted from [Commands].
 */
@Composable
internal fun TerminalConsole(
    model: PocketModel,
    shareText: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val lines = model.terminalLines
    val screenStart = model.terminalScreenStart
    val uriHandler = rememberTerminalUriHandler { model.error = it }
    val listState = rememberLazyListState()
    val horizScroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var copied by remember(lines.size) { mutableStateOf(false) }
    var savedToast by remember(lines.size) { mutableStateOf(false) }
    var findOpen by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var activeMatchCursor by remember { mutableIntStateOf(0) }

    val matchingIndices = remember(lines, findQuery) {
        val q = findQuery.trim()
        if (q.isEmpty()) emptyList()
        else lines.indices.filter { idx -> lines[idx].styled.text.contains(q, ignoreCase = true) }
    }
    LaunchedEffect(matchingIndices.size, findQuery) {
        if (matchingIndices.isNotEmpty()) {
            activeMatchCursor = activeMatchCursor.coerceIn(0, matchingIndices.lastIndex)
            listState.scrollToItem(matchingIndices[activeMatchCursor])
        } else {
            activeMatchCursor = 0
        }
    }

    val atBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            if (total == 0) true
            else {
                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                lastVisible >= total - 2
            }
        }
    }
    var followTail by remember { mutableStateOf(true) }
    LaunchedEffect(listState.isScrollInProgress, atBottom) {
        if (listState.isScrollInProgress) {
            followTail = atBottom
        }
    }
    LaunchedEffect(lines.size, lines.lastOrNull()?.raw, screenStart) {
        if (followTail && !findOpen) listState.followOutput(lines.size, screenStart)
    }

    val extras = LocalPocketExtras.current
    val fontSizeSp = model.terminalFontSizeSp.sp
    val lineHeightSp = (model.terminalFontSizeSp + 6).sp

    Surface(
        modifier = modifier,
        color = extras.terminalBackground,
        contentColor = extras.terminalText,
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, extras.terminalDivider)
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 14.dp).padding(top = 2.dp, bottom = 10.dp)) {
            CappedTextScale {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(8.dp)
                        .background(
                            when {
                                model.hardwareConnected -> extras.statusConnected
                                model.demo -> Color(0xFFFFD43B)
                                else -> extras.terminalAccent
                            },
                            CircleShape
                        )
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "pm3 terminal",
                    Modifier.weight(1f),
                    style = typography.titleSmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val colors = ButtonDefaults.textButtonColors(
                    contentColor = extras.terminalAccent,
                    disabledContentColor = extras.terminalText.copy(alpha = 0.42f)
                )
                TextButton(
                    onClick = { model.terminalWordWrap = !model.terminalWordWrap },
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 5.dp)
                ) { Text(if (model.terminalWordWrap) "Wrap" else "Wide", fontSize = 11.sp) }
                TextButton(
                    onClick = {
                        context.getSystemService(ClipboardManager::class.java)?.let { clipboard ->
                            clipboard.setPrimaryClip(ClipData.newPlainText("Proxmark Terminal", forTransfer(model.plainOutputText())))
                            copied = true
                        }
                    },
                    enabled = lines.isNotEmpty(),
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 5.dp)
                ) { Text(if (copied) "Copied" else "Copy", fontSize = 11.sp) }
                TextButton(
                    onClick = { shareText(model.plainOutputText()) },
                    enabled = lines.isNotEmpty(),
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 5.dp)
                ) { Text("Share", fontSize = 11.sp) }
                TextButton(
                    onClick = model::clearOutput,
                    enabled = lines.isNotEmpty() && !model.busy,
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 5.dp)
                ) { Text("Clear", fontSize = 11.sp) }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                // closes CappedTextScale after the scrolling toolbar row below
                val colors = ButtonDefaults.textButtonColors(
                    contentColor = Color(0xFFD9C7BD),
                    disabledContentColor = Color(0xFF7A706A)
                )
                TextButton(
                    onClick = {
                        findOpen = !findOpen
                        if (!findOpen) findQuery = ""
                    },
                    enabled = lines.isNotEmpty(),
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp)
                ) { Text(if (findOpen) "Close Find" else "Find", fontSize = 11.sp) }
                TextButton(
                    onClick = model::decreaseTerminalFont,
                    enabled = model.terminalFontSizeSp > 10,
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp)
                ) { Text("A−", fontSize = 11.sp) }
                TextButton(
                    onClick = model::increaseTerminalFont,
                    enabled = model.terminalFontSizeSp < 18,
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp)
                ) { Text("A+", fontSize = 11.sp) }
                TextButton(
                    onClick = {
                        if (model.saveTranscriptToVault() != null) savedToast = true
                    },
                    enabled = lines.isNotEmpty(),
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp)
                ) { Text(if (savedToast) "Saved log" else "Save log", fontSize = 11.sp) }
            }
            }

            if (findOpen) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = findQuery,
                        onValueChange = { findQuery = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = {
                            Text("Find in terminal output…", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        },
                        textStyle = typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            color = extras.terminalText
                        ),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = extras.terminalAccent,
                            unfocusedBorderColor = extras.terminalDivider,
                            focusedTextColor = extras.terminalText,
                            unfocusedTextColor = extras.terminalText
                        )
                    )
                    Text(
                        if (matchingIndices.isEmpty()) "0/0" else "${activeMatchCursor + 1}/${matchingIndices.size}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = Color(0xFFFFD43B)
                    )
                    TextButton(
                        onClick = {
                            if (matchingIndices.isNotEmpty()) {
                                activeMatchCursor = (activeMatchCursor - 1 + matchingIndices.size) % matchingIndices.size
                                scope.launch { listState.scrollToItem(matchingIndices[activeMatchCursor]) }
                            }
                        },
                        enabled = matchingIndices.isNotEmpty(),
                        colors = ButtonDefaults.textButtonColors(contentColor = extras.terminalAccent),
                        contentPadding = PaddingValues(horizontal = 5.dp)
                    ) { Text("↑", fontSize = 13.sp) }
                    TextButton(
                        onClick = {
                            if (matchingIndices.isNotEmpty()) {
                                activeMatchCursor = (activeMatchCursor + 1) % matchingIndices.size
                                scope.launch { listState.scrollToItem(matchingIndices[activeMatchCursor]) }
                            }
                        },
                        enabled = matchingIndices.isNotEmpty(),
                        colors = ButtonDefaults.textButtonColors(contentColor = extras.terminalAccent),
                        contentPadding = PaddingValues(horizontal = 5.dp)
                    ) { Text("↓", fontSize = 13.sp) }
                }
            }

            HorizontalDivider(color = extras.terminalDivider)
            Box(Modifier.fillMaxWidth().weight(1f)) {
                CompositionLocalProvider(LocalUriHandler provides uriHandler) {
                    SelectionContainer(Modifier.fillMaxSize()) {
                        if (lines.isEmpty()) {
                            Text(
                                "Ready. Run any RRG/Iceman command below (type `help` or tap a chip).\n" +
                                    "Offline tools, Lua scripts, Wiegand, trace and dump analyzers work without hardware.",
                                Modifier
                                    .fillMaxSize()
                                    .padding(top = 10.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                style = typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                fontSize = fontSizeSp,
                                lineHeight = lineHeightSp,
                                color = extras.terminalText.copy(alpha = 0.65f)
                            )
                        } else {
                            val matchSet = remember(matchingIndices) { matchingIndices.toHashSet() }
                            val activeLineIdx = matchingIndices.getOrNull(activeMatchCursor)
                            val listModifier = if (model.terminalWordWrap) {
                                Modifier.fillMaxSize()
                            } else {
                                Modifier.fillMaxSize().horizontalScroll(horizScroll)
                            }
                            LazyColumn(
                                state = listState,
                                modifier = listModifier.padding(top = 8.dp),
                                contentPadding = PaddingValues(bottom = 8.dp)
                            ) {
                                itemsIndexed(lines, key = { _, line -> line.id }) { idx, line ->
                                    val bg = when {
                                        activeLineIdx == idx -> Color(0xFF4A3618)
                                        idx in matchSet -> Color(0xFF2D251A)
                                        else -> Color.Transparent
                                    }
                                    Text(
                                        text = line.styled,
                                        softWrap = model.terminalWordWrap,
                                        modifier = if (bg != Color.Transparent) {
                                            Modifier.fillMaxWidth().background(bg)
                                        } else Modifier,
                                        style = typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = fontSizeSp,
                                        lineHeight = lineHeightSp,
                                        color = extras.terminalText
                                    )
                                }
                                // room for the blank part of a cleared screen
                                if (screenStart >= 0) item(key = "cleared-screen") {
                                    Spacer(Modifier.fillParentMaxHeight())
                                }
                            }
                        }
                    }
                }
                if (!followTail && lines.isNotEmpty()) {
                    FilledTonalButton(
                        onClick = {
                            followTail = true
                            scope.launch { listState.followOutput(lines.size, screenStart) }
                        },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text("↓ Follow", fontSize = 11.sp)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CommandMacrosSheet(
    macros: List<TerminalMacro>,
    initialCommand: String,
    onDismiss: () -> Unit,
    onRun: (String) -> Unit,
    onLoad: (String) -> Unit,
    onAdd: (label: String, command: String) -> Unit,
    onDelete: (String) -> Unit
) {
    var label by remember { mutableStateOf("") }
    var command by remember(initialCommand) { mutableStateOf(initialCommand) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Saved Command Macros", style = typography.headlineSmall)
            Text(
                "Save frequently used pm3 command sequences for 1-tap execution.",
                style = typography.bodySmall,
                color = colorScheme.onSurfaceVariant
            )

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = label,
                        onValueChange = { label = it },
                        label = { Text("Macro name") },
                        placeholder = { Text("e.g. Sniff & List 14A") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = command,
                        onValueChange = { command = it },
                        label = { Text("pm3 command") },
                        placeholder = { Text("hf mf autopwn --1k -f pocket_smart_keys") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        textStyle = typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                    Button(
                        onClick = {
                            onAdd(label, command)
                            label = ""
                            command = ""
                        },
                        enabled = label.isNotBlank() && command.isNotBlank(),
                        modifier = Modifier.align(Alignment.End)
                    ) { Text("Save Macro") }
                }
            }

            macros.forEachIndexed { idx, macro ->
                Surface(
                    onClick = { onRun(macro.command) },
                    shape = groupShape(idx, macros.size),
                    color = colorScheme.surfaceContainerLowest
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(macro.label, style = typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                macro.command,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(onClick = { onLoad(macro.command) }) {
                            Symbol(R.drawable.ic_commands, "Load into input", tint = colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { onDelete(macro.id) }) {
                            Symbol(R.drawable.ic_delete_outline, "Delete macro", tint = colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}
