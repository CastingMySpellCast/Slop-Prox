package dev.proxmark.pocket.nfc

import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.FreshViewModels
import dev.proxmark.pocket.MainActivity
import dev.proxmark.pocket.PocketModel
import dev.proxmark.pocket.awaitOnMain
import dev.proxmark.pocket.nativebridge.Pm3Resources
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Review findings for the Phone NFC sheets. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneNfcSheetFindingsTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]
    private val adapter get() = shadowOf(NfcAdapter.getDefaultAdapter(ui.activity))
    private val packages get() = shadowOf(ui.activity.packageManager)
    private val notifications get() = shadowOf(ui.activity.getSystemService(NotificationManager::class.java))
    private val readerArmed get() = ui.runOnIdle { adapter.isInReaderMode }

    @Before fun turnNfcOn() {
        ui.runOnIdle {
            packages.setSystemFeature(PackageManager.FEATURE_NFC, true)
            packages.setSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION, true)
            adapter.setEnabled(true)
            model.activePhoneNfcTask = null
        }
    }

    @After fun closeSheet() {
        ui.runOnIdle { model.activePhoneNfcTask = null }
        PocketHceEngine.stop()
    }

    private fun open(task: PhoneNfcTask) {
        ui.runOnIdle { model.activePhoneNfcTask = task }
        ui.waitForIdle()
    }

    private fun finish(result: PhoneNfcOpResult) {
        ui.runOnIdle { model.phoneNfcSheet!!.result = result }
        ui.waitForIdle()
    }

    private fun press(text: String) {
        ui.onNodeWithText(text).performScrollTo().performClick()
        ui.waitForIdle()
    }

    private fun suite() {
        ui.runOnIdle { model.openPhoneNfcSuite() }
        ui.waitForIdle()
    }

    private fun recreate() {
        ui.activityRule.scenario.recreate()
        ui.waitForIdle()
    }

    private fun exists(text: String) = ui.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()

    private fun View.keepsScreenOn(): Boolean =
        keepScreenOn || (this is ViewGroup && (0 until childCount).any { getChildAt(it).keepsScreenOn() })

    private val screenKeptOn get() = ui.runOnIdle { ui.activity.window.decorView.keepsScreenOn() }

    private val writeTask = PhoneNfcTask.WriteMifareClassic("front-door.bin", ByteArray(1024), true, true, null)

    @Test fun aWriteWaitsForStartAndNamesTheFile() {
        open(writeTask)
        assertFalse(readerArmed)
        assertTrue(exists("front-door.bin"))
        press("Start writing")
        assertTrue(readerArmed)
    }

    @Test fun apdusAreNotSentAgainWithoutStart() {
        open(PhoneNfcTask.TransceiveApdu(listOf("00A40400")))
        assertTrue(readerArmed)
        finish(PhoneNfcOpResult(ok = true, headline = "Sent", logText = "[+] sent\n"))
        press("Send again…")
        assertFalse(readerArmed)
        press("Start sending")
        assertTrue(readerArmed)
    }

    @Test fun theScreenStaysOnWhileACardIsAwaited() {
        assertFalse(screenKeptOn)
        open(PhoneNfcTask.Identify)
        assertTrue(screenKeptOn)
        finish(PhoneNfcOpResult(ok = true, headline = "Read", logText = "[+] read\n"))
        assertFalse(screenKeptOn)
    }

    @Test fun theSheetCannotBeClosedOrTurnedWhileACardIsBeingWorkedOn() {
        open(PhoneNfcTask.DumpMifareClassic(null))
        ui.runOnIdle { model.phoneNfcSheet!!.progress = "Sector 3/16…" }
        ui.waitForIdle()
        ui.onNodeWithText("Close").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("Back up a key card").performTouchInput { swipeDown(startY = 0f, endY = 3000f) }
        ui.waitForIdle()
        assertNotNull(ui.runOnIdle { model.phoneNfcSheet })
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LOCKED, ui.activity.requestedOrientation)

        finish(PhoneNfcOpResult(ok = true, headline = "Read", logText = "[+] read\n"))
        ui.onNodeWithText("Close").performScrollTo().assertIsEnabled()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, ui.activity.requestedOrientation)
    }

    @Test fun nfcTurnedOnInSettingsIsNoticed() {
        ui.runOnIdle { adapter.setEnabled(false) }
        open(PhoneNfcTask.Identify)
        assertTrue(exists("NFC is turned off"))
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        adapter.setEnabled(true)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.waitForIdle()
        assertFalse(exists("NFC is turned off"))
        assertTrue(readerArmed)
    }

    @Test fun everyDictionaryCanBeChosenForADump() {
        val folder = java.io.File(Pm3Resources.pm3Dir(ui.activity), "dictionaries").apply { mkdirs() }
        (List(20) { "list%02d".format(it) } + "zz_mine").forEach {
            java.io.File(folder, "$it.dic").writeText("FFFFFFFFFFFF\n")
        }
        ui.runOnIdle { model.refreshResourcesState(force = true) }
        awaitOnMain("the dictionaries") { "zz_mine" in model.dictionaries }
        suite()
        press("Back up a key card")
        press(model.dictionaries.first().removeSuffix(".dic"))
        ui.onNodeWithText("zz_mine").performScrollTo().performClick()
        ui.waitForIdle()
        press("Tap Card to Dump")
        assertEquals("zz_mine", (ui.runOnIdle { model.activePhoneNfcTask } as PhoneNfcTask.DumpMifareClassic).dictName)
    }

    @Test fun typedTextOutlivesARecreatedActivity() {
        suite()
        press("Put a link, text or Wi-Fi on a tag")
        press(NdefDraftKind.WIFI.label)
        ui.onNode(hasSetTextAction() and hasText(NdefDraftKind.WIFI.primaryLabel)).performTextReplacement("HomeNet")
        ui.onNode(hasSetTextAction() and hasText("Wi-Fi Passphrase (blank for Open)")).performTextReplacement("secret-pass")
        recreate()
        assertTrue(exists("HomeNet"))
        assertTrue(exists("secret-pass"))
    }

    @Test fun aMalformedPasswordIsRefusedBeforeTheTap() {
        suite()
        press("Back up a sticker or ticket")
        ui.onNode(hasSetTextAction()).performTextReplacement("FFFF")
        ui.onNodeWithText("Tap NTAG to Dump").assertIsNotEnabled()
        ui.onNode(hasSetTextAction()).performTextReplacement("FFFF FFFF")
        ui.onNodeWithText("Tap NTAG to Dump").assertIsEnabled()
    }

    @Test fun emulationDoesNotStartWithNfcOff() {
        ui.runOnIdle { adapter.setEnabled(false) }
        suite()
        press("Use this phone as a tag")
        ui.onNodeWithText("Start HCE Emulation").performScrollTo().assertIsNotEnabled()
    }

    @Test fun emulationDoesNotStartOnAPhoneThatCannotDoIt() {
        ui.runOnIdle { packages.setSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION, false) }
        suite()
        press("Use this phone as a tag")
        ui.onNodeWithText("Start HCE Emulation").performScrollTo().assertIsNotEnabled()
    }

    @Test fun emulationIsShownEverywhereAndStopsWithOneTap() {
        suite()
        press("Use this phone as a tag")
        press("Start HCE Emulation")
        val posted = notifications.allNotifications.single { it.actions?.any { a -> a.title == "Stop" } == true }
        // another page still says so
        ui.runOnIdle { model.navigate(dev.proxmark.pocket.Page.HOME) }
        ui.waitForIdle()
        assertTrue(exists("This phone is emulating a tag"))
        posted.actions.single().actionIntent.send()
        ui.waitForIdle()
        assertFalse(PocketHceEngine.active)
        assertFalse(exists("This phone is emulating a tag"))
        assertTrue(notifications.allNotifications.none { it.actions?.any { a -> a.title == "Stop" } == true })
    }

    @Test fun aRefusedPasswordIsNotOfferedAgain() {
        open(PhoneNfcTask.DumpNtagUltralight("01020304"))
        finish(PhoneNfcOpResult(ok = false, headline = "Partial", logText = "[-] rejected\n", passwordRejected = true))
        assertFalse(exists("Scan Again"))
    }

    @Test fun missingKeysAreSearchedForFromTheResult() {
        val state = PartialMfcDumpState(
            uidCompact = "01020304", sectorCount = 16, dumpBytes = ByteArray(1024), keyBin = ByteArray(192),
            foundKeyAHex = List(16) { "FFFFFFFFFFFF" }, foundKeyBHex = List(16) { null },
            completedSectors = BooleanArray(16) { true }, discoveredKeys = emptySet(), unknown = setOf(58)
        )
        open(PhoneNfcTask.DumpMifareClassic(null))
        finish(PhoneNfcOpResult(ok = true, headline = "Read", logText = "[+] read\n", partialMfcState = state))
        press("Find the missing keys (slower)")
        val task = ui.runOnIdle { model.phoneNfcSheet!!.task } as PhoneNfcTask.DumpMifareClassic
        assertTrue(task.exhaustiveKeyB)
        assertTrue(readerArmed)
        assertTrue(exists("Find missing MIFARE keys"))
    }

    @Test fun aPhoneCloneCopiesTheKeysUnlessToldNotTo() {
        val folder = Pm3Resources.pm3Dir(ui.activity).apply { mkdirs() }
        java.io.File(folder, "hf-mf-01020304-dump.bin").writeBytes(FakeClassicCard.blank(16))
        suite()
        press("Copy a backup onto a card")
        // the list is read off the main thread
        ui.waitUntil(30_000) { exists("Continue") }
        ui.onNode(isToggleable() and hasText("Write Sector Trailers (Keys & Access Bits)", substring = true))
            .performScrollTo().assertIsOn()
        press("Continue")
        assertFalse(readerArmed)
        assertTrue((ui.runOnIdle { model.activePhoneNfcTask } as PhoneNfcTask.WriteMifareClassic).writeTrailers)
    }

    @Test fun aWaitingReadSaysWhatAPhoneCannotRead() {
        open(PhoneNfcTask.Identify)
        assertTrue(exists("125 kHz"))
        assertTrue(exists("back of the phone"))
    }

    @Test fun theLinkWriterHasNothingToWriteUntilAnAddressIsTyped() {
        suite()
        press("Put a link, text or Wi-Fi on a tag")
        ui.onNodeWithText("Continue").assertIsNotEnabled()
        assertFalse(exists("proxmark.org/"))
        assertFalse(exists("Finish the address."))
    }

    @Test fun tappingTheChosenTypeKeepsWhatWasTyped() {
        suite()
        press("Put a link, text or Wi-Fi on a tag")
        press(NdefDraftKind.TEXT.label)
        ui.onNode(hasSetTextAction()).performTextReplacement("badge 42")
        press(NdefDraftKind.TEXT.label)
        assertTrue(exists("badge 42"))
    }

    @Test fun noSheetShowsBackticks() {
        suite()
        press("Back up a key card")
        assertFalse(exists("`"))
    }

    @Test fun theEmulatorSheetShowsNoBackticks() {
        suite()
        press("Use this phone as a tag")
        assertFalse(exists("`"))
    }

    @Test fun afterStartingEmulationThePageSaysWhatToDo() {
        suite()
        press("Use this phone as a tag")
        press("Start HCE Emulation")
        ui.onNodeWithText("Hold the back of this phone", substring = true).assertIsDisplayed()
    }

    @Test fun anotherWriteOverTheSameCardIsAskedFor() {
        open(writeTask)
        press("Start writing")
        finish(PhoneNfcOpResult(ok = false, headline = "Same UID", logText = "[!] same\n", sameCard = true))
        press("Write over it anyway")
        assertTrue((ui.runOnIdle { model.phoneNfcSheet!!.task } as PhoneNfcTask.WriteMifareClassic).allowSameCard)
        assertFalse(readerArmed)
    }

    @Test fun aReadCanBeKeptCopiedAndOpened() {
        val scan = dev.proxmark.pocket.PhoneNfcScanResult(
            "04 11 22 33 44 55 66", "04112233445566", "00 44", "00", listOf("NfcA"), "NTAG215", "https://example.com/x"
        )
        open(PhoneNfcTask.Identify)
        val result = PhoneNfcOpResult(ok = true, headline = "NTAG215", logText = "[+] read\n", scan = scan)
        ui.runOnIdle { model.ingestPhoneNfcOpResult(result, PhoneNfcTask.Identify) }
        finish(result)
        press("Copy text")
        val clipboard = ui.activity.getSystemService(android.content.ClipboardManager::class.java)
        assertEquals("https://example.com/x", clipboard.primaryClip!!.getItemAt(0).text.toString())
        press("Open link")
        assertEquals("https://example.com/x", shadowOf(ui.activity).nextStartedActivity.dataString)
        press("Save to Cards")
        ui.runOnIdle { assertTrue(model.savedTags.any { it.uidOrId.replace(" ", "") == "04112233445566" }) }
    }

    @Test fun thePocketServiceIsPreferredOnlyWhileEmulatingInFront() {
        fun preferred() = org.robolectric.shadows.ShadowCardEmulation.getPreferredService()?.className
        val ours = PocketHceService::class.java.name
        suite()
        press("Use this phone as a tag")
        press("Start HCE Emulation")
        ui.waitForIdle()
        assertEquals(ours, preferred())
        ui.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
        assertEquals(null, preferred())
        ui.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        ui.waitForIdle()
        assertEquals(ours, preferred())
        ui.onNodeWithText("Stop emulating").performClick()
        ui.waitForIdle()
        assertEquals(null, preferred())
    }

    @Test fun backOnAndroid13LeavesAWorkingSheetInView() {
        open(PhoneNfcTask.Identify)
        ui.runOnIdle { model.phoneNfcSheet!!.progress = "Reading sector 3" }
        ui.waitForIdle()
        ui.runOnIdle { systemBack() }
        ui.waitForIdle()
        ui.onNodeWithText("Reading sector 3").assertIsDisplayed()
    }

    /** What Android 13+ calls: the callback the sheet's own window registered when it was created. */
    private fun systemBack() {
        fun find(view: View): View? = if (view.javaClass.simpleName == "ModalBottomSheetDialogLayout") view
        else (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { find(group.getChildAt(it)) } }
        val layout = find(org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView)!!
        val field = layout.javaClass.getDeclaredField("backCallback").apply { isAccessible = true }
        (field.get(layout) as android.window.OnBackInvokedCallback).onBackInvoked()
    }

    @Test fun savingAReadTagSavesThatTagNotTheOneOnScreen() {
        fun scan(uid: String) = dev.proxmark.pocket.PhoneNfcScanResult(
            uid.chunked(2).joinToString(" "), uid, "00 44", "00", listOf("NfcA"), "NTAG215", null
        )
        open(PhoneNfcTask.Identify)
        ui.runOnIdle {
            model.ingestPhoneNfcOpResult(
                PhoneNfcOpResult(ok = true, headline = "other", logText = "", scan = scan("04AAAAAAAAAAAA")),
                PhoneNfcTask.Identify
            )
        }
        // Read while a command ran: the card on screen stayed the other one.
        finish(PhoneNfcOpResult(ok = true, headline = "NTAG215", logText = "[+] read\n", scan = scan("04112233445566")))
        press("Save to Cards")
        ui.runOnIdle {
            val uids = model.savedTags.map { it.uidOrId.replace(" ", "") }
            assertTrue(uids.toString(), "04112233445566" in uids)
            assertFalse(uids.toString(), "04AAAAAAAAAAAA" in uids)
        }
    }

    @Test fun theScreenStaysOnWhileEmulatingAndSaysSo() {
        suite()
        assertFalse(screenKeptOn)
        press("Use this phone as a tag")
        press("Start HCE Emulation")
        ui.waitForIdle()
        assertTrue(screenKeptOn)
        assertTrue(exists("screen stays on"))
        ui.onNodeWithText("Stop emulating").performClick()
        ui.waitForIdle()
        assertFalse(screenKeptOn)
    }

    @Test fun aCompleteDumpCanBeScannedAgainWithoutTheRefusedPassword() {
        open(PhoneNfcTask.DumpNtagUltralight("FFFFFFFF"))
        finish(PhoneNfcOpResult(ok = true, headline = "Dumped", logText = "[+] dumped\n", passwordRejected = true))
        press("Scan Again")
        assertEquals(null, (ui.runOnIdle { model.phoneNfcSheet!!.task } as PhoneNfcTask.DumpNtagUltralight).passwordHex)
    }

    @Test fun theStickerWriteSaysTheUidStays() {
        open(PhoneNfcTask.WriteNtagUltralight("a.bin", ByteArray(180), null, false))
        assertTrue(exists("keeps its own UID"))
    }

    @Test fun aProtectedStickerCanBeReadWithAPasswordFromTheSameSheet() {
        open(PhoneNfcTask.DumpNtagUltralight(null))
        finish(PhoneNfcOpResult(ok = false, headline = "Partial dump", logText = "[=] partial\n"))
        ui.onNode(hasSetTextAction()).performScrollTo().performTextReplacement("01020304")
        press("Read with password")
        assertEquals("01020304", (ui.runOnIdle { model.phoneNfcSheet!!.task } as PhoneNfcTask.DumpNtagUltralight).passwordHex)
    }

    @Test fun thePhoneAsATagSheetSaysItIsNotACardCopy() {
        suite()
        press("Use this phone as a tag")
        assertTrue(exists("cannot act as a card you have read"))
    }
}
