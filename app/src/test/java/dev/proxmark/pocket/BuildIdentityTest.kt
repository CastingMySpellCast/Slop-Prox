package dev.proxmark.pocket

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.proxmark.pocket.screens.SettingsScreen
import dev.proxmark.pocket.ui.PocketTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A report has to say which build it came from: the version and the source commit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BuildIdentityTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val label by lazy {
        val notices = loadNotices(context.assets)
        "${BuildConfig.VERSION_NAME} (${notices.appCommit.take(7)}${if (notices.appModified) "+" else ""})"
    }

    private fun activity(): ComponentActivity {
        shadowOf(context.packageManager)
            .addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        return Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
    }

    @Test
    fun theReleaseIsNotTheLastPrerelease() {
        assertEquals("1.5.0", BuildConfig.VERSION_NAME)
        assertTrue(BuildConfig.VERSION_CODE >= 10)
    }

    @Test
    fun settingsShowsTheCommitBesideTheVersion() {
        val app = AppScope(PocketModel(context), {}, {}, {}, {}, {}, {}, {}, {}, { _, _ -> }, {}, {}, {})
        activity().setContent { PocketTheme(false) { SettingsScreen(app) } }
        compose.onNodeWithText(label, substring = true).assertExists()
    }

    @Test
    fun aboutShowsTheSameVersionAndCommit() {
        activity().setContent { AboutScreen {} }
        compose.onNodeWithText("Proxmark Pocket $label").assertExists()
    }
}
