package dev.carpathian.sdr

import dev.carpathian.sdr.core.BorrowedIqBlock
import dev.carpathian.sdr.core.SampleFormat
import dev.carpathian.sdr.core.SigMfArchive
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordedIqImportTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun lowSpaceKeepsReserveAndAnImportCanBeRetried() {
        val bytes = ByteArrayOutputStream()
        val format = SampleFormat.CU8
        SigMfArchive.write(bytes, 1, format, 2_048_000, "Test", "Zare") { writer ->
            writer.write(BorrowedIqBlock(byteArrayOf(0, 0), 2, format, 0L), 92_500_000L)
        }
        val archive = bytes.toByteArray()
        val folder = temp.newFolder("recordings")
        var available = 16_000_000L + archive.size - 1
        val directory =
            object : File(folder.path) {
                override fun getUsableSpace(): Long = available
            }
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                importRecordedIq(archive.inputStream(), directory, "sample.sigmf")
            }
        assertEquals("Insufficient storage for SigMF import", error.message)
        assertTrue(folder.listFiles()!!.isEmpty())

        available++
        importRecordedIq(archive.inputStream(), directory, "sample.sigmf")
        val saved = folder.listFiles()!!.single()
        assertEquals("sigmf", saved.extension)
        assertEquals(1L, SigMfArchive.inspect(saved).recording.samples)
    }
}
