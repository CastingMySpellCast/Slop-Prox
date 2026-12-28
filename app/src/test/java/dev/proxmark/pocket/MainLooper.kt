package dev.proxmark.pocket

import android.os.Looper
import java.util.concurrent.TimeUnit
import org.robolectric.Shadows.shadowOf

/** Runs the main looper, where the controller's coroutines live, until [done] is true. */
fun awaitOnMain(what: String, timeoutMs: Long = 60_000, done: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
        shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
        if (done()) return
        check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
        Thread.sleep(5)
    }
}
