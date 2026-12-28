package dev.proxmark.pocket.passport

import android.os.Looper
import dev.proxmark.pocket.HostPm3Launcher
import dev.proxmark.pocket.Pm3ForegroundService
import dev.proxmark.pocket.PocketModel
import dev.proxmark.pocket.awaitOnMain
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.ProcessPm3Engine
import dev.proxmark.pocket.screens.passportReader
import dev.proxmark.pocket.transport.TransportKind
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PassportTest {
    private lateinit var root: File
    private lateinit var launcher: HostPm3Launcher

    @Before fun setUp() {
        root = Files.createTempDirectory("passport-test-").toFile()
        launcher = HostPm3Launcher(root)
    }

    @After fun tearDown() {
        root.deleteRecursively()
    }

    private fun client() {
        assumeTrue(launcher.unavailableReason, launcher.unavailableReason == null)
        launcher.prepare()
    }

    /** Every file below the client's home and workspace that holds [needle]. */
    private fun filesHolding(needle: String, vararg except: File): List<File> = launcher.homeDir.walkTopDown()
        .filter { file -> file.isFile && except.none { file.path.startsWith(it.path) } }
        .filter { needle in it.readText(Charsets.ISO_8859_1) }.toList()

    @Test fun specimenMrzAndItsCheckDigits() {
        val mrz = requireNotNull(Mrz.parse(listOf(SyntheticPassport.LINE1, SyntheticPassport.LINE2)))
        assertEquals("TD3", mrz.kind)
        assertEquals("ERIKSSON", mrz.surname)
        assertEquals("ANNA MARIA", mrz.givenNames)
        assertEquals("L898902C3", mrz.documentNumber.value)
        assertTrue(mrz.failedChecks.isEmpty())
        assertEquals("12 AUG 1974", mrz.birthText)
        assertEquals("15 APR 2012", mrz.expiryText)
        assertTrue(mrz.expired(20260101))
        assertFalse(mrz.expired(20120101))
        val wrong = SyntheticPassport.LINE2.replaceRange(13, 19, "750812")
        assertEquals(listOf("date of birth", "composite"), Mrz.parse(listOf(SyntheticPassport.LINE1, wrong))!!.failedChecks)
        val card = requireNotNull(
            Mrz.parse(listOf("I<UTOD231458907<<<<<<<<<<<<<<<", "7408122F1204159UTO<<<<<<<<<<<6", "ERIKSSON<<ANNA<MARIA<<<<<<<<<<"))
        )
        assertEquals("TD1" to "D23145890", card.kind to card.documentNumber.value)
        assertTrue(card.failedChecks.isEmpty())
        assertEquals("Mrz(TD3)", mrz.toString())
    }

    @Test fun longDocumentNumbersDoNotLeaveTheirTailInTheOptionalData() {
        val dates = "7408122F1204159UTO<<<<<<<<<<<6"
        val names = "ERIKSSON<<ANNA<MARIA<<<<<<<<<<"
        val card = requireNotNull(Mrz.parse(listOf("I<UTOD23145890<7349<<<<<<<<<<<", dates, names)))
        assertEquals("D23145890734", card.documentNumber.value)
        assertEquals(true, card.documentNumber.ok)
        assertEquals("", card.optionalData.value)
        val other = requireNotNull(Mrz.parse(listOf("I<UTOD23145890<7349<XY1<<<<<<<", dates, names)))
        assertEquals("D23145890734" to "XY1", other.documentNumber.value to other.optionalData.value)
        assertEquals(true, other.documentNumber.ok)
        // the two line card format continues a long number the same way
        val td2 = requireNotNull(Mrz.parse(listOf("I<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<", "D23145890<UTO7408122F12041597349<<<8")))
        assertEquals("D23145890734" to "", td2.documentNumber.value to td2.optionalData.value)
        assertEquals(true, td2.documentNumber.ok)
    }

    @Test fun ocrTextIsRepairedByFieldAndAcceptedOnlyWithValidCheckDigits() {
        val noisy = "PASSPORT\nP<UT0ERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<\n" + SyntheticPassport.LINE2.replace("7408122", "74O8I22")
        val read = MrzText.read(noisy)
        assertEquals("L898902C3", read.mrz?.documentNumber?.value)
        assertFalse(read.line2Only)
        assertTrue(MrzText.read(SyntheticPassport.LINE2).line2Only)
        assertNull(MrzText.read(SyntheticPassport.LINE2.replace("L898902C3", "L898902C4")).mrz)
        assertNull(MrzText.read("nothing here").mrz)
    }

    @Test fun onlyCompleteWellFormedKeysReachACommand() {
        val key = PassportKey("L898902C3", "740812", "120415")
        assertNull(key.problem())
        assertEquals("-n L898902C3 -d 740812 -e 120415", key.arguments())
        assertEquals("--can 123456 --pace", PassportKey(can = "123456", mode = AuthMode.PACE).arguments())
        assertEquals("-m ${SyntheticPassport.LINE2} --bac", PassportKey(line2 = SyntheticPassport.LINE2, mode = AuthMode.BAC).arguments())
        assertNotNull(PassportKey("L898902C3", "740812").problem())
        assertNotNull(PassportKey("L898902C3", "741332", "120415").problem())
        assertNotNull(PassportKey("A; hw reset", "740812", "120415").problem())
        assertNotNull(PassportKey(can = "123456", documentNumber = "X").problem())
        assertNotNull(PassportKey(can = "123456", mode = AuthMode.BAC).problem())
        assertFalse(key.toString().contains("L898"))
        assertEquals("hf emrtd dump -n <redacted> -d <redacted> -e <redacted> --dir /x", redact("hf emrtd dump -n A1 -d 740812 -e 120415 --dir /x"))
    }

    @Test fun clientMessagesBecomeAdvice() {
        // lines as the client prints them
        val rejected = "[!!] PACE: step 4 (mutual authentication) failed (6300), the document rejected it"
        val counted = "[!!] PACE: wrong password, 2 attempt(s) left before the password is blocked"
        val fallBack = "[=] PACE failed, falling back to BAC"
        val noMrz = "[!!] This eMRTD enforces authentication, but you didn't supply MRZ data. Cannot proceed."
        val bac = "[=] External authentication with BAC successful"
        val read = "[=] Read EF_COM, len 24"
        fun title(vararg lines: String, can: Boolean = false) = PassportErrors.classify(lines.toList(), can)?.title

        assertEquals("BAC authentication failed", title("[!!] Couldn't do external authentication. Did you supply the correct MRZ info?"))
        // the BAC line is printed before the last check of the exchange
        assertEquals("BAC authentication failed", title(bac, "[!!] Challenge failed, rnd_ifd does not match."))
        assertEquals("No passport in the field", title("[!!] Couldn't select the MRTD application."))
        // a PACE attempt that BAC then made up for is no failure
        assertNull(title(rejected, fallBack, bac, read))
        assertNull(title("[!!] PACE: MSE:Set AT failed (6985 - ...)", fallBack, bac, read))

        // a rejected password is named for what was typed, whatever the fallback ran into
        assertEquals("Wrong CAN", title(rejected, fallBack, noMrz, can = true))
        assertEquals("Wrong CAN", title(counted, fallBack, noMrz, can = true))
        assertEquals("Wrong CAN", title(counted, fallBack, "[!!] Couldn't select the MRTD application.", can = true))
        assertEquals("The chip rejected the MRZ", title(counted, "[!!] PACE was forced, not falling back to BAC."))
        assertEquals("The chip rejected the MRZ", title(rejected, "[!!] PACE was forced, not falling back to BAC."))
        // a CAN and a chip that will not do PACE with it
        assertEquals("The CAN cannot open this chip", title("[=] Couldn't read EF_CardAccess, card does not support PACE", noMrz, can = true))
        assertEquals(
            "PACE algorithm rejected",
            title("[!!] PACE: the document rejected the algorithm we selected (6A80)", fallBack, noMrz, can = true)
        )
        assertEquals("Incomplete key", title(noMrz))

        // nor is what a way in ran into, when it was given up and another one got to the files
        val pace = "[=] Authentication with PACE successful ( AES-CBC-CMAC-256, NIST P-256 )"
        val givenUp = "[!!] Couldn't select the MRTD application over PACE."
        assertNull(title(pace, "[!!] Secure select got no response", givenUp, "[=] Retrying with AES-CBC-CMAC-192", pace, read))
        assertNull(title(pace, givenUp, fallBack, bac, read))
        assertNull(title("[!!] APDU: no APDU response", fallBack, bac, read))
        // what goes wrong after that still shows
        assertEquals("Lost the chip mid-read", title(read, "[!!] Secure select got no response"))
        assertEquals("The chip stopped answering", title(pace, givenUp, fallBack, bac, read, "[!!] APDU: no APDU response"))
    }

    @Test fun debugOutputNeverReachesTheLog() {
        // what `client.debug` adds to a read: the key and everything derived from it
        val printed = "[=] Read EF_COM, len 24\n[#] doc............... L898902C<3\n[#] kmrz.............. L898902C<369080619406236\n" +
            "[#] kseed............. 239AB9CB282DAF66231DC5A4DF6BFBAE\n[+] done\n"
        assertEquals("[=] Read EF_COM, len 24\n[+] done\n", redact(printed))
    }

    @Test fun syntheticDumpDecodes() {
        val record = PassportRecord.load(SyntheticPassport.write(File(root, "dump")))
        assertEquals("ERIKSSON", record.mrz?.surname)
        assertEquals("Utopia", countryName(record.mrz!!.issuingState))
        assertEquals("STOCKHOLM SWEDEN", record.placeOfBirth)
        assertEquals("STORGATAN 12, 11122 STOCKHOLM", record.personal["address"])
        assertEquals("19740812-1234" to "DG11", record.personalNumber to record.personalNumberSource)
        assertEquals("01 APR 2020", record.dateOfIssue)
        assertEquals("UTOPIA PASSPORT AGENCY", record.issuingAuthority)
        assertEquals("01.07", record.ldsVersion)
        assertEquals(listOf(1, 2, 3, 11, 12, 14), record.presentDgs)
        assertEquals(FileState.PROTECTED, record.file("EF_DG3")?.state)
        assertEquals("PACE ECDH, Generic Mapping, AES-CMAC-128 · BrainpoolP256r1 · v2", record.protocols.first())
        assertTrue(record.sod.available)
        assertEquals("SHA-256", record.sod.hashAlgorithm)
        assertEquals("sha256_rsa", record.sod.signatureAlgorithm)
        assertEquals("5A17C0DE", record.sod.signerSerial)
        assertTrue(record.sod.signerSubject, "Utopia Document Signer 01" in record.sod.signerSubject)
        assertEquals(listOf(1, 2, 11, 12, 14), record.sod.hashes.map { it.dg })
        assertTrue(record.sod.hashes.all { it.status == SodHash.MATCH })
    }

    @Test fun alteredAndTruncatedFilesAreReported() {
        val files = SyntheticPassport.files().toMutableMap()
        files["EF_DG11"] = files.getValue("EF_DG11").also { it[it.size - 1] = 'S'.code.toByte() }.copyOf()
        val dir = SyntheticPassport.write(File(root, "dump"), files)
        assertEquals(listOf(11), PassportRecord.load(dir).sod.hashes.filter { it.status == SodHash.MISMATCH }.map { it.dg })
        // no length, however wrong, may crash the reader
        for ((name, data) in files) {
            for (size in intArrayOf(1, 2, 3, 5, data.size / 3, data.size - 1)) {
                File(dir, "$name.bin").writeBytes(data.copyOf(minOf(size, data.size)))
                PassportRecord.load(dir)
            }
            File(dir, "$name.bin").writeBytes(data)
        }
        assertTrue(PassportRecord.load(File(root, "nothing")).isEmpty)
    }

    @Test fun anOddDigestListInEfSodStillOpensTheDump() {
        // a plain INTEGER where an AlgorithmIdentifier belongs
        val files = SyntheticPassport.files(digestAlgorithms = SyntheticPassport.tlv(0x02, byteArrayOf(1)))
        val record = PassportRecord.load(SyntheticPassport.write(File(root, "dump"), files))
        assertEquals("ERIKSSON", record.mrz?.surname)
        assertTrue(record.sod.available)
        assertEquals("SHA-256", record.sod.hashAlgorithm)
        assertTrue(record.sod.hashes.all { it.status == SodHash.MATCH })
    }

    @Test fun storeListsAndDeletesDumpsOfTheWorkspace() {
        val user = File(root, "user").apply { mkdirs() }
        val store = PassportStore(user)
        val own = SyntheticPassport.write(store.newDump())
        SyntheticPassport.write(user)
        File(user, "hf-mf-dump.bin").writeText("kept")
        assertEquals(listOf(own, user), store.dumps())
        store.delete(user)
        assertTrue(File(user, "hf-mf-dump.bin").isFile)
        assertEquals(listOf(own), store.dumps())
        store.delete(own)
        assertFalse(own.exists())
        store.discardIfEmpty(store.newDump())
        assertTrue(store.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun theClientReportsAndDecodesTheJpeg2000Portrait() {
        client()
        val dir = SyntheticPassport.write(File(launcher.userDir, "passports/test"))
        val (record, report) = openDump(launcher, dir, File(root, "scratch"))
        assertTrue(report, "UTOPIA PASSPORT AGENCY" in report)
        val portrait = requireNotNull(record.images[2]) { "${record.warnings} $report" }
        assertEquals("EF_DG2-picture.bmp", portrait.name)
        assertEquals("BM", portrait.readBytes().copyOf(2).decodeToString())
        assertFalse(File(root, "scratch").exists())
        // nothing of the holder may end up in the client's logs or elsewhere
        assertEquals(emptyList<File>(), filesHolding("ERIKSSON", dir))
    }

    @Test fun aFolderTheClientWouldMisreadStillGetsItsReport() {
        client()
        for (name in listOf("my passport", "o'neill; old")) {
            val dir = SyntheticPassport.write(File(launcher.userDir, name))
            val (record, report) = openDump(launcher, dir, File(root, "scratch"))
            assertTrue("$name: ${record.warnings} $report", "UTOPIA PASSPORT AGENCY" in report)
            assertEquals("EF_DG2-picture.bmp", record.images[2]?.name)
        }
    }

    @Test fun scansInDg12AreKeptOnceBesideTheirRecord() {
        client()
        val scan = ByteArray(600) { 0x20 }.also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte() }
        val files = SyntheticPassport.files().toMutableMap()
        files["EF_DG12"] = SyntheticPassport.tlv(
            0x6C, SyntheticPassport.tlv(0x5C, byteArrayOf(0x5F, 0x1D)), SyntheticPassport.tlv(0x5F1D, scan)
        )
        fun scans(folder: File) = folder.walkTopDown().filter { it.name.startsWith("FrontOfDocument") }.map { it.relativeTo(folder).path }.toList()
        // a dump of a terminal session lies in the workspace itself
        val workspace = SyntheticPassport.write(launcher.userDir, files)
        val (_, report) = openDump(launcher, workspace, File(root, "scratch"))
        openDump(launcher, workspace, File(root, "scratch"))
        assertEquals(listOf("FrontOfDocument.jpg"), scans(launcher.userDir))
        assertArrayEquals(scan, File(launcher.userDir, "FrontOfDocument.jpg").readBytes())
        assertFalse(report, "binary file" in report)
        // another record gets its own and nothing is added to the workspace
        val own = SyntheticPassport.write(File(launcher.userDir, "passports/test"), files)
        openDump(launcher, own, File(root, "scratch"))
        openDump(launcher, own, File(root, "scratch"))
        assertEquals(listOf("FrontOfDocument.jpg", "passports/test/FrontOfDocument.jpg"), scans(launcher.userDir).sorted())
    }

    @Test fun privateCommandsLeaveNoTrace() {
        client()
        val dir = SyntheticPassport.write(File(launcher.userDir, "passports/test"))
        val engine = ProcessPm3Engine(launcher)
        try {
            engine.execute("rem marker-before")
            val output = engine.execute("@private hf emrtd info --dir ${dir.absolutePath}").output
            assertTrue(output, "ERIKSSON" in output)
            engine.execute("rem marker-after")
        } finally {
            engine.kill()
        }
        // the session is logged as usual, without the private command and what it printed
        assertTrue(filesHolding("marker-before").isNotEmpty())
        assertTrue(filesHolding("marker-after").isNotEmpty())
        assertEquals(emptyList<File>(), filesHolding("ERIKSSON", dir))
        assertEquals(emptyList<File>(), filesHolding("hf emrtd info", dir))
    }

    private fun controller(unavailable: String? = null, execute: (String) -> Pm3Result) = PassportController(
        launcher, File(root, "scratch"), object : PassportReaderLink {
            override fun unavailable() = unavailable
            override suspend fun execute(command: String, onChunk: (String) -> Unit) = execute(command).also { onChunk(it.output) }
            override fun cancel() {}
        }, Dispatchers.Unconfined
    )

    @Test fun aReadDumpsIntoTheWorkspaceWithoutKeepingTheKey() {
        client()
        var sent = ""
        val passport = controller { command ->
            sent = command
            SyntheticPassport.write(File(command.substringAfter("--dir ").trim('"')))
            // a client that echoes what it was told, with `client.debug` on
            Pm3Result(
                0, "[usb] pm3 --> $command\n[#] kmrz.............. L898902C<369080619406236\n" +
                    "[=] External authentication with BAC successful\n[=] Read EF_COM, len 24\n"
            )
        }
        passport.key = PassportKey("L898902C3", "740812", "120415")
        passport.read()
        assertNull(passport.error?.title)
        assertTrue(sent, sent.startsWith("@private hf emrtd dump -n L898902C3 -d 740812 -e 120415 --dir "))
        val record = requireNotNull(passport.record)
        assertEquals("ERIKSSON", record.mrz?.surname)
        assertTrue(record.directory.path.startsWith(File(launcher.userDir, "passports").path))
        assertArrayEquals(SyntheticPassport.files()["EF_DG1"], File(record.directory, "EF_DG1.bin").readBytes())
        val kept = File(record.directory, "pm3.log").readText()
        assertTrue(kept, "-d <redacted>" in kept && "Read EF_COM" in kept)
        for (secret in listOf("740812", "120415", "kmrz")) {
            assertFalse(kept, secret in kept)
            assertFalse(passport.log, secret in passport.log)
        }
        passport.delete(record.directory)
        assertFalse(record.directory.exists())
        assertNull(passport.record)
    }

    @Test fun aNumberTooLongForTheClientIsNotCutShort() {
        val passport = controller { error("must not run") }
        passport.fill(MrzText.read("I<UTOD23145890<7349<<<<<<<<<<<\n7408122F1204159UTO<<<<<<<<<<<6\nERIKSSON<<ANNA<MARIA<<<<<<<<<<"))
        assertEquals("", passport.key.documentNumber)
        assertTrue(passport.scanNote, "CAN" in passport.scanNote)
        // nor when the holder types it, or line 2 carries it over into the optional data
        val typed = PassportKey(PassportKey.documentInput("d23145890734"), "740812", "120415")
        assertEquals("D23145890734", typed.documentNumber)
        assertTrue(typed.problem().orEmpty(), "CAN" in typed.problem().orEmpty())
        val line2 = PassportKey(line2 = "D23145890<UTO7408122F12041597349<<<<<<<<<<<<")
        assertTrue(line2.problem().orEmpty(), "CAN" in line2.problem().orEmpty())
        assertNull(PassportKey(line2 = SyntheticPassport.LINE2).problem())
        // a number typed with the check digit behind it is a slip to correct first
        for (slip in listOf("L898902C36", "L898902C<3")) {
            val problem = PassportKey(slip, "740812", "120415").problem().orEmpty()
            assertTrue(problem, "leave out the check digit" in problem)
        }
    }

    @Test fun aLongNumberInAPhotoClearsTheFormOfTheDocumentBefore() {
        val passport = controller { error("must not run") }
        passport.key = PassportKey(mode = AuthMode.PACE)
        passport.fill(MrzText.read(SyntheticPassport.LINE1 + "\n" + SyntheticPassport.LINE2))
        assertEquals("L898902C3", passport.key.documentNumber)
        passport.fill(MrzText.read("I<UTOD23145890<7349<<<<<<<<<<<\n7408122F1204159UTO<<<<<<<<<<<6\nERIKSSON<<ANNA<MARIA<<<<<<<<<<"))
        assertEquals(PassportKey(mode = AuthMode.PACE), passport.key)
        assertTrue(passport.scanNote, "CAN" in passport.scanNote)
    }

    /** The folder a `hf emrtd dump` command writes to. */
    private fun target(command: String) = File(command.substringAfter("--dir ").trim('"'))

    @Test fun aRejectedPasswordLeavesNoDumpBehind() {
        client()
        val passport = controller { command ->
            // a chip hands EF_CardAccess to anyone, then turns the password down
            File(target(command), "EF_CardAccess.bin").writeBytes(byteArrayOf(0x31, 0x00))
            Pm3Result(
                1, "[=] Read EF_CardAccess, len 20\n[!!] PACE: wrong password, 2 attempt(s) left before the password is blocked\n" +
                    "[!!] PACE was forced, not falling back to BAC.\n"
            )
        }
        passport.key = PassportKey(can = "123456")
        passport.read()
        assertEquals("Wrong CAN", passport.error?.title)
        assertNull(passport.record)
        assertTrue(passport.store.root.listFiles().orEmpty().isEmpty())
        assertTrue(passport.log, "wrong password" in passport.log)
    }

    @Test fun aDumpThatStoppedShortSaysWhy() {
        client()
        val passport = controller { command ->
            SyntheticPassport.write(target(command))
            Pm3Result(-1, "[=] Read EF_COM, len 24\n", "The client stopped. It restarts with the next command.")
        }
        passport.key = PassportKey(can = "123456")
        passport.read()
        assertEquals("The read did not finish", passport.error?.title)
        assertNotNull(passport.record)
    }

    @Test fun aStoppedReadKeepsNothing() {
        client()
        for (during in listOf("the preparation", "the read")) {
            var stops = 0
            var runs = 0
            lateinit var passport: PassportController
            passport = PassportController(launcher, File(root, "scratch"), object : PassportReaderLink {
                override fun unavailable(): String? = null
                override suspend fun <T> hold(stopped: (Boolean) -> Unit, read: suspend () -> T): T {
                    if (during == "the preparation") passport.cancel()
                    return read()
                }
                override suspend fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
                    runs++
                    SyntheticPassport.write(target(command))
                    passport.cancel()
                    passport.cancel()
                    return Pm3Result(0, "[=] Read EF_COM, len 24\n")
                }
                override fun cancel() { stops++ }
            }, Dispatchers.Unconfined)
            passport.key = PassportKey(can = "123456")
            passport.read()
            assertEquals(during, 1, stops)
            assertEquals(during, if (during == "the read") 1 else 0, runs)
            assertEquals(during, "Cancelled", passport.error?.title)
            assertNull(during, passport.record)
            assertNull(during, passport.working)
            assertTrue(during, passport.store.root.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun aReadIsTheRunningCommandAndTakesOneStop() {
        client()
        val model = PocketModel(RuntimeEnvironment.getApplication())
        model.controller.activeDeviceLabel = "PM3_RDV4.0"
        model.controller.transport = TransportKind.USB_OTG
        fun idle() = shadowOf(Looper.getMainLooper()).idle()
        // the Stop of the notification, the terminal's Enter and giving up on a stuck reader
        val ways = listOf<Pair<String, () -> Unit>>(
            "notification" to { Pm3ForegroundService.onStopRequested!!.invoke() },
            "Enter" to { model.sendTerminalEnter() },
            "Force Reset" to { model.forceDisconnect() }
        )
        for ((way, stop) in ways) {
            model.controller.activeDeviceLabel = "PM3_RDV4.0"
            val release = CompletableDeferred<Unit>()
            val link = passportReader(model)
            val passport = PassportController(launcher, File(root, "scratch"), object : PassportReaderLink by link {
                override suspend fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
                    SyntheticPassport.write(target(command))
                    release.await()
                    return Pm3Result(0, "[=] Read EF_COM, len 24\n")
                }
            }, Dispatchers.Unconfined)
            passport.key = PassportKey(can = "123456")
            passport.read()
            idle()
            // the screen stays on and the notification offers Stop, as for any command
            assertTrue(way, model.busy)
            assertEquals(way, "hf emrtd dump", model.activeCommandLabel)
            stop()
            idle()
            assertEquals(way, "Cancelled", passport.error?.title)
            assertTrue(way, passport.stopped)
            if (way != "Force Reset") {
                // a second Stop goes no further than the first: the reader stays connected
                model.cancel()
                assertTrue(way, model.hardwareConnected)
            }
            release.complete(Unit)
            awaitOnMain("the read to end") { passport.working == null }
            assertFalse(way, model.busy)
            assertNull(way, model.activeCommandLabel)
            assertNull(way, passport.record)
            assertTrue(way, passport.store.root.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun aReadCutShortByADisconnectKeepsNothing() {
        client()
        val model = PocketModel(RuntimeEnvironment.getApplication())
        fun idle() = shadowOf(Looper.getMainLooper()).idle()
        for ((way, drop) in listOf<Pair<String, () -> Unit>>(
            "a lost link" to { model.lostConnection() },
            "Disconnect" to { model.disconnect() }
        )) {
            model.controller.activeDeviceLabel = "PM3_RDV4.0"
            model.controller.transport = TransportKind.USB_OTG
            val release = CompletableDeferred<Unit>()
            val link = passportReader(model)
            val passport = PassportController(launcher, File(root, "scratch"), object : PassportReaderLink by link {
                override suspend fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
                    SyntheticPassport.write(target(command))
                    release.await()
                    // a client told to stop ends the dump early and still reports success
                    return Pm3Result(0, "[=] Read EF_COM, len 24\n")
                }
            }, Dispatchers.Unconfined)
            passport.key = PassportKey(can = "123456")
            passport.read()
            idle()
            drop()
            idle()
            release.complete(Unit)
            awaitOnMain("the read to end") { passport.working == null }
            assertNull(way, passport.record)
            assertTrue(way, passport.store.root.listFiles().orEmpty().isEmpty())
            assertEquals(way, "The reader disconnected", passport.error?.title)
        }
    }

    @Test fun aFailedReadExplainsItselfAndLeavesNoFolder() {
        client()
        val passport = controller { Pm3Result(1, "[-] Can't select card\n") }
        passport.key = PassportKey(can = "123456")
        passport.read()
        assertEquals("No passport in the field", passport.error?.title)
        assertTrue(passport.store.root.listFiles().orEmpty().isEmpty())
        val without = controller("Connect a Proxmark3 to read a passport.") { error("must not run") }
        without.key = passport.key
        without.read()
        assertNull(without.working)
    }
}
