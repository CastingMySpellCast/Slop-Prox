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
