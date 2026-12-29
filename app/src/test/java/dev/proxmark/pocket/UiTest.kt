package dev.proxmark.pocket

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.usb.UsbDevice
import android.view.View
import androidx.compose.runtime.MutableState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.core.view.drawToBitmap
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.firmware.ElfImage
import dev.proxmark.pocket.firmware.FirmwareStatus
import dev.proxmark.pocket.firmware.FlashJob
import dev.proxmark.pocket.firmware.FlashSource
import dev.proxmark.pocket.firmware.NextStep
import dev.proxmark.pocket.firmware.StagedImage
import dev.proxmark.pocket.nativebridge.FirmwareMismatch
import dev.proxmark.pocket.screens.icon
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.transport.UsbReaderDevice
import dev.proxmark.pocket.ui.darkColors
import dev.proxmark.pocket.ui.iconCatalog
import dev.proxmark.pocket.ui.lightColors
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

/** Holds the framework described in docs/UI.md together. New pages are covered without editing this. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UiTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun screen(name: String) = save(name) { ui.activity.window.decorView }
    private fun dialog(name: String) = save(name) { ShadowDialog.getLatestDialog().window!!.decorView }

    private fun save(name: String, view: () -> View) {
        val path = System.getProperty("pocket.screens") ?: return
        ui.waitForIdle()
        val image = ui.runOnIdle { view().drawToBitmap() }
        File(path, "$name.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    /** The texts on screen that are laid out right to left, where digit groups swap places. */
    private fun rightToLeftTexts(): List<String> {
        ui.waitForIdle()
        return ui.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .mapNotNull { node ->
                val results = mutableListOf<TextLayoutResult>()
                ui.runOnIdle { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results) }
                results.firstOrNull()?.takeIf { layout ->
                    (0 until layout.lineCount).any {
                        layout.getParagraphDirection(layout.getLineStart(it)) == ResolvedTextDirection.Rtl
                    }
                }?.layoutInput?.text?.text
            }
    }
    private fun inMenu(page: Page) = ui.onNode(hasText(page.title) and hasClickAction())

    @Before fun reset() = ui.runOnIdle {
        // The session and saved choices outlive a test, so don't rely on what ran before.
        model.disconnect()
        model.setFieldMode(false)
        model.navigate(Page.start)
        model.appearance(Theme.Light)
        model.showModelOnHome(true)
        Page.entries.forEach { model.showInMenu(it, true) }
    }

    private fun openEveryPage(suffix: String) {
        for (theme in listOf(Theme.Light, Theme.Dark)) {
            ui.runOnIdle { model.appearance(theme) }
            for (page in Page.entries) {
                ui.runOnIdle {
                    model.navigate(Page.start)
                    model.navigate(page)
                }
                ui.onAllNodesWithText(page.heading)[0].assertIsDisplayed()
                screen("page-${page.name.lowercase()}-${theme.name.lowercase()}$suffix")
                if (page in model.menu) inMenu(page).assertIsSelected()
                else {
                    ui.onNodeWithContentDescription("Back").performClick()
                    ui.runOnIdle { assertEquals(Page.start, model.page) }
                }
            }
        }
    }

    @Test fun everyPageOpensAndGoesBack() = openEveryPage("")

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi", fontScale = 1.3f)
    fun everyPageOpensOnASmallPhoneWithLargeText() = openEveryPage("-small")

    @Test @Config(qualifiers = "w892dp-h412dp-land-xhdpi")
    fun everyPageOpensOnAWideScreen() = openEveryPage("-wide")

    @Test @Config(qualifiers = "w892dp-h412dp-land-xhdpi")
    fun theTerminalStaysUsableOnAWideShortScreen() {
        ui.runOnIdle { model.navigate(Page.COMMANDS) }
        ui.onNodeWithText("Ready.", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Type any pm3 command", substring = true).assertIsDisplayed()
        // What doesn't fit is below, not squeezed away.
        ui.onNodeWithText("Structured Hardware Checks").performScrollTo().assertIsDisplayed()
        screen("terminal-wide-scrolled")
    }

    @Test fun aPageKeepsItsPlaceForBackAndTheQuickMenuOnly() {
        // the quick menu's pages keep their place while switching between them
        inMenu(Page.TOOLS).performClick()
        ui.onNodeWithText("Phone NFC").performScrollTo()
        ui.onNodeWithText("Search commands").assertIsNotDisplayed()
        inMenu(Page.HOME).performClick()
        inMenu(Page.TOOLS).performClick()
        ui.onNodeWithText("Phone NFC").assertIsDisplayed()

        // any other page starts at its top when it is opened again
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("3D model on Home").performScrollTo()
        ui.onNodeWithText("Interface mode").assertIsNotDisplayed()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Interface mode").assertIsDisplayed()
    }

    @Test fun pickedFirmwareIsNotWrittenBeforeAYes() {
        fun picked(writesBootloader: Boolean) = listOf(StagedImage(
            File(ui.activity.cacheDir, "picked.elf"), ElfImage(ElfImage.Chip.AT91, writesBootloader)))
        ui.waitUntil(10_000) { !model.busy }
        ui.runOnIdle {
            // the bootrom is refused without the box that unlocks it
            assertEquals("Writing the bootrom needs Unlock bootloader.", model.offerFlash(picked(true), false, false))
            assertNull(model.quickFlash)
            assertNull(model.offerFlash(picked(true), true, false))
        }
        ui.onNodeWithText("Flash your firmware?").assertIsDisplayed()
        ui.onNodeWithText("only a JTAG programmer", substring = true).assertExists()
        ui.onNodeWithText("Cancel").performClick()
        ui.onNodeWithText("Flash your firmware?").assertDoesNotExist()
        ui.runOnIdle {
            assertNull(model.quickFlash)
            assertFalse(model.busy)
            assertNull(model.offerFlash(picked(false), false, false))
        }
        ui.onNode(hasText("Flash") and hasAnyAncestor(isDialog())).performClick()
        // no reader is there, so the job that the yes started ends by saying so
        ui.waitUntil(10_000) { model.error != null }
        ui.runOnIdle {
            assertEquals(
                "Plug the reader in by USB, or connect it first. If it is plugged in and does not show up: " +
                    "unplug it, hold its button while you plug it back in, keep holding, and try again.",
                model.error
            )
            model.error = null
        }
    }

    @Test @Config(qualifiers = "w640dp-h320dp-land-xhdpi") fun fieldModeKeepsItsContentOnAPhoneOnItsSide() {
        ui.runOnIdle { model.setFieldMode(true) }
        // the dock is one row there, so the card above it is all on screen
        ui.onNodeWithText("Phone NFC Field Ready").assertIsDisplayed()
        ui.onNodeWithText("SCAN NFC").assertIsDisplayed()
        ui.onNodeWithText("Dump NTAG").assertIsDisplayed()
        ui.onNodeWithText("probe DESFire/EMV", substring = true).assertIsDisplayed()
        screen("field-mode-sideways")
    }

    @Test fun anOpenEditorAndWhatWasTypedOutliveATurnOfThePhone() {
        ui.runOnIdle { model.navigate(Page.VAULT) }
        ui.onNodeWithText("Key Dictionaries").performClick()
        ui.onNodeWithText("New .dic").performClick()
        ui.onNodeWithText("Create").performScrollTo().performClick()
        ui.onNode(hasSetTextAction() and hasText("Add hex key", substring = true))
            .performScrollTo().performTextInput("A0A1A2A3")
        // turning the phone builds the screen again
        ui.activityRule.scenario.recreate()
        ui.onNode(hasSetTextAction() and hasText("A0A1A2A3", substring = true)).assertExists()
    }

    @Test fun theConnectSheetOnHomeOutlivesATurnOfThePhone() {
        ui.runOnIdle { model.showDevices(PickerTab.USB) }
        ui.onNodeWithText("Connect Proxmark").assertExists()
        ui.activityRule.scenario.recreate()
        ui.onNodeWithText("Connect Proxmark").assertExists()
    }

    @Test fun aFailedFirmwareJobOffersWhatToDoNext() {
        ui.waitUntil(10_000) { !model.busy }
        val image = StagedImage(File(ui.activity.cacheDir, "picked.elf"), ElfImage(ElfImage.Chip.AT91, false))
        ui.runOnIdle {
            val job = FlashJob(FlashSource.Files(listOf(image)))
            model.controller.firmware.start("Flashing", false, job)
            model.controller.firmware.finish(FirmwareStatus.Outcome(
                false, "This firmware was built from other sources than the app.",
                next = listOf(NextStep.CHOOSE_IMAGE, NextStep.FORCE, NextStep.PRESS_BUTTON)))
            model.firmwareScreen = true
        }
        ui.onNodeWithText(NextStep.CHOOSE_IMAGE.label).assertIsDisplayed()
        screen("firmware-failed")
        ui.onNodeWithText(NextStep.CHOOSE_IMAGE.label).performClick()
        ui.runOnIdle {
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(ui.activity).nextStartedActivity?.action)
        }
        // nothing to tap for what the user does at the reader
        ui.onNodeWithText(NextStep.PRESS_BUTTON.label).assertDoesNotExist()
        ui.onNodeWithText(NextStep.FORCE.label).performScrollTo().performClick()
        // the same images again, now forced, and still only after a yes
        ui.onNodeWithText("Flash your firmware?").assertIsDisplayed()
        ui.onNodeWithText("Force skips the check", substring = true).assertExists()
        ui.onNodeWithText("Cancel").performClick()
        ui.runOnIdle { assertFalse(model.busy) }
    }

    /** The job that failed went over the air, and the reader in use still is that wireless one. */
    @Test fun useUsbDoesNotFlashOverTheWirelessLinkAgain() {
        ui.waitUntil(10_000) { !model.busy }
        val image = StagedImage(File(ui.activity.cacheDir, "picked.elf"), ElfImage(ElfImage.Chip.AT91, false))
        @Suppress("UNCHECKED_CAST")
        fun <T> stateOf(owner: Any, name: String) = owner.javaClass.getDeclaredField("$name\$delegate")
            .apply { isAccessible = true }.get(owner) as MutableState<T>
        ui.runOnIdle {
            model.controller.activeDeviceLabel = "PM3_RDV4.0"
            model.controller.transport = TransportKind.BLUETOOTH_CLASSIC
            model.controller.firmware.start("Flashing", false, FlashJob(FlashSource.Files(listOf(image))))
            model.controller.firmware.finish(FirmwareStatus.Outcome(
                false, "This reader's bootloader cannot be flashed over Bluetooth.",
                next = listOf(NextStep.USE_USB)))
            model.firmwareScreen = true
        }
        // nothing is plugged in yet, so there is nothing to ask about
        ui.onNodeWithText(NextStep.USE_USB.label).performScrollTo().performClick()
        ui.onNodeWithText("Flash your firmware?").assertDoesNotExist()
        ui.runOnIdle {
            assertTrue(model.error.orEmpty().contains("Plug the reader in by USB"))
            model.error = null
            val cabled = Shadow.newInstanceOf(UsbDevice::class.java)
            // equality compares names, which the empty shadow does not have
            ReflectionHelpers.setField(cabled, "mName", "/dev/bus/usb/001/002")
            stateOf<List<UsbReaderDevice>>(model, "usbDevices").value =
                listOf(UsbReaderDevice(cabled, "Cabled reader", "9AC4:4B8F", true))
        }
        ui.onNodeWithText(NextStep.USE_USB.label).performScrollTo().performClick()
        ui.onNodeWithText("Flash your firmware?").assertIsDisplayed()
        ui.onNodeWithText("Through: USB: Cabled reader", substring = true).assertExists()
    }

    @Test fun aFirmwareMismatchOffersTheFirmwarePage() {
        ui.runOnIdle {
            // only a reader's answer sets the warning, so it is put in place here
            @Suppress("UNCHECKED_CAST")
            val warning = SessionController::class.java.getDeclaredField("firmwareWarning\$delegate")
                .apply { isAccessible = true }
                .get(model.controller) as MutableState<FirmwareWarning?>
            warning.value = FirmwareWarning(FirmwareMismatch.PROTOCOL, TransportKind.USB_OTG, "Proxmark3")
            model.error = "Could not connect"
        }
        ui.onNodeWithText("Update the firmware").assertIsDisplayed()
        ui.onNodeWithText("Connection ended").assertDoesNotExist()
        dialog("firmware-warning")
        ui.onNodeWithText("Open Firmware").performClick()
        ui.onAllNodesWithText(Page.FIRMWARE.heading)[0].assertIsDisplayed()
        ui.runOnIdle {
            assertNull(model.firmwareWarning)
            assertNull(model.error)
        }
    }

    @Test fun pagesAreRegisteredWithinTheRules() {
        val fixed = Page.entries.count { it.place == Place.Menu }
        val optional = Page.entries.count { it.place == Place.OptionalMenu }
        assertTrue("Three to five pages fit the quick menu. Place others under a page.", fixed >= 3 && fixed + optional <= 5)
        assertEquals("The start page is always in the quick menu", Place.Menu, Page.start.place)
        for (page in Page.entries) {
            val listed = page.place is Place.Under || page.place == Place.OptionalMenu
            assertEquals("${page.name} needs a summary only if a page lists it", listed, page.summary.isNotEmpty())
            (page.place as? Place.Under)?.let {
                assertTrue("${page.name} is under a page that can't list it", it.parent.scrolls && it.parent != page)
            }
        }
    }

    /** Reaches every listed page through the rows that lead to it, then goes back the same way. */
    @Test fun backRetracesNestedPages() {
        for (page in Page.entries.filter { it.place is Place.Under }) {
            val path = generateSequence(page) { (it.place as? Place.Under)?.parent }.toList().reversed()
            ui.runOnIdle {
                model.navigate(Page.start)
                model.navigate(path.first())
            }
            for (next in path.drop(1)) ui.onNodeWithText(next.summary).performScrollTo().performClick()
            for (previous in path.dropLast(1).reversed()) {
                ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
                ui.runOnIdle { assertEquals(previous, model.page) }
            }
        }
    }

    @Test fun optionalPagesLeaveTheQuickMenuButStayInSettings() {
        for (page in Page.entries.filter { it.place == Place.OptionalMenu }) {
            inMenu(page).assertIsDisplayed()
            ui.onNodeWithContentDescription("Settings").performClick()
            ui.onNodeWithText("${page.title} in quick menu").performScrollTo().assertIsOn().performClick().assertIsOff()
            // The activity and its model can use different preference caches under Robolectric.
            assertFalse("Saved for the next launch", page in PocketModel(model.getApplication()).menu)
            ui.onNodeWithText(page.summary).performScrollTo().assertIsDisplayed()
            screen("settings-${page.name.lowercase()}-hidden")
            ui.onNodeWithContentDescription("Back").performClick()
            inMenu(page).assertDoesNotExist()
        }
    }

    @Test fun modelGreetsOnceAndCanBeBroughtBack() {
        ui.runOnIdle { model.navigate(Page.HOME) }
        ui.onNodeWithContentDescription("Hide 3D model").performClick()
        ui.onNodeWithContentDescription("Explore in 3D").assertDoesNotExist()
        screen("home-model-hidden")
        ui.onNodeWithText("Undo").performClick()
        ui.onNodeWithContentDescription("Explore in 3D").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(Page.VIEWER, model.page) }
        ui.runOnIdle {
            model.showModelOnHome(false)
            model.navigate(Page.SETTINGS)
        }
        ui.onNodeWithText("3D model on Home").performScrollTo().assertIsOff().performClick().assertIsOn()
    }

    @Test fun textColorsMeetContrastGuidelines() {
        fun contrast(a: Color, b: Color): Float {
            val (dark, light) = listOf(a.luminance(), b.luminance()).sorted()
            return (light + .05f) / (dark + .05f)
        }
        val failures = mutableListOf<String>()
        for (style in ThemeStyle.entries) for (dark in listOf(false, true)) {
            if (style.forcesDark && !dark || style.forcesLight && dark) continue
            val colors = colorSchemeFor(style, dark).let { scheme ->
                if (style == ThemeStyle.POCKET) scheme else scheme.completed(dark)
            }
            val extras = extrasFor(style, dark)
            with(colors) {
                for ((name, text, behind) in listOf(
                    Triple("onSurface", onSurface, surfaceContainer), Triple("onSurfaceVariant", onSurfaceVariant, surface),
                    Triple("onSurfaceVariant in a panel", onSurfaceVariant, surfaceContainer),
                    Triple("onSurface when chosen", onSurface, surfaceBright), Triple("primary", primary, surface),
                    Triple("primary in a panel", primary, surfaceContainer),
                    Triple("onPrimary", onPrimary, primary), Triple("onPrimaryContainer", onPrimaryContainer, primaryContainer),
                    Triple("onSecondaryContainer", onSecondaryContainer, secondaryContainer),
                    Triple("error", error, surfaceContainerHigh), Triple("inversePrimary", inversePrimary, inverseSurface),
                    Triple("success", extras.success, surfaceContainer), Triple("warning", extras.warning, surfaceContainer),
                    Triple("terminal text", extras.terminalText, extras.terminalBackground),
                    Triple("terminal accent", extras.terminalAccent, extras.terminalBackground)
                )) if (contrast(text, behind) < 4.5f) failures += "$style dark=$dark $name ${contrast(text, behind)}"
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test fun launchScreenMatchesTheTheme() = assertLaunchColor(lightColors.surface)

    @Test @Config(qualifiers = "+night") fun darkLaunchScreenMatchesTheTheme() = assertLaunchColor(darkColors.surface)

    private fun assertLaunchColor(expected: Color) =
        assertEquals(expected.toArgb(), ui.activity.getColor(R.color.launch_background))

    @Test fun theConnectionIconMatchesTheLinkInUse() {
        assertEquals(R.drawable.ic_usb, TransportKind.USB_OTG.icon)
        assertEquals(R.drawable.ic_wifi, TransportKind.WIFI_TCP.icon)
        assertEquals(R.drawable.ic_bluetooth_connected, TransportKind.BLUETOOTH_CLASSIC.icon)
        assertEquals(R.drawable.ic_bluetooth_connected, TransportKind.BLE.icon)
        assertEquals(R.drawable.ic_link, TransportKind.DEMO.icon)
    }

    @Test fun iconCatalogIsComplete() {
        val shipped = R.drawable::class.java.fields.filter { it.name.startsWith("ic_") }.map { it.getInt(null) }
        assertEquals("List new icons in ui/Icons.kt", shipped.toSet(), iconCatalog.toSet())
        assertEquals("Listed twice", iconCatalog.size, iconCatalog.toSet().size)
    }

    @Test fun viewerUsesTheSameColorsAsTheApp() {
        val css = ui.activity.assets.open("viewer/viewer.css").bufferedReader().readText()
        for ((selector, colors) in listOf(":root{" to lightColors, ":root.dark{" to darkColors)) {
            val block = css.substringAfter(selector).substringBefore("}")
            fun hex(color: Color) = "#%06x".format(color.toArgb() and 0xFFFFFF)
            for ((name, color) in mapOf("bg" to colors.surface, "text" to colors.onSurface,
                "sub" to colors.onSurfaceVariant, "brand" to colors.primary, "onBrand" to colors.onPrimary,
                "panel" to colors.surfaceContainer, "raised" to colors.surfaceBright,
                "line" to colors.outlineVariant, "edge" to colors.outline)) {
                val value = Regex("--$name:(#[0-9a-f]+)").find(block)?.groupValues?.get(1)
                    ?.let { if (it.length == 4) "#" + it.drop(1).map { c -> "$c$c" }.joinToString("") else it }
                assertEquals("$selector --$name", hex(color), value)
            }
        }
    }

    @SuppressLint("MissingPermission")
    @Test fun sheetsAndDialogsOpen() {
        shadowOf(ui.activity.application).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = ui.activity.getSystemService(BluetoothManager::class.java)!!.adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        shadowOf(adapter).setBondedDevices(listOf("PM3_RDV4.0", "Bench reader").mapIndexed { index, name ->
            adapter.getRemoteDevice("00:11:22:33:44:5$index").also {
                shadowOf(it).setName(name)
                shadowOf(it).setType(BluetoothDevice.DEVICE_TYPE_CLASSIC)
            }
        }.toSet())
        ui.onNodeWithText("Connect device").performClick()
        ui.onNodeWithText("Bench reader").assertIsDisplayed()
        dialog("sheet-devices")
        ui.runOnIdle { model.dismissPicker() }

        ui.runOnIdle { model.error = "Example" }
        ui.onNodeWithText("Pairing guide").performClick()
        ui.runOnIdle { assertEquals(Page.GUIDE, model.page) }
    }

    /** A screen reader needs words for whatever can be pressed. */
    @Test @Config(qualifiers = "w360dp-h3000dp-xhdpi") fun everyControlHasAName() {
        val unnamed = sortedSetOf<String>()
        fun check(where: String) {
            ui.waitForIdle()
            for (node in ui.onAllNodes(hasClickAction()).fetchSemanticsNodes()) {
                val named = listOf(SemanticsProperties.Text, SemanticsProperties.ContentDescription,
                    SemanticsProperties.EditableText).any { it in node.config }
                if (!named) unnamed += "$where at ${node.boundsInRoot}"
            }
        }
        for (demo in listOf(false, true)) {
            if (demo) ui.runOnIdle { model.startDemo() }
            for (page in Page.entries) {
                ui.runOnIdle { model.navigate(Page.start); model.navigate(page) }
                check(page.name)
            }
            ui.runOnIdle { model.navigate(Page.start); model.setFieldMode(true) }
            check("Field Mode")
            ui.runOnIdle { model.setFieldMode(false) }
        }
        assertEquals(emptySet<String>(), unnamed)
    }

    /** The buttons beside the link's details were once pushed off the card by large text. */
    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi", fontScale = 2f)
    fun theReaderCardKeepsItsButtonsWithLargeText() {
        ui.runOnIdle {
            model.startDemo()
            model.navigate(Page.READER)
        }
        ui.onNodeWithContentDescription("Explore in 3D").assertIsDisplayed()
        ui.onNodeWithContentDescription("Refresh hardware status").assertIsDisplayed()
    }

    // The picture in docs/UI.md.
    @Test @Config(qualifiers = "w412dp-h3900dp-xhdpi") fun kitFitsOnePicture() {
        ui.runOnIdle { model.navigate(Page.KIT) }
        ui.onNodeWithText("BarChart").assertIsDisplayed()
        ui.onNodeWithText("wifi").assertIsDisplayed() // the last icon
        screen("ui-kit")
    }

    // The app is in English. Mirrored for a right-to-left language, it drew "04 12 34 56" as "56 34 12 04".
    @Config(qualifiers = "ar-rEG-ldrtl-w412dp-h892dp-xxhdpi")
    @Test fun textStaysLeftToRightOnARightToLeftPhone() {
        assertEquals("not mirrored", View.LAYOUT_DIRECTION_LTR, ui.activity.window.decorView.layoutDirection)
        ui.runOnIdle { model.startDemo() }
        for (page in Page.entries) {
            ui.runOnIdle {
                model.navigate(Page.start)
                model.navigate(page)
            }
            assertEquals(page.name, emptyList<String>(), rightToLeftTexts())
        }
        ui.runOnIdle { model.showDevices(null) }
        assertEquals("device picker", emptyList<String>(), rightToLeftTexts())
    }
}
