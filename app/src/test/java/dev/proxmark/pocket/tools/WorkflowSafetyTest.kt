package dev.proxmark.pocket.tools

import dev.proxmark.pocket.PhoneNfcScanResult
import dev.proxmark.pocket.PhoneNfcScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    // ---- while a dump waits to be copied, nothing that would take its place is pushed

    private fun assertAsksBeforeReading(ctx: WorkflowContext, vararg ids: String, connected: Boolean = true) {
        val steps = ctx.nextSteps(connected)
        for (id in ids) {
            val step = steps.single { it.id == id }
            assertTrue("$id is highlighted", !step.isPrimary)
            assertTrue("$id does not ask", step.isDestructive && step.warning.orEmpty().contains("replaces"))
            assertEquals("Read This Card", step.writeLabel)
        }
    }

    @Test fun aMagicBlankThatDoesNotFitIsNotDumpedByTheHighlightedButton() {
        val saved = artifact("04A1B2C3D4E5F6")
        for (magic in listOf(MagicCardType.GEN1A, MagicCardType.GEN2_CUID)) {
            val ctx = WorkflowContext(detectedTag = tag(uid = "11223344", magic = magic), lastHfDump = saved)
            assertEquals("mf_blank_check", ctx.nextSteps().single { it.isPrimary }.id)
            assertAsksBeforeReading(ctx, "mf_step1_autopwn")
            if (magic == MagicCardType.GEN1A) assertAsksBeforeReading(ctx, "mf_step1_csave")
        }
    }

    @Test fun aBlankNtagDoesNotHighlightReadingItself() {
        val ctx = WorkflowContext(
            detectedTag = tag(TagFamily.NTAG_ULTRALIGHT, "04112233445566"),
            lastHfDump = artifact("04AABBCCDDEEFF", TagFamily.NTAG_ULTRALIGHT)
        )
        assertTrue(ctx.nextSteps().none { it.isPrimary })
        assertAsksBeforeReading(ctx, "mfu_dump")
        assertTrue(ctx.nextSteps().any { it.id == "mfu_write_pending" })
    }

    @Test fun aPhoneDoesNotHighlightReadingTheBlankEither() {
        for (family in listOf(TagFamily.MIFARE_CLASSIC, TagFamily.NTAG_ULTRALIGHT)) {
            val ctx = WorkflowContext(detectedTag = tag(family, "11223344"), lastHfDump = artifact("DEADBEEF", family))
            val dump = ctx.nextSteps(connected = false).single { it.id.endsWith("_dump") }
            assertTrue(!dump.isPrimary && dump.subtitle.contains("replaces"))
        }
    }

    private fun scanThatDumps(uid: String = "DEADBEEF") =
        fixture("hf/search-mfc1k") + "\n[+] Saved 1024 bytes to binary file `hf-mf-$uid-dump-001.bin`"

    // a copy answers with the ID of its original: a partial one must not become the card to copy unasked
    @Test fun afterAWriteACardWithTheSavedIdIsNotReadUnasked() {
        // a write started from the original's own steps, which fails: the card may now hold half of it
        val original = WorkflowContext(
            detectedTag = tag(), lastHfDump = artifact("DEADBEEF"), lastDumpFile = "hf-mf-DEADBEEF-dump.bin"
        )
        val failed = ingest(original, "hf mf restore -f hf-mf-DEADBEEF-dump.bin", "[=]   0 |  000 | ( fail )")
        assertTrue(failed.writtenSinceDump)
        val rescanned = ingest(failed, "auto", scanThatDumps())
        assertEquals("hf-mf-DEADBEEF-dump.bin", rescanned.lastHfDump?.dumpFile)

        // and on the scan after that one, whatever was shown in between
        val again = ingest(ingest(rescanned, "hf search", fixture("hf/search-mfc1k")), "auto", scanThatDumps())
        assertEquals("hf-mf-DEADBEEF-dump.bin", again.lastHfDump?.dumpFile)

        val blankThenCopy = WorkflowContext(
            detectedTag = tag(uid = "11223344"), lastHfDump = artifact("DEADBEEF"), writtenSinceDump = true
        )
        val copy = ingest(blankThenCopy, "auto", scanThatDumps())
        assertNull(copy.lastDumpFile)
        assertAsksBeforeReading(copy, "mf_step1_autopwn")
    }

    // however the dump was asked for: a tile, a typed command, a script or a phone read
    @Test fun afterAWriteNothingButAConfirmedReadReplacesTheSavedDumpWithOneOfItsId() {
        val copy = WorkflowContext(detectedTag = tag(), lastHfDump = artifact("DEADBEEF"), writtenSinceDump = true)
        for (command in listOf("hf mf autopwn", "hf mf dump", "hf mf csave", "script run hf_mf_dump_luxeo")) {
            val after = ingest(copy, command, "[+] Saved 1024 bytes to binary file `hf-mf-DEADBEEF-dump-001.bin`")
            assertEquals(command, "hf-mf-DEADBEEF-dump.bin", after.lastHfDump?.dumpFile)
        }
        val confirmed = TagWorkflowEngine.ingest(
            copy, "hf mf autopwn", "[+] Saved 1024 bytes to binary file `hf-mf-DEADBEEF-dump-001.bin`", asked = true
        )
        assertEquals("hf-mf-DEADBEEF-dump-001.bin", confirmed.lastHfDump?.dumpFile)

        val tapped = TagWorkflowEngine.adoptPhoneDump(copy, "hf-mf-DEADBEEF-phone-dump.bin", null)
        assertEquals(copy, tapped)
        assertEquals("hf-mf-DEADBEEF-phone-dump.bin",
            TagWorkflowEngine.adoptPhoneDump(copy, "hf-mf-DEADBEEF-phone-dump.bin", null, asked = true).lastHfDump?.dumpFile)
    }

    @Test fun theNoteIsSaidOnlyWhenTheDumpWasReallyLeftAside() {
        val copy = WorkflowContext(detectedTag = tag(), lastHfDump = artifact("DEADBEEF"), writtenSinceDump = true)
        val spare = saved("spare.bin")
        val left = ingest(copy, "hf mf dump -f spare", spare)
        assertNotNull(TagWorkflowEngine.keptNote(copy, left, "hf mf dump -f spare", spare))
        // another card's dump does become the card to copy
        val other = copy.copy(detectedTag = tag(uid = "11223344"))
        val taken = ingest(other, "hf mf dump -f spare", spare)
        assertEquals("spare.bin", taken.lastHfDump?.dumpFile)
        assertNull(TagWorkflowEngine.keptNote(other, taken, "hf mf dump -f spare", spare))
    }

    @Test fun whatCanChangeACardIsRemembered() {
        for (command in listOf("hf mf restore --1k -f a", "hf mf cload -f a", "hf mf gsetblk --blk 1 -d 00",
            "hf mfu setuid -u 04112233445566", "hf mf personalize -u", "script run hf_mf_format", "hf mf info; hf mf wipe",
            // typed short, scripts not named after the card, and NDEF writes
            "hf mf wrb --blk 1", "hf mf rest -f a", "script run mfc_hammerlite", "nfc mf cwrite -d 00",
            // as the Scripts page runs them, and as the client takes them shortened
            "script run /data/user/0/app/files/luascripts/mfc_hammerlite.lua",
            "script run /data/user/0/app/files/luascripts/hf_mf_format.lua -n 1", "sc r mfc_hammerlite",
            "hf mf gdmsetu -u 11223344", "hf mfu otpt -p 00",
            // one the app knows nothing about, as an imported one is
            "script run /data/user/0/app/files/pm3-home/.proxmark3/cmdscripts/clone_badge.cmd",
            // the user's own counts whatever it is called, and so does a tool
            "script run /data/user/0/app/files/pm3-home/.proxmark3/luascripts/data_mine.lua",
            "script run ../tools/pm3_online_check.py",
            "script run /data/user/0/app/files/pm3/share/pyscripts/des_talk.py",
            "script run /data/user/0/app/files/pm3/share/pyscripts/ws_console.py", "script run dc34",
            // a shell line that starts a client of its own gets the reader
            "!pm3 -c \"hf mf wrbl --blk 1 -d 00\"", "!bash \$PM3_SHARE_DIR/tools/pm3-clone.sh",
            "!/opt/proxmark3 -c 'hf mf wipe'")) {
            assertTrue(command, TagWorkflowEngine.mayChangeCard(command))
        }
        for (command in listOf("hf mf info", "hf search", "auto", "hf mf autopwn", "lf t55xx write -b 1 -d 00",
            "script run lf_em4x05_dump", "hf mf restore -h", "hf mf rdbl --blk 0", "hf mf gview", "hf 15 rdbl --blk 0",
            "script run data_mf_bin2eml",
            "script run /data/user/0/app/files/luascripts/data_mf_bin2eml.lua -i a",
            "script run /data/user/0/app/files/luascripts/lf_t55xx_reset.lua", "script run fm11rf08s_full",
            "script run /data/user/0/app/files/luascripts/hf_mf_dump_luxeo.lua", "sc r lf_em4x05_dump",
            "script run /data/user/0/app/files/pyscripts/read_t-union.py", "hf mf mad", "hf mf chk", "hf mfu info",
            "script run /data/user/0/app/files/pm3/share/luascripts/data_mf_bin2eml.lua", "!ls -l",
            "!cat pm3-notes.txt", "!pm3 -h")) {
            assertFalse(command, TagWorkflowEngine.mayChangeCard(command))
        }
    }

    @Test fun rescanningTheOriginalBeforeAnyWriteTakesTheFreshRead() {
        val missed = WorkflowContext(lastHfDump = artifact("DEADBEEF"), scanMissed = true)
        val after = ingest(missed, "auto", scanThatDumps())
        assertEquals("hf-mf-DEADBEEF-dump-001.bin", after.lastHfDump?.dumpFile)
        // nothing to lose, so nothing asks
        val shown = WorkflowContext(detectedTag = tag(), lastHfDump = artifact("DEADBEEF"))
        assertTrue(shown.nextSteps().single { it.id == "mf_step1_autopwn" }.let { it.isPrimary && !it.isDestructive })
    }

    @Test fun aPartReadByPhoneDoesNotPushTheWholeSavedCardOut() {
        // on a blank, and on the saved card itself: nothing changes, so what is written next is still whole
        for (uid in listOf("11223344", "DEADBEEF")) {
            val ctx = WorkflowContext(detectedTag = tag(uid = uid), lastHfDump = artifact("DEADBEEF"))
            assertEquals(ctx, TagWorkflowEngine.adoptPhoneDump(ctx, "hf-mf-$uid-phone-partial.json", "k.bin"))
        }
        // a whole read of another card was asked for, and becomes the card to copy
        val blank = WorkflowContext(detectedTag = tag(uid = "11223344"), lastHfDump = artifact("DEADBEEF"))
        val whole = TagWorkflowEngine.adoptPhoneDump(blank, "hf-mf-11223344-phone-dump.bin", null)
        assertEquals("hf-mf-11223344-phone-dump.bin", whole.lastHfDump?.dumpFile)
        // as does a part read when there is nothing to lose
        val first = WorkflowContext(detectedTag = tag(uid = "11223344"))
        assertEquals("hf-mf-11223344-phone-partial.json",
            TagWorkflowEngine.adoptPhoneDump(first, "hf-mf-11223344-phone-partial.json", null).lastHfDump?.dumpFile)
        // and a part read of a card that is not copied this way is still that card's dump
        val vicinity = WorkflowContext(detectedTag = tag(TagFamily.ISO15693, "E004010012345678"), lastHfDump = artifact("DEADBEEF"))
        val read = TagWorkflowEngine.adoptPhoneDump(vicinity, "hf-15-E004010012345678-phone-partial.json", null)
        assertEquals("hf-15-E004010012345678-phone-partial.json", read.lastDumpFile)
        assertEquals("hf-mf-DEADBEEF-dump.bin", read.lastHfDump?.dumpFile)
    }

    @Test fun anotherPhoneReadDoesNotForgetThatTheSavedCardIsEv1() {
        val ctx = WorkflowContext(detectedTag = tag(uid = "11223344"), lastHfDump = artifact("DEADBEEF"),
            ev1Dump = "hf-mf-DEADBEEF-dump.bin")
        val other = WorkflowContext(detectedTag = tag(TagFamily.ISO15693, "E004010012345678"),
            lastHfDump = artifact("DEADBEEF"), ev1Dump = "hf-mf-DEADBEEF-dump.bin")
        assertEquals("hf-mf-DEADBEEF-dump.bin", TagWorkflowEngine.adoptPhoneDump(other, "hf-15-x-phone-dump.json", null).ev1Dump)
        assertEquals("hf-mf-11223344-phone-dump.bin",
            TagWorkflowEngine.adoptPhoneDump(ctx, "hf-mf-11223344-phone-dump.bin", null, ev1 = true).ev1Dump)
    }

    @Test fun aPhoneReadThatTakesTheSavedCardsPlaceAsks() {
        for (family in listOf(TagFamily.MIFARE_CLASSIC, TagFamily.NTAG_ULTRALIGHT)) {
            val ctx = WorkflowContext(detectedTag = tag(family, "11223344"), lastHfDump = artifact("DEADBEEF", family))
            val dump = ctx.nextSteps(connected = false).single { it.id.endsWith("_dump") }
            assertTrue(dump.asksFirst && dump.writeLabel == "Read This Card")
        }
    }

    @Test fun aPhoneWithoutNfcCanStillOpenASavedDumpOfAnyCard() {
        val ctx = WorkflowContext(detectedTag = tag(TagFamily.LTO, "AABBCCDDEE"), lastDumpFile = "hf-lto-AABBCCDDEE.bin")
        val steps = ctx.nextSteps(connected = false, hasNfc = false)
        assertTrue(steps.any { it.phoneNfcKind == PhoneNfcStepKind.OPEN_VAULT_DUMP })
    }

    @Test fun afterAWriteTheCardIsNotOfferedASecondCheckThatForgetsIt() {
        val ctx = WorkflowContext(
            detectedTag = tag(uid = "11223344", magic = MagicCardType.GEN2_CUID), lastHfDump = artifact("DEADBEEF"),
            lastWriteSucceeded = true, expected = tag()
        )
        assertTrue(ctx.nextSteps().none { it.id == "mf_step1_info" })
    }

    @Test fun aPhoneWithoutNfcIsOfferedNoPhoneRadioStep() {
        val ctx = WorkflowContext(detectedTag = tag(), lastDumpFile = "hf-mf-DEADBEEF-dump.bin",
            lastHfDump = artifact("DEADBEEF"))
        for (connected in listOf(true, false)) {
            val steps = ctx.nextSteps(connected, hasNfc = false)
            assertTrue(steps.isNotEmpty())
            assertTrue(steps.none { it.phoneNfcKind != null && it.phoneNfcKind != PhoneNfcStepKind.OPEN_VAULT_DUMP })
        }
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
