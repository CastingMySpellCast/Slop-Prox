package dev.proxmark.pocket.passport

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** A portrait goes with the passport it came from, so that deleting that passport removes it. */
class PassportPictureOwnerTest {
    private val folder: File = Files.createTempDirectory("passport-pictures-").toFile()

    @After fun tearDown() {
        folder.deleteRecursively()
    }

    private fun file(name: String, time: Long) = File(folder, name).apply {
        writeText(name)
        setLastModified(time)
    }

    private fun names(record: File) = recordFiles(record).map { it.name }.toSet()

    @Test fun thePictureOfASecondPassportIsItsOwn() {
        file("EF_COM.bin", 1_000_000)
        file("EF_DG2.bin", 1_001_000)
        val second = file("EF_COM-001.bin", 2_000_000)
        file("EF_DG2-001.bin", 2_001_000)
        val mine = pictureFile(second, 2, "jpg").apply { writeText("face") }
        val theirs = pictureFile(folder, 2, "jpg").apply { writeText("face") }
        assertEquals(setOf("EF_COM-001.bin", "EF_DG2-001.bin", mine.name), names(second))
        assertEquals(setOf("EF_COM.bin", "EF_DG2.bin", theirs.name), names(folder))
    }

    /** The first passport can have the marked files, once an earlier one was deleted. */
    @Test fun picturesFollowTheEfComOfTheirRecord() {
        file("EF_COM-001.bin", 1_000_000)
        val newer = file("EF_COM.bin", 2_000_000)
        val older = pictureFile(folder, 2, "jpg").apply { writeText("face") }
        val latest = pictureFile(newer, 2, "jpg").apply { writeText("face") }
        assertEquals(setOf("EF_COM-001.bin", older.name), names(folder))
        assertEquals(setOf("EF_COM.bin", latest.name), names(newer))
    }
}
