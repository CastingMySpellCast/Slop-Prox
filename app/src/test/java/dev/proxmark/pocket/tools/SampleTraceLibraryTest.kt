package dev.proxmark.pocket.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.proxmark.pocket.nativebridge.Pm3Resources
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SampleTraceLibraryTest {
    private lateinit var context: Context
    private lateinit var tracesRoot: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tracesRoot = File(Pm3Resources.shareDir(context), "traces").apply { mkdirs() }
    }

    @Test fun listOnlyIncludesTraceAndPm3ExtensionsRecursively() {
        File(tracesRoot, "mifare").mkdirs()
        File(tracesRoot, "hf_14a_mfu.trace").writeText("trace-bytes")
        File(tracesRoot, "mifare/lf_EM4102-1.pm3").writeText("pm3-bytes")
        File(tracesRoot, "README.md").writeText("not a trace")
        File(tracesRoot, "iclass/dump.json").apply { parentFile?.mkdirs(); writeText("{}") }

        val traces = SampleTraceLibrary.list(context)
        val paths = traces.map { it.relativePath }.toSet()
        assertEquals(setOf("hf_14a_mfu.trace", "mifare/lf_EM4102-1.pm3"), paths)
    }

    @Test fun kindMatchesExtension() {
        File(tracesRoot, "a.trace").writeText("x")
        File(tracesRoot, "b.pm3").writeText("x")
        val traces = SampleTraceLibrary.list(context).associateBy { it.relativePath }
        assertEquals(SampleTraceKind.PROTOCOL, traces.getValue("a.trace").kind)
        assertEquals(SampleTraceKind.ANALOG, traces.getValue("b.pm3").kind)
    }

    @Test fun loadCommandUsesTraceLoadForProtocolCaptures() {
        val file = File(tracesRoot, "hf_14a_mfu.trace").apply { writeText("x") }
        val trace = SampleTrace("hf_14a_mfu.trace", file, SampleTraceKind.PROTOCOL)
        assertEquals("trace load -f ${file.absolutePath}", SampleTraceLibrary.loadCommand(trace))
    }

    @Test fun loadCommandUsesDataLoadForAnalogCaptures() {
        val file = File(tracesRoot, "lf_EM4102-1.pm3").apply { writeText("x") }
        val trace = SampleTrace("lf_EM4102-1.pm3", file, SampleTraceKind.ANALOG)
        assertEquals("data load -f ${file.absolutePath}", SampleTraceLibrary.loadCommand(trace))
    }

    @Test fun loadCommandQuotesAPathThatHasWhitespace() {
        val dir = File(tracesRoot, "with space").apply { mkdirs() }
        val file = File(dir, "x.trace").apply { writeText("x") }
        val trace = SampleTrace("with space/x.trace", file, SampleTraceKind.PROTOCOL)
        assertEquals("trace load -f \"${file.absolutePath}\"", SampleTraceLibrary.loadCommand(trace))
    }

    @Test fun listIsEmptyWhenTracesFolderIsMissing() {
        tracesRoot.deleteRecursively()
        assertTrue(SampleTraceLibrary.list(context).isEmpty())
    }
}
