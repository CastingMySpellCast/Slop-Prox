package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.settings.BarMode
import dev.proxmark.pocket.settings.ClientDebugLevel
import dev.proxmark.pocket.settings.ClientMessages
import dev.proxmark.pocket.settings.ClientPreferences
import dev.proxmark.pocket.settings.EmojiStyle
import dev.proxmark.pocket.settings.PreferenceChange
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Every `prefs set` the app builds, run by the real client and read back from it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClientSettingsHostTest {
    private lateinit var root: File
    private lateinit var launcher: HostPm3Launcher
    private lateinit var engine: ProcessPm3Engine

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pm3-settings-").toFile()
        launcher = HostPm3Launcher(root)
        engine = ProcessPm3Engine(launcher)
    }

    @After
    fun tearDown() {
        engine.kill()
        root.deleteRecursively()
    }

    private fun shown(): ClientPreferences {
        val result = engine.execute("prefs show --json")
        assertEquals(result.output, 0, result.status)
        val preferences = ClientPreferences.parse(result.output)
        assertNotNull(result.output, preferences)
        return preferences!!
    }

    private fun apply(change: PreferenceChange): ClientPreferences {
        val result = engine.execute(change.command())
        assertEquals("`${change.command()}`:\n${result.output}", 0, result.status)
        assertEquals(result.output, emptyList<String>(), ClientMessages.of(result.output).errors)
        return shown()
    }

    @Test
    fun aFreshClientReportsItsDefaults() {
        val preferences = shown()
        // the app's terminal asks for tags instead of emoji
        assertEquals(EmojiStyle.ALTTEXT, preferences.emoji)
        assertTrue(preferences.hints)
        assertTrue(preferences.color)
        assertEquals(BarMode.VALUE, preferences.barMode)
        assertEquals(ClientDebugLevel.OFF, preferences.clientDebug)
        assertEquals(launcher.userDir.path, preferences.savePath)
        assertEquals(launcher.userDir.path, preferences.dumpPath)
        assertEquals("", preferences.mqttTopic)
    }

    @Test
    fun everyChoiceIsTakenAndReadBack() {
        for (style in EmojiStyle.entries) assertEquals(style, apply(PreferenceChange.Emoji(style)).emoji)
        for (mode in BarMode.entries) assertEquals(mode, apply(PreferenceChange.Bar(mode)).barMode)
        for (level in ClientDebugLevel.entries) {
            assertEquals(level, apply(PreferenceChange.ClientDebug(level)).clientDebug)
        }
        for (on in listOf(false, true)) {
            assertEquals(on, apply(PreferenceChange.Hints(on)).hints)
            assertEquals(on, apply(PreferenceChange.Color(on)).color)
            assertEquals(on, apply(PreferenceChange.Output(on)).dense)
            assertEquals(on, apply(PreferenceChange.PlotSliders(on)).plotSliders)
        }
        // the client waits this long before each word of a command, so only a short one is read back
        assertEquals(20, apply(PreferenceChange.CommandDelay(20)).commandDelayMs)
        assertEquals(0, apply(PreferenceChange.CommandDelay(0)).commandDelayMs)
        assertEquals(1500L, apply(PreferenceChange.CommandTimeout(1500)).commandTimeoutMs)
        assertEquals(30L, apply(PreferenceChange.HfFieldTimeout(30)).hfFieldTimeoutSec)
        assertEquals(0L, apply(PreferenceChange.HfFieldTimeout(0)).hfFieldTimeoutSec)

        // the longest delay is taken too; reading it back through the client would take minutes
        val longest = engine.execute(PreferenceChange.CommandDelay(PreferenceChange.MAX_DELAY_MS).command())
        assertEquals(longest.output, 0, longest.status)
        assertEquals(longest.output, emptyList<String>(), ClientMessages.of(longest.output).errors)
        val saved = root.walk().single { it.name == "preferences.json" }.readText()
        assertTrue(saved, Regex("""delay"\s*:\s*${PreferenceChange.MAX_DELAY_MS}\b""").containsMatchIn(saved))
    }

    @Test
    fun foldersAndMqttValuesWithSpacesArriveWhole() {
        val dumps = File(launcher.userDir, "my dumps").apply { mkdirs() }
        val traces = File(launcher.userDir, "traces")
        var preferences = apply(PreferenceChange.SavePaths(default = launcher.userDir.path + "/", dump = dumps.path))
        assertEquals(launcher.userDir.path, preferences.savePath)
        assertEquals(dumps.path, preferences.dumpPath)
        preferences = apply(PreferenceChange.SavePaths(trace = traces.path, create = true))
        assertEquals(traces.path, preferences.tracePath)
        assertTrue(traces.isDirectory)

        preferences = apply(PreferenceChange.Mqtt(server = "mqtt.example.org", port = "8883", topic = "a b/#"))
        assertEquals("mqtt.example.org", preferences.mqttServer)
        assertEquals("8883", preferences.mqttPort)
        assertEquals("a b/#", preferences.mqttTopic)
        // one value at a time keeps the others
        preferences = apply(PreferenceChange.Mqtt(topic = "proxdump"))
        assertEquals("proxdump", preferences.mqttTopic)
        assertEquals("8883", preferences.mqttPort)
    }

    @Test
    fun theLongestMqttValuesTheAppAcceptsFitTheClient() {
        val server = "a".repeat(PreferenceChange.MQTT_SERVER_BYTES)
        val topic = "t".repeat(PreferenceChange.MQTT_TOPIC_BYTES)
        val preferences = apply(PreferenceChange.Mqtt(server = server, port = "65535", topic = topic))
        assertEquals(server, preferences.mqttServer)
        assertEquals(topic, preferences.mqttTopic)
    }

    @Test
    fun aRefusedFolderSaysWhy() {
        val missing = File(launcher.userDir, "not/there")
        val result = engine.execute(PreferenceChange.SavePaths(dump = missing.path).command())
        // `prefs` discards what its subcommands return, only the output tells
        assertEquals(0, result.status)
        val messages = ClientMessages.of(result.output)
        assertTrue(messages.toString(), messages.errors.any { "path does not exist" in it })
        assertEquals(launcher.userDir.path, shown().dumpPath)
    }

    @Test
    fun aRiskyTimeoutIsKeptWithAWarning() {
        val result = engine.execute(PreferenceChange.CommandTimeout(9000).command())
        assertEquals(0, result.status)
        val messages = ClientMessages.of(result.output)
        assertTrue(messages.toString(), messages.warnings.any { "5000 ms" in it })
        assertTrue(messages.errors.isEmpty())
        assertEquals(9000L, shown().commandTimeoutMs)
    }
}
