package dev.proxmark.pocket.tools

import dev.proxmark.pocket.PhoneNfcScanResult
import dev.proxmark.pocket.PhoneNfcScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Nothing the guided steps push can land on the wrong card, or be taken for a check that did not happen. */
class WorkflowSafetyTest {
    @get:Rule val temp = TemporaryFolder()

    private fun fixture(path: String): String =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("pm3/$path.txt")) { path }.bufferedReader().readText()

    private fun ingest(ctx: WorkflowContext, command: String, output: String) =
        TagWorkflowEngine.ingest(ctx, command, output, 0)

    private fun scan(command: String, path: String, ctx: WorkflowContext = WorkflowContext()) =
        ingest(ctx, command, fixture(path))

    private fun saved(path: String) = "[+] Saved 1024 bytes to binary file `$path`"

    private fun tag(
        family: TagFamily = TagFamily.MIFARE_CLASSIC, uid: String = "DEADBEEF", magic: MagicCardType? = null,
        frequency: TagFrequency = TagFrequency.HF_13_56
    ) = DetectedTag(family, frequency, family.label, "UID $uid", uid, magicType = magic, mifareSizeFlag = "--1k")

    private fun artifact(uid: String, family: TagFamily = TagFamily.MIFARE_CLASSIC) =
        HfDumpArtifact(family, family.label, uid, "hf-mf-$uid-dump.bin", "hf-mf-$uid-key.bin", "--1k")

    private fun primaryWrites(ctx: WorkflowContext, connected: Boolean = true) =
        ctx.nextSteps(connected).filter { it.isPrimary && it.isDestructive }.map { it.command }

    // ---- a scan that finds nothing

    @Test fun aScanThatFindsNothingStopsShowingTheLastCard() {
        val shown = scan("hf search", "hf/search-mfc1k")
        for ((command, output) in listOf(
            "hf search" to fixture("hf/search-none"),
            "lf search" to "[-] No known 125/134 kHz tags found!",
            "auto" to "[!] No known/supported 13.56 MHz tags found\n[=] Failed both LF / HF SEARCH,",
            "hf mf info" to "[!] iso14443a card select failed"
        )) {
            val after = ingest(shown, command, output)
            assertNull(command, after.detectedTag)
            assertTrue(command, after.nextSteps().none { it.isDestructive })
        }
    }

    @Test fun whatDoesNotReadTheAntennaKeepsTheCard() {
        val shown = scan("hf search", "hf/search-mfc1k")
        for (command in listOf("hf mf view -f x.bin", "lf search -1", "hw status")) {
            assertEquals(command, shown.detectedTag, ingest(shown, command, "[-] No data").detectedTag)
        }
    }

    // ---- which card is a blank

    @Test fun aSecondCardThatIsNotAMagicBlankIsNotPushedAWrite() {
        val ctx = WorkflowContext(detectedTag = tag(uid = "11223344"), lastHfDump = artifact("DEADBEEF"))
        assertEquals(emptyList<String>(), primaryWrites(ctx))
        // still offered, and says why it may be the wrong card
        val write = ctx.nextSteps().single { it.id == "mf_write_pending_gen2" }
        assertTrue(write.warning.orEmpty().contains("not recognised as a blank"))
        // the highlighted step only reads the card's details; dumping it would replace the dump, so it asks
        assertTrue(ctx.nextSteps().single { it.id == "mf_blank_check" }.isPrimary)
        assertTrue(ctx.nextSteps().single { it.id == "mf_step1_autopwn" }.isDestructive)
    }

    @Test fun afterAWriteToAnUnrecognisedBlankOnlyTheReadBackIsPushed() {
        val ctx = WorkflowContext(
            detectedTag = tag(uid = "11223344"), lastHfDump = artifact("DEADBEEF"),
            lastWriteSucceeded = true, expected = tag()
        )
        assertTrue(ctx.nextSteps().none { it.id == "mf_blank_check" })
    }

    // only a Proxmark5 runs autopwn from `auto`, so only it saves an EV1 dump of whatever it scans
    @Test fun scanningTheBlankKeepsTheWaitingCardsEv1Dump() {
        val waiting = WorkflowContext(
            detectedTag = tag(), lastHfDump = artifact("DEADBEEF"), lastDumpFile = "hf-mf-DEADBEEF-dump.bin",
            ev1Dump = "hf-mf-DEADBEEF-dump.bin"
        )
        val blank = fixture("hf/search-mfc1k").replace("DE AD BE EF", "11 22 33 44")
        val after = ingest(waiting, "auto", "$blank\n[+] Saved 1152 bytes to binary file `hf-mf-11223344-dump.bin`")
        assertEquals("11223344", after.detectedTag?.uidOrId)
        assertEquals("hf-mf-DEADBEEF-dump.bin", after.ev1Dump)
        assertEquals("hf-mf-DEADBEEF-dump.bin", after.lastHfDump?.dumpFile)
    }

    @Test fun aMagicBlankOfTheSameUidLengthIsStillOneTap() {
        val ctx = WorkflowContext(detectedTag = tag(uid = "11223344", magic = MagicCardType.GEN2_CUID), lastHfDump = artifact("DEADBEEF"))
        assertEquals(1, primaryWrites(ctx).size)
    }

    @Test fun aSevenByteCardIsNotPushedOntoAFourByteBlank() {
        val ctx = WorkflowContext(
            detectedTag = tag(uid = "11223344", magic = MagicCardType.GEN1A), lastHfDump = artifact("04112233445566")
        )
        assertEquals(emptyList<String>(), primaryWrites(ctx))
        assertTrue(ctx.nextSteps().single { it.id == "mf_write_pending_gen1a" }.warning.orEmpty().contains("7-byte"))
    }

    @Test fun aSecondNtagIsNotPushedAWrite() {
        val ctx = WorkflowContext(
            detectedTag = tag(TagFamily.NTAG_ULTRALIGHT, "04AABBCCDDEE11"),
            lastHfDump = artifact("04112233445566", TagFamily.NTAG_ULTRALIGHT)
        )
        assertEquals(emptyList<String>(), primaryWrites(ctx))
        assertEquals(emptyList<String>(), primaryWrites(ctx, connected = false))
    }

    // ---- swapped cards

    @Test fun autopwnOfASwappedCardIsSaidNotSilentlyDropped() {
        val shown = WorkflowContext(detectedTag = tag(uid = "DEADBEEF"))
        val after = ingest(shown, "hf mf autopwn --1k -f mfc_default_keys", saved("/d/hf-mf-11223344-dump.bin"))
        assertNull("the card shown is no longer the one on the antenna", after.detectedTag)
        assertNull(after.lastDumpFile)
        assertEquals("11223344", after.otherCardUid)
    }

    // ---- verifying

    private fun emWritten(): WorkflowContext {
        val source = scan("lf search", "lf/em410x")
        val blank = scan("lf t55xx detect", "lf/t55xx-detect", source)
        val write = blank.nextSteps().single { it.id == "t55_write_last_lf" }
        return ingest(blank, write.command, "[+] Done!\n[?] Hint: Try `lf em 410x reader` to verify")
    }

    @Test fun verifyingAT5577ReadsTheCredentialAndDoesNotOfferTheWriteAgain() {
        val written = emWritten()
        assertEquals("lf em 410x reader", written.nextSteps().first { it.id.startsWith("verify_write") }.command)
        assertEquals(emptyList<String>(), primaryWrites(written))
        val detected = scan("lf t55xx detect", "lf/t55xx-detect", written)
        assertEquals("lf em 410x reader", detected.nextSteps().first { it.id.startsWith("verify_write") }.command)
        assertEquals(emptyList<String>(), primaryWrites(detected))
    }

    @Test fun aReadBackIsComparedWithTheSource() {
        val written = emWritten()
        val source = written.lastCloneableLfTag!!

        val same = scan("lf em 410x reader", "lf/em410x", written)
        assertEquals(VerifyOutcome.MATCH, same.verify?.outcome)
        assertEquals(emptyList<String>(), primaryWrites(same))

        val other = ingest(written, "lf em 410x reader", "[+] EM 410x ID 0102030405")
        assertEquals(VerifyOutcome.MISMATCH, other.verify?.outcome)
        assertEquals("the source is still the card that was copied", source.uidOrId, other.lastCloneableLfTag?.uidOrId)

        val nothing = ingest(written, "lf em 410x reader", "")
        assertEquals(VerifyOutcome.NOTHING_READ, nothing.verify?.outcome)
        assertNull(nothing.detectedTag)
        assertTrue(nothing.nextSteps().any { it.command == "lf em 410x reader" && it.isPrimary })
    }

    // ---- follow-ups

    @Test fun dumpsOfOtherFamiliesHaveANextStep() {
        for ((family, view) in listOf(
            TagFamily.ISO15693 to "hf 15 view", TagFamily.ICLASS to "hf iclass view",
            TagFamily.LEGIC to "hf legic view", TagFamily.TOPAZ to "hf topaz view"
        )) {
            val ctx = WorkflowContext(detectedTag = tag(family, "E011223344556677"), lastDumpFile = "a.bin")
            assertTrue(view, ctx.nextSteps().any { it.command == "$view -f a.bin" && it.isPrimary })
        }
    }

    @Test fun anUnreadT55xxSuggestsReadingAgainNotTryingPasswords() {
        val ctx = ingest(WorkflowContext(), "lf t55xx detect", "[!] Could not detect modulation automatically. Try setting it manually")
        val steps = ctx.nextSteps()
        assertEquals("lf t55xx detect", steps.single { it.isPrimary }.command)
        assertTrue(steps.any { it.id == "t55_chk_pwd" })
    }

    @Test fun nexWatchCanBeClonedAndSimulated() {
        val steps = scan("lf search", "lf/nexwatch").nextSteps()
        assertTrue(steps.any { it.command.startsWith("lf nexwatch clone -r ") })
        assertTrue(steps.any { it.command.startsWith("lf nexwatch sim -r ") })
    }

    @Test fun aPaxtonIsNotWrittenToAT5577() {
        val paxton = tag(TagFamily.PAXTON, "1234", frequency = TagFrequency.LF_125)
            .copy(cloneCommand = "lf paxton clone --id 1234", cloneTarget = "Hitag2")
        val ctx = scan("lf t55xx detect", "lf/t55xx-detect", WorkflowContext(lastCloneableLfTag = paxton))
        assertTrue(ctx.nextSteps().none { it.command.startsWith("lf paxton") })
    }

    @Test fun simulatingASmartcardDoesNotPretendToBeAClassic() {
        val card = tag(TagFamily.ISO14443A_OTHER).copy(fields = listOf("SAK" to "20"))
        val sim = WorkflowContext(detectedTag = card).nextSteps().single { it.id == "hf14a_sim_uid" }
        assertEquals("hf 14a sim -t 4 --uid DEADBEEF", sim.command)
    }

    // ---- phone NFC

    private fun phoneScan(sak: String?, techs: List<String>) = PhoneNfcScanResult(
        "01 02 03 04 05 06 07 08", "0102030405060708", null, sak, techs,
        PhoneNfcScanner.inferCardType(sak, techs, null, null), null
    )

    private fun tap(scan: PhoneNfcScanResult) =
        TagWorkflowEngine.ingest(WorkflowContext(), "hf 14a info", PhoneNfcScanner.toSyntheticScanOutput(scan))

    @Test fun aBankCardOnThePhoneIsNotCalledDesfire() {
        val tag = tap(phoneScan("20", listOf("IsoDep", "NfcA"))).detectedTag!!
        assertFalse(tag.title, "DESFire" in tag.title)
        assertEquals(TagFamily.ISO14443A_OTHER, tag.family)
    }

    @Test fun aFeliCaTapExplainsWhatNext() {
        assertTrue(tap(phoneScan(null, listOf("NfcF"))).nextSteps(connected = false).isNotEmpty())
    }

    // ---- autopwn stages

    private fun hud(vararg lines: String) = lines.fold(AutopwnHudParser.initial("hf mf autopwn"), AutopwnHudParser::ingest)

    @Test fun theVerboseKnownSectorLineIsNotTheDump() {
        assertFalse("Dumping" in hud("[=] Known sector... 0\n").stageLabel)
    }

    @Test fun aHardnestedDictionaryHitStaysHardnested() {
        val state = hud(
            "[=] using 8 threads and AVX2 SIMD\n",
            "[+] Target block    4 key type A -- found valid key [ FFFFFFFFFFFF ] ( dictionary )\n"
        )
        assertTrue(state.stageLabel, "Hardnested" in state.stageLabel)
    }

    // ---- keyring

    @Test fun aKeyAddedToTheSmartKeyringSurvivesARebuild() {
        SmartKeyring.clearCacheForTest()
        val pm3 = temp.newFolder()
        val built = SmartKeyring.buildSmartDictionary(pm3)
        built.file.appendText("123456789ABC\n")
        SmartKeyring.clearCacheForTest()
        assertTrue("123456789ABC" in SmartKeyring.buildSmartDictionary(pm3).file.readText())
    }
}
