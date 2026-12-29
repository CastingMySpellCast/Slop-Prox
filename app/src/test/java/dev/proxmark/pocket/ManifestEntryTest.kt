package dev.proxmark.pocket

import android.content.Intent
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Bundle
import org.junit.Rule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What reaches [MainActivity] from outside: other apps' intents, and its own saved state. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ManifestEntryTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    private val MainActivity.model get() = androidx.lifecycle.ViewModelProvider(this)[PocketModel::class.java]

    @Test fun anAttachIntentWithSomethingElseAsTheDeviceIsIgnored() {
        val intent = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            .putExtra(UsbManager.EXTRA_DEVICE, Uri.parse("content://elsewhere/device"))
        val started = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        started.newIntent(intent)

        assertFalse(started.get().isFinishing)
    }

    @Test fun thePageComesBackAfterAndroidEndedTheProcess() {
        val first = Robolectric.buildActivity(MainActivity::class.java).setup()
        first.get().model.navigate(Page.TOOLS)
        first.get().model.navigate(Page.PASSPORT)
        val pages = first.get().model.openPages
        val state = Bundle()
        first.saveInstanceState(state).pause().stop().destroy()

        // a new activity with a new model, as after the process was ended behind the camera
        val second = Robolectric.buildActivity(MainActivity::class.java).setup(state).get()

        assertEquals(Page.PASSPORT, second.model.page)
        assertEquals(pages, second.model.openPages)
    }

    @Test fun aLongTranscriptIsCutToWhatAndroidCanPassOn() {
        val text = "first line\n" + "0123456789abcdef\n".repeat(40_000) + "last line"

        val cut = forTransfer(text)

        assertTrue(cut.length < 101_000)
        assertTrue(cut.startsWith("[Earlier output left out."))
        assertTrue(cut.endsWith("0123456789abcdef\nlast line"))
        assertEquals("short", forTransfer("short"))
    }
}
