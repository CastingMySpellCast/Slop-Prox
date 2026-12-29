package dev.proxmark.pocket

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.result.ActivityResultLauncher

/**
 * Starts the system chooser for [intent] in a task of its own. Android takes the Recents snapshot
 * according to the activity on top of the task, and a chooser stacked on this app's allows
 * snapshots: the screen behind it would show in Recents. Every share or "open with" goes here.
 */
internal fun Context.startChooser(intent: Intent, title: String) {
    startActivity(Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

internal const val NO_FILE_PICKER =
    "This phone has no file picker. Turn on the Files app in Android Settings, or install one, then try again."

/**
 * Opens a file picker or another app for [input]. A phone can lack one, or have it turned off, and
 * [ActivityResultLauncher.launch] then throws: [missing] says so instead of ending the app.
 */
internal fun <I> ActivityResultLauncher<I>.launchOr(input: I, missing: () -> Unit) {
    try {
        launch(input)
    } catch (_: ActivityNotFoundException) {
        missing()
    }
}

private const val MAX_TRANSFER_CHARS = 100_000

/**
 * [text] cut to what the clipboard and a share can carry: Android passes about 1 MB between apps,
 * and a longer transcript ends the app with TransactionTooLargeException. The newest lines are kept.
 */
internal fun forTransfer(text: String): String {
    if (text.length <= MAX_TRANSFER_CHARS) return text
    val tail = text.takeLast(MAX_TRANSFER_CHARS)
    return "[Earlier output left out. Save in the terminal keeps all of it.]\n" + tail.substringAfter('\n', tail)
}
