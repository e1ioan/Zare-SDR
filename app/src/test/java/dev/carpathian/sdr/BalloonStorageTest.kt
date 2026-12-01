package dev.carpathian.sdr

import org.junit.Assert.*
import org.junit.Test

class BalloonStorageTest {
    @Test
    fun budgetAndDeviceReserveAreIndependent() {
        val mib = 1024L * 1024
        DecodedImageStorage(300 * mib, 2048 * mib, 1024 * mib).requireRoom(8 * mib)
        assertThrows(IllegalStateException::class.java) {
            DecodedImageStorage(2047 * mib, 2048 * mib, 1024 * mib).requireRoom(2 * mib)
        }
        assertThrows(IllegalStateException::class.java) {
            DecodedImageStorage(0, 2048 * mib, 257 * mib).requireRoom(2 * mib)
        }
        assertTrue(DecodedImageStorage(1800 * mib, 2048 * mib, 1024 * mib).warning.isNotEmpty())
        assertTrue(DecodedImageStorage(0, 2048 * mib, 300 * mib).warning.isNotEmpty())
        assertEquals("", DecodedImageStorage(300 * mib, 2048 * mib, 1024 * mib).warning)
    }
}
