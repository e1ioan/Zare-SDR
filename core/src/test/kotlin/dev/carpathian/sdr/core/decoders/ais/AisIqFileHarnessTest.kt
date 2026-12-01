package dev.carpathian.sdr.core.decoders.ais

import java.io.*
import kotlin.test.*

class AisIqFileHarnessTest {
    @Test
    fun eachChannelIndividuallyMatchesReferencePayloads() {
        for (channel in AisChannel.entries) {
            val events =
                AisTestData.decode(AisTestData.raw("only-${channel.nmea}-1024000"), 1024000)
            assertEquals(
                AisTestData.expected().filter { it.startsWith(channel.nmea + ":") },
                events
                    .map { it.channel.nmea + ":" + AisTestData.hex(it.message.copyWire()) }
                    .sorted(),
            )
        }
    }

    @Test
    fun hardwareCenterOffsetIsNotTheListeningCursor() {
        val data = AisTestData.raw("dual-1024000")
        val rotated = ByteArray(data.size)
        val angle = -2 * Math.PI * 5000 / 1024000
        val c = kotlin.math.cos(angle)
        val s = kotlin.math.sin(angle)
        var r = 1.0
        var i = 0.0
        for (n in 0 until data.size / 2) {
            val x = (data[2 * n].toInt() and 255) - 127.5
            val y = (data[2 * n + 1].toInt() and 255) - 127.5
            rotated[2 * n] =
                kotlin.math.round((127.5 + x * r - y * i).coerceIn(0.0, 255.0)).toInt().toByte()
            rotated[2 * n + 1] =
                kotlin.math.round((127.5 + y * r + x * i).coerceIn(0.0, 255.0)).toInt().toByte()
            val nr = r * c - i * s
            i = i * c + r * s
            r = nr
        }
        val source = AisIqSource("shifted", "one", 1024000, 162005000)
        val events = AisTestData.decode(rotated, 1024000, source = source)
        assertEquals(
            AisTestData.expected(),
            events.map { it.channel.nmea + ":" + AisTestData.hex(it.message.copyWire()) }.sorted(),
        )
        assertEquals(setOf(-30000L, 20000L), events.map { it.channelOffsetHz }.toSet())
    }
}
