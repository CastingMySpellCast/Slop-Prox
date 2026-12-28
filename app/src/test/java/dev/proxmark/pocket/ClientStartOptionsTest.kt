package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.settings.ClientDebugLevel
import dev.proxmark.pocket.settings.ClientMessages
import dev.proxmark.pocket.settings.ClientPreferences
import dev.proxmark.pocket.settings.ClientStartOptions
import dev.proxmark.pocket.settings.ClientStartOptionsStore
import dev.proxmark.pocket.settings.PreferenceChange
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClientStartOptionsTest {
    private val root: File = Files.createTempDirectory("pm3-options-").toFile()
    private val launcher by lazy { HostPm3Launcher(root) }
    private var engine: ProcessPm3Engine? = null

    @After
    fun tearDown() {
        engine?.kill()
        root.deleteRecursively()
    }

    private fun start(options: ClientStartOptions): ProcessPm3Engine {
        engine?.kill()
        launcher.startOptions = options
        return ProcessPm3Engine(launcher).also { engine = it }
    }

    private fun userFiles(): List<String> =
        launcher.userDir.walkTopDown().filter { it.isFile }.map { it.name }.toList()

    @Test
    fun onlyChosenOptionsBecomeArguments() {
        assertEquals(emptyList<String>(), ClientStartOptions().arguments(onlineCpus = 8))
        assertEquals(emptyMap<String, String>(), ClientStartOptions().environment())
        val options = ClientStartOptions(
            incognito = true, cpuThreads = 2, debugLevel = ClientDebugLevel.OFF, assumePm5 = true
        )
        assertEquals(listOf("--incognito", "--ncpu", "2", "-d", "0"), options.arguments(onlineCpus = 8))
        assertEquals(mapOf("PM3_ASSUME_PM5" to "1"), options.environment())
        // the client exits when asked for more threads than cores
        assertEquals(emptyList<String>(), ClientStartOptions(cpuThreads = 8).arguments(onlineCpus = 8))
        assertEquals(emptyList<String>(), ClientStartOptions(cpuThreads = 64).arguments(onlineCpus = 8))
    }

    @Test
    fun coresAreCountedFromTheKernelList() {
        val list = File(root, "online").apply { writeText("0-3,6\n") }
        assertEquals(5, ClientStartOptions.onlineCpus(list))
        assertTrue(ClientStartOptions.onlineCpus(File(root, "missing")) > 0)
    }

    @Test
    fun optionsAreKept() {
        val store = ClientStartOptionsStore(RuntimeEnvironment.getApplication())
        assertEquals(ClientStartOptions(), store.load())
        val options = ClientStartOptions(
            incognito = true, cpuThreads = 3, debugLevel = ClientDebugLevel.FULL, assumePm5 = true
        )
        store.save(options)
        assertEquals(options, ClientStartOptionsStore(RuntimeEnvironment.getApplication()).load())
        store.save(options.copy(debugLevel = null))
        assertEquals(null, store.load().debugLevel)
    }

    @Test
    fun anIncognitoClientWritesNoFiles() {
        val incognito = start(ClientStartOptions(incognito = true))
        incognito.execute(PreferenceChange.Hints(false).command())
        val shown = ClientPreferences.parse(incognito.execute("prefs show --json").output)
        assertEquals(false, shown?.hints)
        incognito.kill()
        assertEquals(emptyList<String>(), userFiles())

        val usual = start(ClientStartOptions())
        usual.execute(PreferenceChange.Hints(false).command())
        assertTrue(userFiles().toString(), "preferences.json" in userFiles())
        assertTrue(userFiles().toString(), userFiles().any { it.startsWith("log_") })
    }

    @Test
    fun threadsAndDebugLevelReachTheClient() {
        val limited = start(ClientStartOptions(cpuThreads = 1, debugLevel = ClientDebugLevel.FULL))
        val result = limited.execute("prefs set hints --off")
        assertEquals(result.output, 0, result.status)
        assertTrue(result.output, "[#]" in ClientMessages.plain(result.output))

        val quiet = start(ClientStartOptions())
        assertFalse("[#]" in ClientMessages.plain(quiet.execute("prefs set hints --on").output))
    }
}
