package dev.proxmark.pocket.firmware

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ElfImageTest {
    @get:Rule val temp = TemporaryFolder()

    private fun inspect(data: ByteArray): ElfImage? = ElfImage.inspect(temp.newFile().apply { writeBytes(data) })

    @Test
    fun tellsTheChipAndWhetherTheBootloaderIsWritten() {
        assertEquals(ElfImage(ElfImage.Chip.AT91, true), inspect(BOOTROM_ELF))
        assertEquals(ElfImage(ElfImage.Chip.AT91, false), inspect(FULLIMAGE_ELF))
        assertEquals(ElfImage(ElfImage.Chip.AT32, true), inspect(testElf(0x0800_0000L to 16)))
        assertEquals(ElfImage(ElfImage.Chip.AT32, false), inspect(testElf(0x0800_4000L to 16)))
        // any segment below the end of the bootloader counts, RAM ones do not
        assertEquals(
            ElfImage(ElfImage.Chip.AT91, true),
            inspect(testElf(0x0010_2000L to 16, 0x0010_1FF0L to 16, 0x0020_0000L to 0))
        )
    }

    @Test
    fun refusesWhatTheFlasherRefuses() {
        assertNull(inspect(ByteArray(0)))
        assertNull(inspect("not a firmware".toByteArray()))
        assertNull(inspect(testElf(0x0010_2000L to 64, machine = 62)))
        assertNull(inspect(testElf(0x0010_2000L to 64, type = 3)))
        assertNull(inspect(testElf()))
        // the segment's data is cut off
        assertNull(inspect(FULLIMAGE_ELF.copyOf(FULLIMAGE_ELF.size - 1)))
        assertNull(ElfImage.inspect(File(temp.root, "missing")))
    }
}
