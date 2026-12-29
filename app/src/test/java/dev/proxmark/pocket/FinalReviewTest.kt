package dev.proxmark.pocket

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.proxmark.pocket.nativebridge.Pm3Resources
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FinalReviewTest {
    @Test fun renamingTheCardsFilesKeepsTheCardPointingAtThem() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val model = PocketModel(context)
        // the app makes this folder in the background, which may not have run yet
        val folder = Pm3Resources.pm3Dir(context).apply { mkdirs() }
        val dump = File(folder, "hf-mf-AA-dump.bin").apply { writeBytes(ByteArray(1024)) }
        model.controller.workflow = model.controller.workflow.copy(lastDumpFile = dump.name, ev1Dump = dump.path)
        var done: File? = null
        model.renameWorkspaceEntry(model.dictionaryEntry(dump), "door") { done = it }
        val until = System.currentTimeMillis() + 5_000
        while (done == null && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals("door.bin", model.workflow.lastDumpFile)
        assertEquals(done!!.path, model.workflow.ev1Dump)
    }
}
