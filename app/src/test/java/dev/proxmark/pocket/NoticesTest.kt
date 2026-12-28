// SPDX-License-Identifier: GPL-3.0-or-later
package dev.proxmark.pocket

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Fails when something the app ships has no license notice.  After changing a pin, the submodule
 * or a dependency, run python3 notices/collect.py.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NoticesTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val root = File(System.getProperty("pm3.repository") ?: "..")
    private val index = JSONObject(File(root, "notices/components.json").readText())
    private val components = index.getJSONArray("components").let { a -> List(a.length()) { a.getJSONObject(it) } }

    private fun JSONArray.strings() = List(length()) { getString(it) }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).directory(root).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(output, process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0)
        return output
    }

    /** build.py's own tables, read by importing it. */
    private val build by lazy {
        JSONObject(run("python3", "-B", "-c", """
            import json, sys
            sys.path.insert(0, 'native')
            import build
            print(json.dumps({'pins': {k: v[1] for k, v in {**build.PINS, **build.WHEELS}.items()},
                              'ndk': build.NDK_VERSION,
                              'tools': sorted({s for v in build._tools().values() for s in v[0]})}))
        """.trimIndent()))
    }

    @Test
    fun everyDownloadOfBuildPyHasANoticeForThatVersion() {
        val noticed = mutableMapOf<String, String>()
        components.mapNotNull { it.optJSONObject("pins") }.forEach { pins ->
            pins.keys().forEach { noticed[it] = pins.getJSONObject(it).getString("sha256") }
        }
        val pins = build.getJSONObject("pins")
        pins.keys().forEach {
            assertEquals("notices for build.py's '$it' (run notices/collect.py)", pins.getString(it), noticed[it])
        }
    }

    @Test
    fun toolchainAndToolSourcesAreCovered() {
        assertEquals(build.getString("ndk"), components.single { it.has("ndk") }.getString("ndk"))
        // tools are built from the Iceman tree only; anything else needs its own component
        build.getJSONArray("tools").strings().forEach {
            assertTrue("notice for tool source $it", it.startsWith("tools/") || it.startsWith("common/"))
        }
    }

    @Test
    fun everyVendoredUpstreamLibraryHasANotice() {
        val upstream = File(root, "third_party/proxmark3")
        val libraries = File(upstream, "client/deps").listFiles { f -> f.isDirectory }.orEmpty()
        assertTrue("run git submodule update --init", libraries.isNotEmpty())
        val covered = components.mapNotNull { it.optJSONArray("paths") }.flatMap { it.strings() }.toSet()
        libraries.forEach { assertTrue("notice for client/deps/${it.name}", "client/deps/${it.name}" in covered) }
        assertEquals("notices are from another upstream commit",
            run("git", "-C", upstream.path, "rev-parse", "HEAD").trim(), index.getString("upstream"))
    }

    @Test
    fun everyGradleDependencyHasANotice() {
        val declared = Regex("""^\s*implementation\s+'([^':]+:[^':]+)""", RegexOption.MULTILINE)
            .findAll(File(root, "app/build.gradle").readText()).map { it.groupValues[1] }.toList()
        val noticed = components.mapNotNull { it.optJSONArray("maven") }.flatMap { it.strings() }.toSet()
        assertTrue(declared.isNotEmpty())
        declared.forEach { assertTrue("notice for $it", it in noticed) }
    }

    @Test
    fun versionsMatchWhatIsBuilt() {
        components.filter { it.has("pins") }.forEach { component ->
            val pins = component.getJSONObject("pins")
            pins.keys().forEach {
                val pin = pins.getJSONObject(it)
                assertTrue(
                    "${component.getString("id")} ${component.getString("version")} against ${pin.getString("file")}",
                    component.getString("version") in pin.getString("file") + " " + pin.getString("url")
                )
            }
        }
        val listed = components.filter { it.has("maven") }.flatMap { component ->
            val texts = component.getJSONArray("texts")
            File(root, "notices/" + texts.getJSONObject(0).getString("file")).readLines()
        }.toSet()
        val declared = Regex("""(?:implementation\s+|platform\()'([^':]+:[^':]+:[^':]+)'""")
            .findAll(File(root, "app/build.gradle").readText()).map { it.groupValues[1] }.toList()
        assertTrue(declared.any { "compose-bom" in it })
        declared.forEach { assertTrue("notice for this version: $it (run notices/collect.py)", it in listed) }
    }

    @Test
    fun scriptsStatedNonCommercialAreNamed() {
        val upstream = File(root, "third_party/proxmark3")
        val folders = listOf("client/pyscripts", "client/luascripts", "client/lualibs", "client/cmdscripts")
        val scripts = folders.flatMap { File(upstream, it).walk().toList() } +
            listOf("tools", "tools/mfc").flatMap { folder ->
                File(upstream, folder).listFiles { f -> f.extension == "py" || f.extension == "sh" }.orEmpty().toList()
            }
        val stated = scripts.filter { it.isFile && it.readText().contains("for non-commercial use only", true) }
            .map { it.relativeTo(upstream).invariantSeparatorsPath }.sorted()
        val named = components.single { it.getString("id") == "noncommercial-scripts" }.getJSONArray("paths")
        assertEquals(stated, named.strings().sorted())
    }

    @Test
    fun vendoredSourcesMatchTheirRecordAndNotice() {
        val directory = File(root, "app/src/main/java/com/hoho/android/usbserial")
        val record = File(directory, "VENDORED.txt").readText()
        val listed = Regex("""^([0-9a-f]{64}) {2}(\S+)\r?$""", RegexOption.MULTILINE).findAll(record)
            .associate { it.groupValues[2] to it.groupValues[1] }
        // the record itself and the one file written for this app are not upstream's
        val present = directory.walk().filter { it.isFile && it.name !in setOf("VENDORED.txt", "BuildConfig.java") }
            .map { it.relativeTo(directory).invariantSeparatorsPath }.toSet()
        assertEquals(present, listed.keys)
        listed.forEach { (name, sha256) ->
            // a checkout may have changed the line endings
            val text = File(directory, name).readText().replace("\r\n", "\n")
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            assertEquals("$name was modified", sha256, digest.joinToString("") { "%02x".format(it) })
        }
        val entry = components.single { it.getString("id") == "usb-serial-for-android" }
        assertTrue(record.contains("Tag:             ${entry.getString("version")} "))
        assertTrue(record.contains(entry.getJSONObject("archive").getString("sha256")))
    }

    @Test
    fun aboutScreenOpensFromItsEntryAndShowsSourceAndLicense() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        shadowOf(context.packageManager)
            .addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        Robolectric.buildActivity(ComponentActivity::class.java).setup().get().setContent { AboutEntry() }
        compose.onNodeWithText("About and licenses").performClick()
        compose.onNodeWithText("Source code of this build").assertExists()
        compose.onNodeWithText("Read the license").performClick()
        compose.onNodeWithText("GNU GENERAL PUBLIC LICENSE", substring = true).assertExists()
    }

    @Test
    fun theApkCarriesEveryTextAndTheSourceInformation() {
        val assets = ApplicationProvider.getApplicationContext<android.content.Context>().assets
        val notices = loadNotices(assets)
        assertEquals(components.size, notices.components.size)
        notices.components.flatMap { it.texts }.forEach { (title, file) ->
            assertTrue(title, assets.open("notices/$file").use { it.read() } >= 0)
        }
        assertEquals(40, notices.upstreamCommit.length)
        assertEquals(40, notices.appCommit.length)
        assertEquals(File(root, "native/patches").list().orEmpty().filter { it.endsWith(".patch") }.sorted(),
            notices.patches)
        assets.open("notices/source/build.py").close()
    }
}
