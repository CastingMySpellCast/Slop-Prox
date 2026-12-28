package dev.proxmark.pocket.passport

import dev.proxmark.pocket.HostPm3Launcher
import dev.proxmark.pocket.nativebridge.Pm3Result
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Deleting a record removes its files and only those, checked in the list and on disk. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PassportDeleteTest {
    private val root: File = Files.createTempDirectory("passport-delete-").toFile()
    private val user = File(root, "user").apply { mkdirs() }

    @After fun tearDown() {
        root.deleteRecursively()
    }

    private fun note(path: String) = File(user, path).apply {
        parentFile?.mkdirs()
        writeText("grocery list")
    }

    @Test fun unrelatedFilesOfARecordFolderSurvive() {
        val store = PassportStore(user)
        for (dir in listOf(File(user, "mixed"), store.newDump())) {
            SyntheticPassport.write(dir)
            val kept = listOf("grocery.txt", "sub/another.txt", "sub/EF_DG1.bin", "holiday.jpg").map { note("${dir.relativeTo(user)}/$it") }
            assertTrue(dir in store.dumps())
            store.delete(dir)
            assertFalse(dir in store.dumps())
            for (file in kept) assertEquals(file.path, "grocery list", file.readText())
            val left = dir.walkTopDown().filter { it.isFile }.toList()
            assertEquals(kept.toSet(), left.toSet())
        }
    }

    /** What `hf emrtd dump`, `hf emrtd info` and the viewer write next to the data groups. */
    @Test fun everyFileOfARecordGoes() {
        val store = PassportStore(user)
        val dir = SyntheticPassport.write(store.newDump())
        val written = listOf(
            "EF_DG2.jpg", "EF_DG2.jp2", "EF_DG2.jpc", "EF_DG5.jpg", "EF_DG7.jp2", "EF_SOD.p7b", "EF_COM-001.bin",
            "EF_DG2-001.jpg", "EF_DG2-picture.bmp", "EF_DG7-picture.png", "FrontOfDocument.jpg", "BackOfDocument.jp2",
            "ProofOfCitizenship-001.jpg", "pm3.log"
        )
        for (name in written) File(dir, name).writeText("x")
        store.delete(dir)
        assertFalse("left: ${dir.list()?.toList()}", dir.exists())
        assertTrue(store.dumps().isEmpty())
    }

    @Test fun aFileThatWillNotGoKeepsTheRecordListedAndIsNamed() {
        val stuck = setOf("EF_DG2.jpg", "pm3.log")
        val store = PassportStore(user) { it.name !in stuck && it.delete() }
        val dir = SyntheticPassport.write(store.newDump())
        for (name in stuck) File(dir, name).writeText("x")
        val controller = PassportController(
            HostPm3Launcher(root), File(root, "scratch"), object : PassportReaderLink {
                override fun unavailable(): String? = null
                override suspend fun execute(command: String, onChunk: (String) -> Unit) = Pm3Result(0, "")
                override fun cancel() {}
            }, Dispatchers.Unconfined, store
        )
        controller.open(dir)
        controller.delete(dir)
        assertEquals("Not everything was deleted", controller.error?.title)
        assertTrue(controller.error!!.remedy, "EF_DG2.jpg, pm3.log" in controller.error!!.remedy)
        assertEquals(dir, controller.record?.directory)
        assertEquals(stuck, dir.list()!!.toSet())
        // after a restart it is still listed, and can be deleted then
        val restarted = PassportStore(user)
        assertEquals(listOf(dir), restarted.dumps())
        assertTrue(restarted.delete(dir).isEmpty())
        assertTrue(restarted.dumps().isEmpty())
        assertFalse(dir.exists())
    }

    @Test fun everyFilenameVariantAtTheWorkspaceRootGoes() {
        val store = PassportStore(user)
        for (suffix in listOf(".bin", ".BIN", ".Bin", "")) {
            val kept = note("grocery.txt")
            val file = File(user, "EF_COM$suffix").apply { writeBytes(SyntheticPassport.files().getValue("EF_COM")) }
            assertEquals(listOf(user), store.dumps())
            store.delete(user)
            assertFalse("EF_COM$suffix is still there", file.exists())
            assertTrue(store.dumps().isEmpty())
            assertTrue(kept.isFile)
        }
    }
}
