package dev.proxmark.pocket

import android.content.Context
import android.content.Intent

/**
 * Starts the system chooser for [intent] in a task of its own. Android takes the Recents snapshot
 * according to the activity on top of the task, and a chooser stacked on this app's allows
 * snapshots: the screen behind it would show in Recents. Every share or "open with" goes here.
 */
internal fun Context.startChooser(intent: Intent, title: String) {
    startActivity(Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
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
