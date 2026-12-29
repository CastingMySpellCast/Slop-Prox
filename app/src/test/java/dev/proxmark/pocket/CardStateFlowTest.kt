package dev.proxmark.pocket

import android.content.pm.PackageManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.WorkspaceEntry
import dev.proxmark.pocket.nfc.PartialMfcDumpState
import dev.proxmark.pocket.nfc.PhoneNfcOpResult
import dev.proxmark.pocket.nfc.PhoneNfcTask
import dev.proxmark.pocket.tools.HfDumpArtifact
import dev.proxmark.pocket.tools.KnownVaultCard
import dev.proxmark.pocket.tools.PhoneNfcStepKind
import dev.proxmark.pocket.tools.TagFamily
import dev.proxmark.pocket.tools.TagWorkflowEngine
import dev.proxmark.pocket.tools.WorkflowContext
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.tools.SavedTag
import dev.proxmark.pocket.tools.TagFrequency
import org.junit.Assert.assertFalse
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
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

/** What the card on screen is after a phone write, a deletion, or a scan during a command. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class CardStateFlowTest {
    @get:Rule(order = -2) val freshViewModels = FreshViewModels()
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private val model get() = ViewModelProvider(ui.activity)[PocketModel::class.java]

    @Before fun reset() = ui.runOnIdle {
        model.disconnect()
        model.clearWorkflowTag()
        model.activePhoneNfcTask = null
        model.setFieldMode(false)
        model.navigate(Page.HOME)
    }

    @After fun idle() = ui.runOnIdle {
        model.controller.activeCommandLabel = null
        model.controller.progress = null
    }

    private fun scan(uid: String) = PhoneNfcScanResult(
        uidHex = uid, uidCompact = uid, ndefPreview = null,
        techNames = listOf("MifareClassic", "NfcA"), atqaHex = "00 04", sakHex = "08",
        cardTypeHint = "MIFARE Classic 1K"
    )

    private fun vault(name: String) = File(Pm3Resources.pm3Dir(ui.activity).apply { mkdirs() }, name)

    private fun dumped(uid: String): WorkflowContext {
        val name = "hf-mf-$uid-dump.bin"
        vault(name).writeBytes(ByteArray(1024))
        val tag = TagWorkflowEngine.writtenCard(HfDumpArtifact(TagFamily.MIFARE_CLASSIC, "MIFARE Classic 1K", uid, name,
            mifareSizeFlag = "--1k"))
        return WorkflowContext(detectedTag = tag, lastDumpFile = name,
            lastHfDump = HfDumpArtifact(tag.family, tag.title, uid, name, mifareSizeFlag = "--1k"))
    }

    private fun phoneWrite(name: String) = PhoneNfcTask.WriteMifareClassic(
        sourceName = name, dumpBytes = ByteArray(1024), writeBlock0Cuid = true, writeTrailers = true, dictName = null
    )

    @Test fun aPhoneWriteLeadsToCheckingTheCopyNotToWritingAgain() = ui.runOnIdle {
        model.controller.workflow = dumped("04A1B2C3")
        model.ingestPhoneNfcOpResult(
            PhoneNfcOpResult(ok = true, headline = "Written", logText = "[+] done\n", scan = scan("11223344")),
            phoneWrite("hf-mf-04A1B2C3-dump.bin")
        )
        // the blank as it was before the write is not the card on screen
        assertEquals("04A1B2C3", model.workflow.detectedTag?.uidOrId)
        assertEquals("04A1B2C3", model.workflow.expected?.uidOrId)
        assertNotNull(model.workflow.nextSteps(false).firstOrNull { it.phoneNfcKind == PhoneNfcStepKind.IDENTIFY_VERIFY })
    }

    @Test fun thePhoneCloneCopiesTheKeysToo() {
        ui.runOnIdle {
            model.controller.workflow = dumped("04A1B2C3")
            model.executeGuidedStep(
                model.workflow.nextSteps(false).first { it.phoneNfcKind == PhoneNfcStepKind.WRITE_MIFARE_CLASSIC }
            )
        }
        ui.waitUntil(5000) { model.activePhoneNfcTask != null }
        assertTrue((model.activePhoneNfcTask as PhoneNfcTask.WriteMifareClassic).writeTrailers)
        ui.runOnIdle { model.activePhoneNfcTask = null }
    }

    /** A written copy waiting to be checked, with the sheet its Verify step opens. */
    private fun openPhoneVerify() {
        model.controller.workflow = dumped("04A1B2C3")
        model.ingestPhoneNfcOpResult(
            PhoneNfcOpResult(ok = true, headline = "Written", logText = "", scan = scan("11223344")),
            phoneWrite("hf-mf-04A1B2C3-dump.bin")
        )
        model.executeGuidedStep(
            model.workflow.nextSteps(false).first { it.phoneNfcKind == PhoneNfcStepKind.IDENTIFY_VERIFY }
        )
    }

    private fun phoneRead(uid: String) = model.ingestPhoneNfcOpResult(
        PhoneNfcOpResult(ok = true, headline = "Read", logText = "", scan = scan(uid)), PhoneNfcTask.Identify
    )

    private fun entry(uid: String) = SavedTag(
        label = "Card", notes = "", family = TagFamily.MIFARE_CLASSIC, frequency = TagFrequency.HF_13_56,
        title = "MIFARE Classic 1K", summaryBadge = "UID $uid", uidOrId = uid, mifareSizeFlag = "--1k",
        dumpFile = "hf-mf-$uid-dump.bin"
    )

    @Test fun aWriteIsRememberedPastOtherCardsAndAnEmptyScreen() = ui.runOnIdle {
        model.controller.workflow = dumped("04A1B2C3")
        model.ingestPhoneNfcOpResult(
            PhoneNfcOpResult(ok = false, headline = "", logText = "", scan = scan("11223344")),
            phoneWrite("hf-mf-04A1B2C3-dump.bin")
        )
        model.loadSavedTagIntoWorkflow(entry("55667788"))
        assertFalse(model.workflow.writtenSinceDump)
        model.loadSavedTagIntoWorkflow(entry("04A1B2C3"))
        assertTrue(model.workflow.writtenSinceDump)
        // as after a restart: nothing on screen, only what the phone kept
        model.controller.workflow = WorkflowContext()
        model.loadSavedTagIntoWorkflow(entry("04A1B2C3"))
        assertTrue(model.workflow.writtenSinceDump)
    }

    @Test fun aRetryHeldToAnotherCardIsNotTheReadThatWasAgreedTo() = ui.runOnIdle {
        model.controller.workflow = dumped("04A1B2C3").copy(writtenSinceDump = true)
        val copy = vault("hf-mf-04A1B2C3-phone-dump.bin").apply { writeBytes(ByteArray(1024)) }
        fun read(askedUid: String?) = model.ingestPhoneNfcOpResult(
            PhoneNfcOpResult(ok = true, headline = "Read", logText = "", scan = scan("04A1B2C3"), savedDumpFile = copy),
            PhoneNfcTask.DumpMifareClassic(null, askedUid = askedUid)
        )
        // agreed to for another card, then held to the copy
        val note = read("99999999")
        assertTrue(note.orEmpty(), note.orEmpty().startsWith("This may be your copy"))
        assertEquals("hf-mf-04A1B2C3-dump.bin", model.workflow.lastHfDump?.dumpFile)
        assertNull(read("04A1B2C3"))
        assertEquals(copy.name, model.workflow.lastHfDump?.dumpFile)
    }

    @Test fun aResumeHeldToAnotherCardDoesNotTakeTheSavedOnesPlace() = ui.runOnIdle {
        val partial = "hf-mf-04A1B2C3-phone-partial.bin"
        val start = dumped("04A1B2C3")
        model.controller.workflow = start.copy(lastHfDump = start.lastHfDump?.copy(dumpFile = partial))
        val other = vault("hf-mf-55667788-phone-dump.bin").apply { writeBytes(ByteArray(1024)) }
        val state = PartialMfcDumpState(
            uidCompact = "04A1B2C3", sectorCount = 16, dumpBytes = ByteArray(1024), keyBin = ByteArray(192),
            foundKeyAHex = List(16) { null }, foundKeyBHex = List(16) { null },
            completedSectors = BooleanArray(16).also { it[0] = true }, discoveredKeys = emptySet(),
            unknown = (64 until 1024).toSet()
        )
        val note = model.ingestPhoneNfcOpResult(
            PhoneNfcOpResult(ok = true, headline = "Read", logText = "", scan = scan("55667788"), savedDumpFile = other),
            PhoneNfcTask.DumpMifareClassic(null, resumeState = state)
        )
        assertTrue(note.orEmpty(), note.orEmpty().startsWith("This is not the card being resumed"))
        assertEquals(partial, model.workflow.lastHfDump?.dumpFile)
    }

    @Test fun savingAPhoneScanOfAKnownCardKeepsItsName() = ui.runOnIdle {
        model.savedTags.toList().forEach { model.deleteSavedTag(it.id) }
        model.controller.workflow = WorkflowContext()
        model.savePhoneScanToWallet(scan("04A1B2C3"), "Office badge")
        model.savePhoneScanToWallet(scan("04A1B2C3"), "MIFARE Classic 1K (04A1B2C3)")
        assertEquals(listOf("Office badge"), model.visibleSavedTags.map { it.label })
    }

    @Test fun aKeyFileImportedAsAKeyListSaysWhereItWent() = ui.runOnIdle {
        model.importingKeys = true
        val saved = model.importWorkspaceFile("hf-mf-04A1B2C3-key.bin", ByteArray(192))
        assertNotNull(saved)
        assertTrue(model.vaultNotice.orEmpty(), model.vaultNotice.orEmpty().contains("under Workspace Files"))
    }

    @Test fun aKnownDumpInAFolderOfItsOwnKeepsThatFolder() = ui.runOnIdle {
        // one of the same name stands in the app's folder, which is not the one offered
        val start = dumped("04A1B2C3").copy(lastDumpFile = null)
        model.controller.workflow = start
        val own = File(Pm3Resources.pm3Dir(ui.activity), "mine").apply { mkdirs() }
        val dump = File(own, "hf-mf-04A1B2C3-dump.bin").apply { writeBytes(ByteArray(1024)) }
        model.loadKnownVaultDump(KnownVaultCard("04A1B2C3", dump, null))
        assertEquals(dump.absolutePath, model.workflow.lastHfDump?.dumpFile)
        assertEquals(dump, model.vaultPath(model.workflow.lastDumpFile!!))
    }

    @Test fun reloadingTheSavedCardFromTheWalletDoesNotForgetTheWrite() = ui.runOnIdle {
        model.controller.workflow = dumped("04A1B2C3").copy(writtenSinceDump = true)
        model.loadSavedTagIntoWorkflow(entry("04A1B2C3"))
        assertTrue(model.workflow.writtenSinceDump)
        // another card is a fresh start
        model.loadSavedTagIntoWorkflow(entry("55667788"))
        assertFalse(model.workflow.writtenSinceDump)
    }

    @Test fun aClosedVerifySheetDoesNotJudgeALaterRead() = ui.runOnIdle {
        openPhoneVerify()
        model.activePhoneNfcTask = null
        model.activePhoneNfcTask = PhoneNfcTask.Identify
        phoneRead("55667788")
        assertNull(model.workflow.verify)
    }

    @Test fun aRetryInTheVerifySheetStillChecksTheCopy() = ui.runOnIdle {
        openPhoneVerify()
        model.phoneNfcSheet!!.restart(PhoneNfcTask.Identify)
        phoneRead("55667788")
        assertNotNull(model.workflow.verify)
    }

    @Test fun aPhoneScanDuringACommandDoesNotChangeItsCard() = ui.runOnIdle {
        model.controller.workflow = dumped("04A1B2C3")
        model.controller.progress = "Running hf mf autopwn…"
        model.controller.activeCommandLabel = "hf mf autopwn"
        model.ingestPhoneNfcOpResult(
            PhoneNfcOpResult(ok = true, headline = "Read", logText = "[+] read\n", scan = scan("11223344"))
        )
        assertEquals("04A1B2C3", model.workflow.detectedTag?.uidOrId)
    }

    @Test fun aDeletedDumpIsNoLongerOffered() {
        ui.runOnIdle { model.controller.workflow = dumped("04A1B2C3") }
        val file = vault("hf-mf-04A1B2C3-dump.bin")
        ui.runOnIdle {
            model.deleteWorkspaceEntry(
                WorkspaceEntry(file.name, file.name, file, false, file.length(), file.lastModified())
            )
        }
        ui.waitUntil(5000) { model.workflow.lastDumpFile == null }
        assertNull(model.workflow.lastHfDump)
    }

    @Test fun openingAMissingDumpSaysSo() = ui.runOnIdle {
        model.openVaultFile(vault("gone.bin"))
        assertTrue(model.notice?.text.orEmpty().contains("gone.bin"))
    }

    @Test fun stopIsAnsweredInTheGuidedConsole() {
        ui.runOnIdle {
            model.controller.activeDeviceLabel = "PM3_RDV4.0"
            model.controller.transport = TransportKind.USB_OTG
            model.controller.progress = "Running hf mf autopwn…"
            model.controller.activeCommandLabel = "hf mf autopwn"
            model.cancel()
        }
        ui.runOnIdle { assertTrue(model.guidedLines.any { "Stop" in it.styled.text }) }
    }

    @Test fun theIntroOffersThePhoneScanToAPhoneWithNfc() {
        ui.runOnIdle {
            shadowOf(ui.activity.packageManager).setSystemFeature(PackageManager.FEATURE_NFC, true)
        }
        ui.activityRule.scenario.recreate()
        ui.onNodeWithText("Tap Scan with Phone NFC above", substring = true).performScrollTo().assertExists()
    }

    // Robolectric's phone has no NFC: the phone scan above is off, so the intro does not send anyone to it
    @Test fun theIntroNamesTheButtonThatIsThere() {
        ui.onNodeWithText("Connect a Proxmark, then tap Scan Tag (Auto)", substring = true).performScrollTo().assertExists()
        assertTrue(ui.onAllNodesWithText("Tap Scan with Phone NFC", substring = true).fetchSemanticsNodes().isEmpty())
    }
}
