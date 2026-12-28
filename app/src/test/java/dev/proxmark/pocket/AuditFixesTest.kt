package dev.proxmark.pocket

import dev.proxmark.pocket.nativebridge.DemoPm3Engine
import dev.proxmark.pocket.nativebridge.Pm3Engine
import dev.proxmark.pocket.nativebridge.Pm3FlashRequest
import dev.proxmark.pocket.nativebridge.Pm3Resources
import dev.proxmark.pocket.nativebridge.Pm3Result
import dev.proxmark.pocket.nativebridge.Pm3SessionManager
import dev.proxmark.pocket.transport.BleLink
import dev.proxmark.pocket.transport.BleWriteGate
import dev.proxmark.pocket.transport.BridgeEndpoint
import dev.proxmark.pocket.transport.BridgeServer
import dev.proxmark.pocket.transport.ChunkQueueInputStream
import dev.proxmark.pocket.transport.HardwareLink
import dev.proxmark.pocket.transport.ReconnectableSocketBridge
import dev.proxmark.pocket.transport.TransportKind
import dev.proxmark.pocket.transport.UsbBulkInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Honest, non-circular regression tests for every P0 and P1 forensic audit finding.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AuditFixesTest {

    // ==================== P0-2: Non-blocking disconnect / teardown order ====================

    @Test fun p0_2_abortBridgeAndCloseAsyncUnblocksBlockedNativeExecuteWithoutDeadlock() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val apiLock = ReentrantLock()
        val executeEntered = CountDownLatch(1)
        val bridgeClosed = CountDownLatch(1)
        val cancelCalled = AtomicBoolean(false)

        val blockingEngine = object : Pm3Engine {
            override val isNativeAvailable: Boolean = true
            @Volatile private var opened = false

            override fun ensureInitialized(homeDir: File) {}
            override fun open(port: String?, onChunk: (String) -> Unit): Pm3Result {
                opened = true
                return Pm3Result(0, "")
            }

            override fun close() {
                apiLock.withLock {
                    opened = false
                }
            }

            override fun isConnected(): Boolean = opened
            override fun isPm5(): Boolean = false
            override fun clientVersion(): String = "test"

            override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result {
                return apiLock.withLock {
                    executeEntered.countDown()
                    // Simulate native uart_receive blocked on the socket bridge until the bridge is closed.
                    val unblocked = bridgeClosed.await(3, TimeUnit.SECONDS)
                    if (!unblocked) Pm3Result(-99, "", "timed out waiting for bridge close")
                    else Pm3Result(-1, "", "aborted")
                }
            }

            override fun cancel() {
                cancelCalled.set(true)
            }

            override fun sendInput(text: String): Boolean = true
            override fun vocabulary(onlyAvailable: Boolean): List<String> = emptyList()
            override fun flash(
                port: String,
                imagePaths: List<String>,
                unlockBootloader: Boolean,
                force: Boolean,
                onChunk: (String) -> Unit
            ): Pm3Result = Pm3Result(0, "")
        }

        val session = Pm3SessionManager(
            context = context,
            nativeEngine = blockingEngine,
            resourceExtractor = { ctx -> Pm3Resources.homeDir(ctx).apply { mkdirs() } },
            bridgeFactory = { link, _ ->
                "socket:fake_p0_2" to Closeable {
                    bridgeClosed.countDown()
                    link.close()
                }
            }
        )

        val dummyLink = object : HardwareLink {
            override val label = "Fake"
            override val kind = TransportKind.USB_OTG
            override val input: InputStream = ByteArrayInputStream(ByteArray(0))
            override val output: OutputStream = ByteArrayOutputStream()
            override fun close() {}
        }

        session.openHardwareLink(dummyLink, onDisconnected = {}, onChunk = {})

        val execJob = launch(Dispatchers.IO) {
            session.execute("hf 14a sniff") {}
        }
        assertTrue("execute() should have entered native lock", executeEntered.await(2, TimeUnit.SECONDS))

        val startNanos = System.nanoTime()
        // Main-thread safe abort must return immediately and unblock execute() by closing the bridge first.
        session.abortBridgeNonBlocking()
        val abortMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue("abortBridgeNonBlocking() must not block (took ${abortMs}ms)", abortMs < 200L)
        assertTrue(cancelCalled.get())

        // Full async close acquires apiLock cleanly once execute() unblocks.
        session.closeAsync()
        execJob.join()
        val totalMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue("Teardown must complete without deadlock (took ${totalMs}ms)", totalMs < 1000L)
        assertFalse(session.isConnected())
    }

    // ==================== P0-3: Multi-session ReconnectableSocketBridge ====================

    private fun pipePair(): Pair<BridgeEndpoint, BridgeEndpoint> {
        val aToBOut = PipedOutputStream()
        val aToBIn = PipedInputStream(aToBOut, 4096)
        val bToAOut = PipedOutputStream()
        val bToAIn = PipedInputStream(bToAOut, 4096)
        val sideA = object : BridgeEndpoint {
            override val input: InputStream = bToAIn
            override val output: OutputStream = aToBOut
            override fun close() {
                runCatching { aToBOut.close() }
                runCatching { bToAIn.close() }
            }
        }
        val sideB = object : BridgeEndpoint {
            override val input: InputStream = aToBIn
            override val output: OutputStream = bToAOut
            override fun close() {
                runCatching { bToAOut.close() }
                runCatching { aToBIn.close() }
            }
        }
        return sideA to sideB
    }

    @Test fun p0_3_reconnectableSocketBridgeSupportsOsToBootloaderHandover() {
        val pendingAccepts = ArrayBlockingQueue<BridgeEndpoint>(4)
        val serverClosed = AtomicBoolean(false)
        val server = object : BridgeServer {
            override fun accept(): BridgeEndpoint {
                if (serverClosed.get()) throw IOException("closed")
                val ep = pendingAccepts.poll(3, TimeUnit.SECONDS) ?: throw IOException("timeout")
                if (serverClosed.get()) throw IOException("closed")
                return ep
            }

            override fun close() {
                serverClosed.set(true)
                val (_, dummy) = pipePair()
                pendingAccepts.offer(dummy)
            }
        }

        val osReceived = ByteArrayOutputStream()
        val bootReceived = ByteArrayOutputStream()
        val bootResponse = "BOOT_ACK".toByteArray()
        val openedAttempts = mutableListOf<Int>()

        val bridge = ReconnectableSocketBridge(
            linkProvider = { attempt ->
                openedAttempts.add(attempt)
                when (attempt) {
                    0 -> {
                        val rx = ChunkQueueInputStream().apply { enqueue("OS_OK".toByteArray()) }
                        object : HardwareLink {
                            override val label = "OS Mode"
                            override val kind = TransportKind.USB_OTG
                            override val input: InputStream = rx
                            override val output: OutputStream = osReceived
                            override fun close() { rx.close() }
                        }
                    }
                    1 -> {
                        val rx = ChunkQueueInputStream().apply { enqueue(bootResponse) }
                        object : HardwareLink {
                            override val label = "Bootloader Mode"
                            override val kind = TransportKind.USB_OTG
                            override val input: InputStream = rx
                            override val output: OutputStream = bootReceived
                            override fun close() { rx.close() }
                        }
                    }
                    else -> null
                }
            },
            socketName = "test_flash_handover",
            server = server
        )

        bridge.start()
        try {
            // Session #1: pm3_flash sends CMD_START_FLASH and closes socket.
            val (client1, serverSide1) = pipePair()
            pendingAccepts.put(serverSide1)
            client1.output.write("CMD_START_FLASH".toByteArray())
            client1.output.flush()
            val reply1 = ByteArray(5)
            var r1 = 0
            while (r1 < 5) {
                val n = client1.input.read(reply1, r1, 5 - r1)
                if (n <= 0) break
                r1 += n
            }
            assertEquals("OS_OK", String(reply1, 0, r1))
            val d1 = System.currentTimeMillis() + 1000L
            while (osReceived.size() < "CMD_START_FLASH".length && System.currentTimeMillis() < d1) {
                Thread.sleep(10)
            }
            client1.close()

            // Session #2: pm3_flash reconnects to SAME socket:<name> after USB bootloader reboot.
            val (client2, serverSide2) = pipePair()
            pendingAccepts.put(serverSide2)
            client2.output.write("FLASH_PAGE_0".toByteArray())
            client2.output.flush()
            val reply2 = ByteArray(bootResponse.size)
            var r2 = 0
            while (r2 < bootResponse.size) {
                val n = client2.input.read(reply2, r2, bootResponse.size - r2)
                if (n <= 0) break
                r2 += n
            }
            assertEquals("BOOT_ACK", String(reply2, 0, r2))
            val d2 = System.currentTimeMillis() + 1000L
            while (bootReceived.size() < "FLASH_PAGE_0".length && System.currentTimeMillis() < d2) {
                Thread.sleep(10)
            }
            client2.close()

            assertEquals(listOf(0, 1), openedAttempts)
            assertEquals("CMD_START_FLASH", osReceived.toString())
            assertEquals("FLASH_PAGE_0", bootReceived.toString())
        } finally {
            bridge.close()
        }
    }

    // ==================== P0-4: BLE BWM UUIDs, MTU 517, ChunkQueueInputStream, BleWriteGate ====================

    @Test fun p0_4_bleUsesProxmark5BwmPrimaryProfileAndMtu517() {
        assertEquals(517, BleLink.PREFERRED_MTU)
        assertEquals(512, BleLink.MAX_CHUNK_BYTES)
        val primary = BleLink.KNOWN_PROFILES.first()
        assertEquals("0000ae86-0000-1000-8000-00805f9b34fb", primary.first.toString().lowercase())
        assertEquals("0000ae88-0000-1000-8000-00805f9b34fb", primary.second.toString().lowercase())
        assertEquals("0000ae88-0000-1000-8000-00805f9b34fb", primary.third.toString().lowercase())
        // Standard SIG metadata services must be excluded from generic fallback discovery.
        assertTrue(BleLink.IGNORED_FALLBACK_SERVICES.any { it.toString().startsWith("00001800", ignoreCase = true) })
        assertTrue(BleLink.IGNORED_FALLBACK_SERVICES.any { it.toString().startsWith("0000180a", ignoreCase = true) })
        assertTrue(BleLink.IGNORED_FALLBACK_SERVICES.any { it.toString().startsWith("0000180f", ignoreCase = true) })
    }

    @Test fun p0_4_chunkQueueInputStreamSurvivesWriterThreadExitWithoutWriteEndDead() {
        val stream = ChunkQueueInputStream(capacity = 16)
        val payload1 = "PM3b_FRAME_1".toByteArray()
        val payload2 = "PM3b_FRAME_2".toByteArray()

        // Simulate Android Binder worker thread exiting after delivering GATT notification callbacks.
        val binderThread = Thread {
            assertTrue(stream.enqueue(payload1))
            assertTrue(stream.enqueue(payload2))
        }
        binderThread.start()
        binderThread.join()
        assertFalse(binderThread.isAlive)

        // Reading AFTER writer thread terminated must succeed cleanly (PipedInputStream threw "Write end dead").
        val buf = ByteArray(64)
        val n1 = stream.read(buf)
        assertEquals(payload1.size, n1)
        assertArrayEquals(payload1, buf.copyOf(n1))

        val n2 = stream.read(buf)
        assertEquals(payload2.size, n2)
        assertArrayEquals(payload2, buf.copyOf(n2))

        stream.close()
        assertEquals(-1, stream.read(buf))
    }

    @Test fun p0_4_bleWriteGateThrowsIoExceptionOnAckTimeout() {
        val gate = BleWriteGate(timeoutMs = 60L)
        // Normal ack succeeds
        val ackThread = Thread {
            Thread.sleep(15L)
            gate.onWriteComplete()
        }
        ackThread.start()
        gate.performWrite { true }
        ackThread.join()

        // Missing ack MUST throw IOException instead of silently dropping/desyncing
        try {
            gate.performWrite { true }
            fail("Expected IOException on BLE write ack timeout")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("timed out", ignoreCase = true))
        }
    }

    @Test fun p0_4_bleWriteGateReportsAWriteThePeripheralRefused() {
        val gate = BleWriteGate(timeoutMs = 1_000L)
        try {
            gate.performWrite { gate.onWriteComplete(133); true }
            fail("A failed write must not count as delivered")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("133"))
        }
        // and the next one starts clean
        gate.performWrite { gate.onWriteComplete(); true }
    }

    // ==================== P0-5: FileStaging traversal, null stream, size cap & workspace containment ====================

    @Test fun p0_5_fileStagingSanitizesTraversalRejectsNullStreamAndEnforcesSizeLimit() {
        assertEquals("evil.xml", FileStaging.sanitizeFileName("../../shared_prefs/evil.xml", "fallback.elf"))
        assertEquals("weird_name.bin", FileStaging.sanitizeFileName("..\\..\\weird name.bin", "fallback.bin"))
        assertEquals("fallback.elf", FileStaging.sanitizeFileName("....", "fallback.elf"))
        assertEquals("fallback.elf", FileStaging.sanitizeFileName(null, "fallback.elf"))

        val stagingDir = File(RuntimeEnvironment.getApplication().cacheDir, "p0_5_test_stage")
        stagingDir.deleteRecursively()
        try {
            // Null stream returns null instead of crashing or creating a 0-byte file
            assertNull(FileStaging.stageStream(null, stagingDir, "fw.elf", "fw.elf", 1024L))

            // Valid stream within size limit stages cleanly inside canonical dir
            val staged = FileStaging.stageStream(
                ByteArrayInputStream(ByteArray(128) { 0x42 }),
                stagingDir,
                "../../fullimage.elf",
                "fw.elf",
                1024L
            )
            assertNotNull(staged)
            assertTrue(staged!!.canonicalPath.startsWith(stagingDir.canonicalPath + File.separator))
            assertEquals("fullimage.elf", staged.name)
            assertEquals(128L, staged.length())

            // Oversized stream is rejected and partial file is cleaned up
            val oversized = FileStaging.stageStream(
                ByteArrayInputStream(ByteArray(2048) { 0x11 }),
                stagingDir,
                "huge.elf",
                "fw.elf",
                512L
            )
            assertNull(oversized)
            assertFalse(File(stagingDir, "huge.elf").exists())

            // readBoundedBytes enforces maxBytes
            assertNull(FileStaging.readBoundedBytes(ByteArrayInputStream(ByteArray(100)), 50L))
            assertEquals(50, FileStaging.readBoundedBytes(ByteArrayInputStream(ByteArray(50)), 50L)?.size)
        } finally {
            stagingDir.deleteRecursively()
        }
    }

    @Test fun p0_5_workspaceListingRejectsSiblingPrefixTraversal() {
        val ctx = RuntimeEnvironment.getApplication()
        val pm3Dir = Pm3Resources.pm3Dir(ctx).apply { mkdirs() }
        val sibling = File(pm3Dir.parentFile, ".proxmark3_secret").apply { mkdirs() }
        val secretFile = File(sibling, "secret.txt").apply { writeText("top-secret") }
        try {
            val entries = Pm3Resources.listWorkspace(ctx, "../.proxmark3_secret")
            assertTrue("Must not list sibling directory matching path prefix", entries.none { it.name == "secret.txt" })
        } finally {
            secretFile.delete()
            sibling.delete()
        }
    }

    // ==================== P0-7: UsbBulkInputStream immediate -1 EOF vs idle timeout ====================

    @Test fun p0_7_usbBulkInputStreamExitsOnImmediateErrorsWithoutSpinLoopButSurvivesIdleTimeouts() {
        val closed = AtomicBoolean(false)
        var fakeClockMs = 0L
        val calls = AtomicInteger(0)

        // Case 1: Immediate -1 errors (< 50ms each, simulating USB ENODEV unplug) exit with -1 after 3 calls.
        val unpluggedStream = UsbBulkInputStream(
            packetBufferSize = 64,
            closed = closed,
            readBulk = { _, _, _ ->
                calls.incrementAndGet()
                fakeClockMs += 1L
                -1
            },
            nanoClock = { fakeClockMs * 1_000_000L },
            sleepMs = {}
        )
        assertEquals(-1, unpluggedStream.read(ByteArray(64)))
        assertEquals(3, calls.get())

        // Case 2: Normal 250ms idle timeouts (>= 50ms) keep waiting until actual bytes arrive.
        var idleCalls = 0
        val healthyStream = UsbBulkInputStream(
            packetBufferSize = 64,
            closed = closed,
            readBulk = { buf, _, _ ->
                idleCalls++
                if (idleCalls <= 4) {
                    fakeClockMs += 250L
                    -1
                } else {
                    val data = "PM3b".toByteArray()
                    System.arraycopy(data, 0, buf, 0, data.size)
                    fakeClockMs += 2L
                    data.size
                }
            },
            nanoClock = { fakeClockMs * 1_000_000L },
            sleepMs = {}
        )
        val out = ByteArray(16)
        val n = healthyStream.read(out)
        assertEquals(4, n)
        assertEquals("PM3b", String(out, 0, n))
        assertEquals(5, idleCalls)
    }

    // ==================== P1-4 & P1-6: No silent Demo fallback, Demo flash, and extraction retry ====================

    @Test fun p1_4_unavailableNativeEngineNeverSilentlyFallsBackToDemoAndDemoFlashUsesDemoEngine() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val unavailableNative = object : Pm3Engine {
            override val isNativeAvailable: Boolean = false
            override fun ensureInitialized(homeDir: File) {}
            override fun open(port: String?, onChunk: (String) -> Unit): Pm3Result =
                Pm3Result(-1, "", "Native Proxmark3 library unavailable")
            override fun close() {}
            override fun isConnected(): Boolean = false
            override fun isPm5(): Boolean = false
            override fun clientVersion(): String = "Unavailable"
            override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result =
                Pm3Result(-1, "", "Native Proxmark3 library unavailable")
            override fun cancel() {}
            override fun sendInput(text: String): Boolean = false
            override fun vocabulary(onlyAvailable: Boolean): List<String> = emptyList()
            override fun flash(
                port: String,
                imagePaths: List<String>,
                unlockBootloader: Boolean,
                force: Boolean,
                onChunk: (String) -> Unit
            ): Pm3Result = Pm3Result(-1, "", "Native Proxmark3 library unavailable")
        }

        val session = Pm3SessionManager(ctx, nativeEngine = unavailableNative, demoEngine = DemoPm3Engine())
        val offlineRes = session.openOffline()
        assertFalse(offlineRes.ok)
        assertTrue(offlineRes.error!!.contains("unavailable", ignoreCase = true))

        val execRes = session.execute("wiegand list") {}
        assertFalse("Must not silently succeed with demo data", execRes.ok)
        assertFalse(execRes.output.contains("H10301"))
        assertTrue(session.vocabulary().isEmpty())

        // Explicitly entering Demo mode enables DemoPm3Engine, including flashOverTcp().
        val demoOpen = session.openDemo()
        assertTrue(demoOpen.ok)
        assertTrue(session.isDemoActive)
        val flashChunks = StringBuilder()
        val demoFlash = session.flashOverTcp("demo", 18888, Pm3FlashRequest("", listOf("/tmp/fullimage.elf"))) {
            flashChunks.append(it)
        }
        assertFalse("Demo flash must invoke DemoPm3Engine.flash() and refuse flashing", demoFlash.ok)
        assertTrue(demoFlash.error!!.contains("Demo mode cannot flash"))
        assertTrue(flashChunks.toString().contains("Firmware flashing is disabled in Demo mode"))
    }

    @Test fun p1_6_failedResourceExtractionDoesNotCacheInitializedHomeAndRetriesCleanly() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val attempts = AtomicInteger(0)
        val okEngine = object : Pm3Engine {
            override val isNativeAvailable: Boolean = true
            override fun ensureInitialized(homeDir: File) {}
            override fun open(port: String?, onChunk: (String) -> Unit): Pm3Result = Pm3Result(0, "")
            override fun close() {}
            override fun isConnected(): Boolean = false
            override fun isPm5(): Boolean = false
            override fun clientVersion(): String = "test"
            override fun execute(command: String, onChunk: (String) -> Unit): Pm3Result = Pm3Result(0, "")
            override fun cancel() {}
            override fun sendInput(text: String): Boolean = false
            override fun vocabulary(onlyAvailable: Boolean): List<String> = emptyList()
            override fun flash(
                port: String,
                imagePaths: List<String>,
                unlockBootloader: Boolean,
                force: Boolean,
                onChunk: (String) -> Unit
            ): Pm3Result = Pm3Result(0, "")
        }

        val session = Pm3SessionManager(
            context = ctx,
            nativeEngine = okEngine,
            resourceExtractor = { context ->
                if (attempts.incrementAndGet() == 1) {
                    throw IOException("Simulated disk-full during resource extraction")
                }
                Pm3Resources.homeDir(context).apply { mkdirs() }
            }
        )

        try {
            session.ensureReady()
            fail("First ensureReady() must propagate IOException")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("disk-full"))
        }

        // Second call MUST retry extraction instead of returning a cached broken home.
        val home = session.ensureReady()
        assertEquals(2, attempts.get())
        assertTrue(home.isDirectory)
    }
}
