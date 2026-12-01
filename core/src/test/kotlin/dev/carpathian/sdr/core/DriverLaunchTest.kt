package dev.carpathian.sdr.core

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.*
import org.junit.Test

class DriverLaunchTest {
    @Test
    fun excludesAnOccupiedLoopbackPortAndReleasesTheChosenEndpoint() {
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, loopback).use { occupied ->
            val chosen = DriverLaunch.availablePort()
            assertNotEquals(occupied.localPort, chosen)
            ServerSocket(chosen, 1, loopback).use { assertEquals(chosen, it.localPort) }
        }
    }

    @Test
    fun failingPhoneConfigurationHasPlainIntegerArgumentsAtBothRates() {
        for (rate in RtlCapabilities.rates) {
            val uri = DriverLaunch.uri(61234, RadioConfig(97_216_545, rate))
            val args =
                uri.removePrefix("iqsrc://").split(" ").chunked(2).associate { it[0] to it[1] }
            assertEquals("127.0.0.1", args["-a"])
            assertEquals(61234, args["-p"]!!.toInt())
            assertEquals(rate, args["-s"]!!.toInt())
            assertEquals(97_216_545L, args["-f"]!!.toLong())
            assertEquals(0, args["-g"]!!.toInt())
        }
        assertFailsWith<IllegalArgumentException> { DriverLaunch.uri(0, RadioConfig()) }
    }
}
