package dev.proxmark.pocket

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionLifecycleFixesTest {
    private val controller = SessionController(ApplicationProvider.getApplicationContext<Context>())

    @Test
    fun whatFollowsAClearIsSlicedFromItsStart() {
        controller.appendOutput("an earlier session\n")
        controller.clearOutput()
        val start = controller.outputTotalChars
        controller.appendOutput("Found key: A0A1A2A3A4A5\n")
        assertEquals("Found key: A0A1A2A3A4A5\n", controller.outputSliceFrom(start))
    }

    @Test
    fun whatFollowsTheDemoIsSlicedFromItsStart() {
        controller.startDemo()
        controller.appendOutput("demo output\n")
        controller.disconnect()
        val start = controller.outputTotalChars
        controller.appendOutput("Found key: A0A1A2A3A4A5\n")
        assertEquals("Found key: A0A1A2A3A4A5\n", controller.outputSliceFrom(start).takeLast(24))
        assertEquals(true, "Found key" in controller.outputSliceFrom(start))
    }
}
