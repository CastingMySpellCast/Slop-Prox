package dev.proxmark.pocket

import android.os.Bundle
import android.os.Parcel
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.lifecycle.ViewModelProvider
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController

/**
 * The app as Android leaves it after killing the process behind it: only the saved state comes
 * back, to a new view model and a new [SessionController]. A rotation keeps both.
 */
class ProcessDeathRig(private val ui: ComposeTestRule) {
    private var activity: ActivityController<MainActivity> = Robolectric.buildActivity(MainActivity::class.java).setup()
    val model get() = ViewModelProvider(activity.get())[PocketModel::class.java]

    fun idle() = ui.waitForIdle()

    fun killAndRestore() {
        ui.waitForIdle()
        val saved = Bundle()
        ui.runOnUiThread { activity.pause().stop().saveInstanceState(saved) }
        // what Android keeps is the parcel, not the objects
        val parcel = Parcel.obtain()
        parcel.writeBundle(saved)
        val bytes = parcel.marshall()
        parcel.recycle()
        ui.runOnUiThread { activity.destroy() }
        ui.waitForIdle()
        newProcess()
        val back = Parcel.obtain()
        back.unmarshall(bytes, 0, bytes.size)
        back.setDataPosition(0)
        val restored = back.readBundle(MainActivity::class.java.classLoader)!!
        back.recycle()
        ui.runOnUiThread { activity = Robolectric.buildActivity(MainActivity::class.java).setup(restored) }
        ui.waitForIdle()
    }

    private fun newProcess() {
        FreshViewModels.forget()
        val app = RuntimeEnvironment.getApplication() as PocketApplication
        val field = PocketApplication::class.java.getDeclaredField("sessionController\$delegate")
        field.isAccessible = true
        field.set(app, lazy { SessionController(app.applicationContext) })
    }
}
