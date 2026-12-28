package dev.proxmark.pocket.transport

import android.content.Intent

/** A recreated activity, or one reopened from recents, still carries the attach that first started it. */
internal fun isReplayedAttach(recreated: Boolean, intentFlags: Int): Boolean =
    recreated || intentFlags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
