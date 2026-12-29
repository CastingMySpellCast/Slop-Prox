package dev.proxmark.pocket.passport

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import dev.proxmark.pocket.ComposeHost
import dev.proxmark.pocket.HostPm3Launcher
import dev.proxmark.pocket.PocketTheme
import dev.proxmark.pocket.Theme
import dev.proxmark.pocket.ThemeStyle
import dev.proxmark.pocket.colorSchemeFor
import dev.proxmark.pocket.completed
import dev.proxmark.pocket.extrasFor
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.resolveEffectiveDark
import dev.proxmark.pocket.screens.PassportView
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The small success and warning text of a passport dump, as drawn, in every palette. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class PassportContrastTest {
    @get:Rule(order = 0) val host = ComposeHost()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    private val root: File = Files.createTempDirectory("passport-contrast-").toFile()

    @After fun tearDown() {
        root.deleteRecursively()
    }

    private fun contrast(a: Color, b: Color): Float {
        val (high, low) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (high + 0.05f) / (low + 0.05f)
    }

    /** Colors of every text on screen that reads as a status. */
    private fun statuses(wanted: Regex): List<Pair<String, Color>> =
        ui.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
            .fetchSemanticsNodes().mapNotNull { node ->
                val text = node.config[SemanticsProperties.Text].joinToString { it.text }
                if (!wanted.containsMatchIn(text)) return@mapNotNull null
                val layouts = mutableListOf<TextLayoutResult>()
                node.config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
                text to layouts.single().layoutInput.style.color
            }

    /** Whatever surface a screen puts a status on. */
    @Test fun statusColorsSuitEverySurfaceOfTheirPalette() {
        val failures = mutableListOf<String>()
        for (style in ThemeStyle.entries) for (night in listOf(false, true)) {
            val dark = resolveEffectiveDark(if (night) Theme.Dark else Theme.Light, style, false)
            val scheme = colorSchemeFor(style, dark).completed(dark)
            val extras = extrasFor(style, dark)
            val surfaces = listOf(
                scheme.background, scheme.surface, scheme.surfaceContainerLowest, scheme.surfaceContainerLow,
                scheme.surfaceContainer, scheme.surfaceContainerHigh, scheme.surfaceContainerHighest
            )
            for ((name, color) in listOf("success" to extras.success, "warning" to extras.warning)) {
                val ratio = surfaces.minOf { contrast(color, it) }
                if (ratio < 4.5f) failures += "$style dark=$dark $name %.2f".format(ratio)
            }
        }
        assertTrue(failures.distinct().joinToString("\n", "\n"), failures.isEmpty())
    }

    @Test fun smallStatusTextIsReadableInEveryPalette() {
        val launcher = HostPm3Launcher(root)
        val controller = PassportController(
            launcher, File(root, "scratch"), object : PassportReaderLink {
                override fun unavailable(): String? = null
                override suspend fun execute(command: String, onChunk: (String) -> Unit) = Pm3Result(1, "")
                override fun cancel() {}
            }, Dispatchers.Unconfined
        )
        val dir = SyntheticPassport.write(File(root, "dump"))
        var style by mutableStateOf(ThemeStyle.TERRACOTTA)
        var night by mutableStateOf(false)
        var background = Color.Unspecified
        var card = Color.Unspecified
        ui.setContent {
            PocketTheme(night, style) {
                background = MaterialTheme.colorScheme.surface
                card = MaterialTheme.colorScheme.surfaceContainerLowest
                // as the app's shell draws every page, which gives text its color
                Surface(color = MaterialTheme.colorScheme.surface) { PassportView(controller) }
            }
        }
        ui.runOnIdle { controller.open(dir) }
        ui.waitForIdle()

        val failures = mutableListOf<String>()
        val pages = listOf(
            // tab, wanted text, whether it sits on a card
            Triple("Data page", Regex(" ✓$"), false),
            Triple("Data page", Regex("check digits are valid"), false),
            Triple("Security", Regex("hash-matched|^match$|^not checked$"), false),
            Triple("Files", Regex("^\\d+ B$|^protected$|^unreadable$"), true)
        )
        for (s in ThemeStyle.entries) for (n in listOf(false, true)) {
            if (s.forcesDark && !n || s.forcesLight && n) continue
            ui.runOnIdle { style = s; night = n }
            for ((tab, wanted, onCard) in pages) {
                // not a touch: the tab row scrolls its first tabs out of reach
                ui.onNodeWithText(tab).performSemanticsAction(SemanticsActions.OnClick)
                ui.waitForIdle()
                val found = statuses(wanted)
                // said in full: this failed once in a full run and passes alone
                assertTrue("$s night=$n: $tab shows no ${wanted.pattern}; on screen: ${statuses(Regex(""))
                    .map { it.first }}", found.isNotEmpty())
                if (tab == "Files") assertTrue(found.any { it.first == "protected" })
                for ((text, color) in found) {
                    val under = if (onCard) card else background
                    val ratio = contrast(color.compositeOver(under), under)
                    if (ratio < 4.5f) failures += "$s night=$n $tab '$text' %.2f".format(ratio)
                }
            }
        }
        assertTrue(failures.distinct().joinToString("\n", "\n"), failures.isEmpty())
    }
}
