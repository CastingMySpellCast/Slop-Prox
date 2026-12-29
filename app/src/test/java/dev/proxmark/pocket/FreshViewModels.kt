package dev.proxmark.pocket

import androidx.lifecycle.ViewModelProvider
import org.junit.rules.ExternalResource

/**
 * Gives each test its own [SessionController], for tests that launch [MainActivity].
 *
 * AndroidX keeps the first Application it makes a view model for in a static, while Robolectric
 * makes a new Application for every test, so without this every later test shares the first
 * one's controller. Work of that controller that is waiting for the main thread when a test ends
 * is thrown away with the thread's queue, and the next disconnect, with every connection and
 * command behind it, then waits for it forever. A phone does neither.
 */
class FreshViewModels : ExternalResource() {
    override fun before() = forget()

    companion object {
        fun forget() {
            ViewModelProvider.AndroidViewModelFactory::class.java.getDeclaredField("_instance")
                .apply { isAccessible = true }
                .set(null, null)
        }
    }
}
