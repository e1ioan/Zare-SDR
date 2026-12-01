package dev.carpathian.sdr.core

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import org.junit.Assume.assumeTrue

class WavDescriptorTest {
    private fun openHandles(file: File): Int =
        File("/proc/self/fd").listFiles().orEmpty().count {
            runCatching { Files.readSymbolicLink(it.toPath()).toString() }.getOrNull() ==
                file.absolutePath
        }

    @Test
    fun failedOpensReleaseTheFileImmediately() {
        val full = File("/dev/full")
        assumeTrue(full.exists() && File("/proc/self/fd").isDirectory)
        val bad = Files.createTempFile("truncated", ".wav").toFile()
        try {
            val fullBefore = openHandles(full)
            repeat(24) {
                assertFails { PcmWavWriter(full).use {} }
                assertFails { WavPcmReader(bad).use {} }
            }
            assertEquals(fullBefore, openHandles(full))
            assertEquals(0, openHandles(bad))
        } finally {
            bad.delete()
        }
    }
}
