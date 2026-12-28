// SPDX-License-Identifier: GPL-3.0-or-later
package dev.proxmark.pocket

import android.content.res.AssetManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.json.JSONArray
import org.json.JSONObject

/** The licenses and source information build.gradle puts under assets/notices. */
internal data class Component(
    val id: String,
    val name: String,
    val version: String,
    val license: String,
    val part: String,
    val source: String,
    val note: String,
    val texts: List<Pair<String, String>>
)

internal class Notices(
    val components: List<Component>,
    val appUrl: String,
    val appCommit: String,
    val appModified: Boolean,
    val upstreamUrl: String,
    val upstreamCommit: String,
    val patches: List<String>
)

private fun AssetManager.text(path: String) = open("notices/$path").bufferedReader().use { it.readText() }

private fun <T> JSONArray.objects(transform: (JSONObject) -> T) = List(length()) { transform(getJSONObject(it)) }

internal fun loadNotices(assets: AssetManager): Notices {
    val index = JSONObject(assets.text("components.json"))
    val build = JSONObject(assets.text("build.json"))
    val components = index.getJSONArray("components").objects { c ->
        Component(
            c.getString("id"), c.getString("name"), c.getString("version"), c.getString("license"),
            c.getString("part"), c.optString("source"), c.optString("note"),
            c.getJSONArray("texts").objects { it.getString("title") to it.getString("file") }
        )
    }
    val patches = assets.list("notices/source/patches").orEmpty().sorted()
    return Notices(
        components, index.getString("appUrl"), build.getString("appCommit"), build.getBoolean("appModified"),
        index.getString("upstreamUrl"), build.getString("upstreamCommit"), patches
    )
}

/** The version and the source commit, e.g. "1.5.0 (a200bcf)"; "+" marks uncommitted changes. */
internal val versionLabel = "${BuildConfig.VERSION_NAME} (${BuildConfig.SOURCE_COMMIT})"

/** The one line other screens need: a row that opens the about screen over them. */
@Composable
fun AboutEntry() {
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text("About and licenses") }
    if (open) {
        Dialog(
            onDismissRequest = { open = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
        ) {
            AboutScreen { open = false }
        }
    }
}

@Composable
internal fun AboutScreen(close: () -> Unit) {
    val assets = LocalContext.current.assets
    val notices = remember { runCatching { loadNotices(assets) }.getOrNull() }
    var title by rememberSaveable { mutableStateOf<String?>(null) }
    var path by rememberSaveable { mutableStateOf("") }
    val list = rememberLazyListState()
    val back: () -> Unit = { if (title == null) close() else title = null }
    fun show(name: String, file: String) {
        path = file
        title = name
    }
    BackHandler(onBack = back)
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = back) { Symbol(R.drawable.ic_arrow_back, "Back") }
                Text(title ?: "About and licenses", style = typography.titleLarge, fontWeight = FontWeight.SemiBold)
            }
            when {
                notices == null -> Text("The license files are missing from this build.", Modifier.padding(20.dp))
                title != null -> TextPage(remember(path) { assets.text(path) })
                else -> LazyColumn(state = list, contentPadding = PaddingValues(bottom = 32.dp)) {
                    item { About(notices, ::show) }
                    items(notices.components, key = { it.id }) { ComponentRow(it, ::show) }
                }
            }
        }
    }
}

@Composable
private fun About(notices: Notices, show: (String, String) -> Unit) {
    Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Proxmark Pocket $versionLabel", style = typography.headlineSmall)
        Text("Copyright © the Proxmark Pocket contributors. This program is free software: you can " +
            "redistribute it and/or modify it under the terms of the GNU General Public License, version 3 " +
            "or (at your option) any later version. It comes with no warranty.")
        val app = notices.components.first { it.id == "app" }
        TextButton(onClick = { show("GPL version 3", app.texts.first().second) }) { Text("Read the license") }

        Text("Source code of this build", style = typography.titleMedium)
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("App, with native/build.py and native/patches:\n" +
                    "${notices.appUrl}/tree/${notices.appCommit}")
                Text("Iceman Proxmark3:\n${notices.upstreamUrl}/tree/${notices.upstreamCommit}")
                if (notices.appModified) {
                    Text("This build was made with uncommitted changes, so the commit above is not its whole " +
                        "source. Ask whoever gave you the app for it.", color = colorScheme.error)
                }
                Text("To rebuild: clone the app at that commit, run git submodule update --init, then " +
                    "python3 native/build.py and ./gradlew assembleRelease. build.py downloads each library " +
                    "below at the version and checksum it pins; python3 notices/collect.py --source-bundle " +
                    "FILE packs all of those sources together. You may sign your build with your own key and " +
                    "install it.", style = typography.bodySmall)
            }
        }
        TextButton(onClick = { show("build.py", "source/build.py") }) { Text("build.py of this build") }
        notices.patches.forEach { patch ->
            Text(patch, Modifier.fillMaxWidth().clickable { show(patch, "source/patches/$patch") }
                .padding(vertical = 4.dp), style = typography.bodySmall, color = colorScheme.primary)
        }
        Text("Included software", Modifier.padding(top = 8.dp), style = typography.titleMedium)
    }
}

@Composable
private fun ComponentRow(component: Component, show: (String, String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
        Text(component.name, style = typography.titleSmall)
        Text("${component.version} · ${component.license} · ${component.part}",
            style = typography.bodySmall, color = colorScheme.onSurfaceVariant)
        if (component.note.isNotEmpty()) Text(component.note, style = typography.bodySmall)
        if (component.source.isNotEmpty()) {
            SelectionContainer { Text(component.source, style = typography.bodySmall) }
        }
        component.texts.forEach { (name, file) ->
            Text(name, Modifier.fillMaxWidth().clickable { show(component.name, file) }.padding(vertical = 6.dp),
                style = typography.labelLarge, color = colorScheme.primary)
        }
    }
}

/** Long texts, such as the Python licenses, are laid out a paragraph at a time. */
@Composable
private fun TextPage(text: String) {
    val blocks = remember(text) { text.split("\n\n") }
    SelectionContainer {
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp)) {
            items(blocks.size) {
                Text(blocks[it] + "\n", style = typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
        }
    }
}
