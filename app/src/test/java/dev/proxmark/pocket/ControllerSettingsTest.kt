package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.settings.ClientDebugLevel
import dev.proxmark.pocket.settings.ClientStartOptions
import dev.proxmark.pocket.settings.ClientStartOptionsStore
import dev.proxmark.pocket.settings.PreferenceChange
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The settings the controller offers screens, against the real client. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ControllerSettingsTest {
    private lateinit var root: File
    private lateinit var launcher: HostPm3Launcher
    private lateinit var engine: ProcessPm3Engine
    private lateinit var controller: SessionController

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pm3-controller-").toFile()
        launcher = HostPm3Launcher(root)
        engine = ProcessPm3Engine(launcher)
        val context = RuntimeEnvironment.getApplication()
        val session = Pm3SessionManager(
            context = context,
            nativeEngine = engine,
            resourceExtractor = { launcher.homeDir.apply { mkdirs() } }
        )
        controller = SessionController(context, session)
        awaitOnMain("the client to start") { controller.resourcesReady }
    }

    @After
    fun tearDown() {
        controller.shutdown()
        engine.kill()
        root.deleteRecursively()
    }

    private fun settled() = awaitOnMain("the preference request") { !controller.preferencesBusy }

    @Test
    fun preferencesAreReadChangedAndReadBack() {
        assertNull(controller.clientPreferences)
        controller.loadClientPreferences()
        assertTrue(controller.preferencesBusy)
        settled()
        assertNull(controller.preferencesError)
        assertEquals(true, controller.clientPreferences?.hints)

        controller.applyPreference(PreferenceChange.Hints(false))
        // a second change queues behind the first
        controller.applyPreference(PreferenceChange.CommandTimeout(9000))
        settled()
        assertNull(controller.preferencesError)
        assertEquals(false, controller.clientPreferences?.hints)
        assertEquals(9000L, controller.clientPreferences?.commandTimeoutMs)
        assertNotNull(controller.preferencesNotice)
        // settings stay out of the terminal
        assertFalse(controller.output, "prefs" in controller.output)
    }

    @Test
    fun aRefusedChangeIsShownAndTheValueKept() {
        controller.applyPreference(PreferenceChange.SavePaths(dump = File(root, "no/such").path))
        settled()
        val error = controller.preferencesError
        assertTrue(error.orEmpty(), error.orEmpty().contains("path does not exist"))
        assertEquals(launcher.userDir.path, controller.clientPreferences?.dumpPath)
    }

    @Test
    fun aValueTheClientWouldMisreadIsRefusedBeforeItRuns() {
        assertNull(controller.applyPreference(PreferenceChange.Mqtt(server = "host;reboot")))
        assertTrue(controller.preferencesError.orEmpty().contains("semicolons"))
        assertNull(controller.applyPreference(PreferenceChange.Mqtt(topic = "much too long")))
        assertNull(controller.applyPreference(PreferenceChange.SavePaths(dump = "/tmp/a\"b")))
        assertNull(controller.applyPreference(PreferenceChange.CommandDelay(70_000)))
        assertFalse(controller.preferencesBusy)
    }

    @Test
    fun newStartOptionsRestartTheClientAndApply() {
        controller.loadClientPreferences()
        settled()
        val options = ClientStartOptions(incognito = true, debugLevel = ClientDebugLevel.FULL)
        launcher.startOptions = options
        assertNull(controller.applyStartOptions(options))
        assertEquals(options, controller.startOptions)
        // what the last client reported no longer holds
        assertNull(controller.clientPreferences)
        controller.loadClientPreferences()
        settled()
        assertNull(controller.preferencesError)
        val logs = { File(launcher.userDir, "logs").list().orEmpty().size }
        val before = logs()
        controller.applyPreference(PreferenceChange.Hints(false))
        settled()
        assertEquals(false, controller.clientPreferences?.hints)
        assertEquals(before, logs())
        assertEquals(options, ClientStartOptionsStore(RuntimeEnvironment.getApplication()).load())
    }

    @Test
    fun theDemoHasNoClientPreferences() {
        controller.startDemo()
        assertNull(controller.loadClientPreferences())
        assertTrue(controller.preferencesError.orEmpty().contains("demo"))
    }
}
