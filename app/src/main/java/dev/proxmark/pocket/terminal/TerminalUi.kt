package dev.proxmark.pocket.terminal

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.UriHandler

/** Opens a link the client printed, and says so when nothing on the device can. */
@Composable
internal fun rememberTerminalUriHandler(onError: (String) -> Unit): UriHandler {
    val context = LocalContext.current
    val report by rememberUpdatedState(onError)
    return remember(context) {
        object : UriHandler {
            override fun openUri(uri: String) {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    context.startActivity(intent)
                } catch (e: ActivityNotFoundException) {
                    report("No app on this device can open $uri")
                } catch (e: SecurityException) {
                    report("Could not open $uri: ${e.message}")
                }
            }
        }
    }
}

/**
 * Keeps the newest output in view. After `clear` the new screen starts at the
 * top instead, until what follows no longer fits below it.
 */
internal suspend fun LazyListState.followOutput(lineCount: Int, screenStart: Int) {
    if (screenStart < 0) {
        if (lineCount > 0) scrollToItem(lineCount - 1)
        return
    }
    scrollToItem(screenStart)
    if (screenStart >= lineCount) return
    val info = layoutInfo
    val last = info.visibleItemsInfo.firstOrNull { it.index == lineCount - 1 }
    if (last == null || last.offset + last.size > info.viewportEndOffset) {
        val size = last?.size ?: info.visibleItemsInfo.firstOrNull()?.size ?: 0
        scrollToItem(lineCount - 1, size - info.viewportSize.height)
    }
}
