package dev.proxmark.pocket

import android.app.Application
import android.webkit.WebView
import dev.proxmark.pocket.tools.SampleTrace
import dev.proxmark.pocket.tools.SampleTraceKind
import dev.proxmark.pocket.tools.SampleTraceLibrary
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReviewFindingsUiTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun aTuneThatGotNoAnswerIsNotAResult() {
        assertFalse(ReportParser.hasAntennaReading("[=] Measuring antenna characteristics...\n[!] No response from Proxmark3. Aborting..."))
        assertTrue(ReportParser.hasAntennaReading("[!] LF antenna............ unusable"))
        assertTrue(ReportParser.hasAntennaReading("[+] 13.56 MHz............. 24.58 V"))
    }

    @Test fun aLiveTuneDoesNotChangeTheAntennaGrade() {
        val tuned = HardwareTelemetryParser.ingest(
            ProxmarkHardwareTelemetry(), "[+] 13.56 MHz............. 24.58 V", "hw tune"
        )
        val live = HardwareTelemetryParser.ingest(tuned, "[=] 2450 mV / 2 V / 24 Vmax\r", "hf tune")
        assertEquals(2450, live.hfMv)
        assertEquals(AntennaGrade.STRONG, live.hfGrade)
    }

    @Test fun theClientsDumpReportRunsItsScriptWithNoAccessToAnything() {
        // the skeleton of client/lualibs/htmlskel.lua
        val report = folder.newFile("dump.html").apply {
            writeText("<html><head><script>function handle(x){}</script></head><body></body><script>\nvar x = { data :\n['00'] };\n    handle(x);\n</script></html>")
        }
        val web = WebView(RuntimeEnvironment.getApplication())
        web.showWorkspaceFile(report)

        assertTrue(web.settings.javaScriptEnabled)
        assertFalse(web.settings.allowFileAccess)
        assertTrue(web.settings.blockNetworkLoads)
        val shown = shadowOf(web).lastLoadDataWithBaseURL
        assertEquals(null, shown.baseUrl)
        assertTrue(shown.data.startsWith("<meta http-equiv=\"Content-Security-Policy\""))
    }

    @Test fun anImportedPageStillRunsNoScript() {
        val page = folder.newFile("other.html").apply { writeText("<script>document.write(1)</script>") }
        val web = WebView(RuntimeEnvironment.getApplication())
        web.showWorkspaceFile(page)
        assertFalse(web.settings.javaScriptEnabled)
    }

    @Test fun aSampleCaptureIsDecodedAsItsProtocol() {
        fun command(path: String) = SampleTraceLibrary.openCommand(
            SampleTrace(path, File("/t/$path"), SampleTraceKind.PROTOCOL)
        ).substringAfter("; ", "")
        assertEquals("trace list -1 -t 14a", command("hf_14a_mfu.trace"))
        assertEquals("trace list -1 -t iclass", command("hf_iclass_sniff.trace"))
        assertEquals("trace list -1 -t mfp", command("hf_mfp_mad_sl3.trace"))
        assertEquals("trace list -1 -t 7816", command("smart_7816.trace"))
        assertEquals("trace list -1 -t hts", command("lf_HitagS256_dump.trace"))
    }
}
