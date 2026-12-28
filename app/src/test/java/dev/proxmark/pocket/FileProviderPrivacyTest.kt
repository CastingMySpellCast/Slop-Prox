package dev.proxmark.pocket

import android.app.Application
import androidx.core.content.FileProvider
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FileProviderPrivacyTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val authority get() = "${context.packageName}.fileprovider"

    // Each Robolectric test gets a new filesDir. Reattaching clears AndroidX's
    // per-authority cache so this test neither inherits nor leaves stale roots.
    @Before @After fun refreshProviderRoots() {
        val info = requireNotNull(context.packageManager.resolveContentProvider(authority, 0))
        FileProvider().attachInfo(context, info)
    }

    @Test fun onlyWorkspaceNotesGetShareUris() {
        fun noteUri(directory: File) =
            FileProvider.getUriForFile(context, authority, File(directory, "note.txt"))

        val home = File(context.filesDir, "pm3-home")
        val uri = noteUri(File(home, ".proxmark3"))
        assertEquals("content", uri.scheme)
        assertEquals(authority, uri.authority)
        assertEquals(listOf("pm3_workspace", "note.txt"), uri.pathSegments)

        for (directory in listOf(context.cacheDir, context.filesDir, home)) {
            assertThrows(IllegalArgumentException::class.java) { noteUri(directory) }
        }
    }
}
