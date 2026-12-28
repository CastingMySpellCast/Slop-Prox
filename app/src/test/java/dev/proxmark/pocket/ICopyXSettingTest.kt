package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.Pm3Runtime
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The app's own launcher: which client library the iCopy-X setting picks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ICopyXSettingTest {
    private val libraries = Files.createTempDirectory("pm3-libraries-").toFile()

    private fun runtime() = Pm3Runtime(RuntimeEnvironment.getApplication(), libraries)

    @Test
    fun theSettingIsKeptAndPicksTheClient() {
        val first = runtime()
        assertFalse(first.iCopyX)
        assertEquals("libpm3.so", first.client.name)

        first.iCopyX = true
        val later = runtime()
        assertTrue(later.iCopyX)
        assertEquals("libpm3icopyx.so", later.client.name)
        // scripts that call "pm3" get the same build
        assertEquals(later.client.path, later.environment()["PM3_CLIENT"])

        later.iCopyX = false
        assertEquals("libpm3.so", first.client.name)
        libraries.deleteRecursively()
    }
}
