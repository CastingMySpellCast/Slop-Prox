package dev.proxmark.pocket.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.AppScope
import dev.proxmark.pocket.settings.*
import dev.proxmark.pocket.ui.*

/** How the bundled client is started, and the preferences it keeps itself. */
@Composable
fun ClientScreen(app: AppScope) {
    val model = app.model
    val cpus = remember { ClientStartOptions.onlineCpus() }
    StartOptionsEditor(model.startOptions, cpus, model::applyStartOptions)
    // nothing to read while a command holds the client
    LaunchedEffect(Unit) { if (model.clientPreferences == null && !model.busy) model.loadClientPreferences() }
    PreferencesEditor(model.clientPreferences, model.preferencesBusy, model.preferencesError,
        model.preferencesNotice, model.startOptions.incognito, model::loadClientPreferences, model::applyPreference)
}

@Composable
fun StartOptionsEditor(options: ClientStartOptions, cpus: Int, apply: (ClientStartOptions) -> Unit) {
    Body {
        SectionTitle("How the client starts")
        Note("A change here restarts the Proxmark client, and a connected reader reconnects.")
        Spacer(Modifier.height(Space.row))
        Text("Processor cores for key recovery", style = typography.titleSmall)
        Spacer(Modifier.height(Space.gap))
        Select(listOf(0) + (1 until cpus), options.cpuThreads.takeIf { it < cpus } ?: 0,
            { if (it == 0) "All cores (fastest)" else "$it of $cpus" }) { apply(options.copy(cpuThreads = it)) }
        Spacer(Modifier.height(Space.row))
        Text("Debug messages", style = typography.titleSmall)
        Spacer(Modifier.height(Space.gap))
        Select(listOf(null) + ClientDebugLevel.entries, options.debugLevel, ::debugStartLabel) {
            apply(options.copy(debugLevel = it))
        }
    }
    SwitchRow("Assume a Proxmark5 when offline", "Shows Proxmark5 commands while no reader is connected",
        options.assumePm5) { apply(options.copy(assumePm5 = it)) }
}

private fun debugStartLabel(level: ClientDebugLevel?) = when (level) {
    null -> "Use the preference below"
    ClientDebugLevel.OFF -> "Off"
    ClientDebugLevel.SIMPLE -> "Some"
    ClientDebugLevel.FULL -> "Everything"
}

/** The client's own preferences, as `prefs show` and `prefs set` handle them. */
@Composable
fun PreferencesEditor(preferences: ClientPreferences?, busy: Boolean, error: String?, notice: String?,
                      incognito: Boolean, load: () -> Unit, apply: (PreferenceChange) -> Unit) {
    Body {
        SectionTitle("Client preferences")
        Note(if (incognito) "Incognito mode is on, so changes here last only until the client restarts."
            else "Kept by the Proxmark client, as `prefs set` keeps them.")
        if (error != null) Banner(error, Modifier.padding(top = Space.row), icon = dev.proxmark.pocket.R.drawable.ic_error)
        if (notice != null) Banner(notice, Modifier.padding(top = Space.row))
        if (busy) Progress("Talking to the client…", Modifier.padding(top = Space.row))
        if (preferences == null) {
            if (!busy) Action("Read preferences", Modifier.fillMaxWidth().padding(top = Space.row), quiet = true,
                onClick = load)
        }
    }
    if (preferences == null) return
    val enabled = !busy
    SwitchRow("Hints", "Suggestions printed after commands", preferences.hints) {
        if (enabled) apply(PreferenceChange.Hints(it))
    }
    SwitchRow("Coloured output", "Colours in the terminal", preferences.color) {
        if (enabled) apply(PreferenceChange.Color(it))
    }
    SwitchRow("Compact output", "Fewer blank lines and headings", preferences.dense) {
        if (enabled) apply(PreferenceChange.Output(it))
    }
    SwitchRow("Plot sliders", "Used by the desktop plot window", preferences.plotSliders) {
        if (enabled) apply(PreferenceChange.PlotSliders(it))
    }
    Body {
        Text("Emoji", style = typography.titleSmall)
        Spacer(Modifier.height(Space.gap))
        Choice(EmojiStyle.entries, preferences.emoji, {
            when (it) {
                EmojiStyle.ALIAS -> "Alias"
                EmojiStyle.EMOJI -> "Emoji"
                EmojiStyle.ALTTEXT -> "Text"
                EmojiStyle.NONE -> "None"
            }
        }, columns = 2, enabled = enabled) { apply(PreferenceChange.Emoji(it)) }
        Spacer(Modifier.height(Space.row))
        Text("Antenna tuning display", style = typography.titleSmall)
        Spacer(Modifier.height(Space.gap))
        Choice(BarMode.entries, preferences.barMode, {
            when (it) {
                BarMode.BAR -> "Bar"
                BarMode.MIXED -> "Both"
                BarMode.VALUE -> "Numbers"
            }
        }, Modifier.fillMaxWidth(), enabled = enabled) { apply(PreferenceChange.Bar(it)) }
        Spacer(Modifier.height(Space.row))
        Text("Client debug messages", style = typography.titleSmall)
        Spacer(Modifier.height(Space.gap))
        Choice(ClientDebugLevel.entries, preferences.clientDebug, {
            when (it) {
                ClientDebugLevel.OFF -> "Off"
                ClientDebugLevel.SIMPLE -> "Some"
                ClientDebugLevel.FULL -> "Everything"
            }
        }, Modifier.fillMaxWidth(), enabled = enabled) { apply(PreferenceChange.ClientDebug(it)) }

        NumberSetting("Delay before each command, ms", preferences.commandDelayMs.toLong(), enabled) {
            apply(PreferenceChange.CommandDelay(it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()))
        }
        NumberSetting("Reply timeout, ms (0 is automatic)", preferences.commandTimeoutMs, enabled) {
            apply(PreferenceChange.CommandTimeout(it))
        }
        NumberSetting("HF field off after, seconds (0 is never)", preferences.hfFieldTimeoutSec, enabled) {
            apply(PreferenceChange.HfFieldTimeout(it))
        }
        Folders(preferences, enabled, apply)
        Mqtt(preferences, enabled, apply)
    }
}

@Composable
private fun NumberSetting(label: String, saved: Long, enabled: Boolean, save: (Long) -> Unit) {
    var text by rememberSaveable(saved) { mutableStateOf(saved.toString()) }
    Spacer(Modifier.height(Space.row))
    CodeField(text, label, digits = true) { text = it.filter(Char::isDigit) }
    val number = text.toLongOrNull()
    if (number != null && number != saved) {
        Action("Save", Modifier.fillMaxWidth().padding(top = Space.gap), quiet = true, enabled = enabled) { save(number) }
    }
}

@Composable
private fun Folders(preferences: ClientPreferences, enabled: Boolean, apply: (PreferenceChange) -> Unit) {
    var default by rememberSaveable(preferences.savePath) { mutableStateOf(preferences.savePath) }
    var dump by rememberSaveable(preferences.dumpPath) { mutableStateOf(preferences.dumpPath) }
    var trace by rememberSaveable(preferences.tracePath) { mutableStateOf(preferences.tracePath) }
    var create by rememberSaveable { mutableStateOf(false) }
    SectionTitle("Folders")
    Note("Where the client saves files. Cards → Dumps and keys only shows the app's own folder.")
    Field(default, "Save folder") { default = it }
    Field(dump, "Dump folder") { dump = it }
    Field(trace, "Trace folder") { trace = it }
    fun changed(now: String, saved: String) = now.takeIf { it != saved && it.isNotBlank() }
    val change = PreferenceChange.SavePaths(changed(default, preferences.savePath),
        changed(dump, preferences.dumpPath), changed(trace, preferences.tracePath), create)
    if (change.default != null || change.dump != null || change.trace != null) {
        CheckRow("Make the folder if it is missing", create, { create = it })
        Action("Save folders", quiet = true, enabled = enabled) { apply(change) }
    }
}

@Composable
private fun Mqtt(preferences: ClientPreferences, enabled: Boolean, apply: (PreferenceChange) -> Unit) {
    var server by rememberSaveable(preferences.mqttServer) { mutableStateOf(preferences.mqttServer) }
    var port by rememberSaveable(preferences.mqttPort) { mutableStateOf(preferences.mqttPort) }
    var topic by rememberSaveable(preferences.mqttTopic) { mutableStateOf(preferences.mqttTopic) }
    SectionTitle("MQTT")
    Note("Where `data mqtt` sends and receives dumps. A blank box leaves the value as it is.")
    Field(server, "Server") { server = it }
    Field(port, "Port") { port = it.filter(Char::isDigit) }
    Field(topic, "Topic") { topic = it }
    fun changed(now: String, saved: String) = now.takeIf { it != saved && it.isNotBlank() }
    val change = PreferenceChange.Mqtt(changed(server, preferences.mqttServer), changed(port, preferences.mqttPort),
        changed(topic, preferences.mqttTopic))
    if (change.server != null || change.port != null || change.topic != null) {
        Action("Save MQTT", quiet = true, enabled = enabled) { apply(change) }
    }
}
