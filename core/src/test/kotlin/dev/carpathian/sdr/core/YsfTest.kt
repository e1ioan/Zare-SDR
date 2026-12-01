package dev.carpathian.sdr.core

import dev.carpathian.sdr.core.decoders.*
import kotlin.test.*

class YsfTest {
    private val rate = 250000
    private val id = "CQ        TEST1     ".toByteArray()
    private val relay = "DOWN      UP        ".toByteArray()
    private val gps =
        byteArrayOf(
                0,
                0x22,
                0x62,
                0,
                0x28,
                0x54,
                0x51,
                0x50,
                0x59,
                0x55,
                0x50,
                0x7e,
                0x40,
                0x35,
                3,
                0,
                0,
                0,
                0,
                0,
            )
            .also { b -> b[15] = (0..14).sumOf { b[it].toInt() }.toByte() }

    private fun frame(
        fi: Int = 1,
        dt: Int = 2,
        fn: Int = 0,
        ft: Int = 7,
        a: ByteArray? = null,
        b: ByteArray? = null,
        bn: Int = 0,
        bt: Int = 0,
        cm: Int = 0,
    ) = YsfFrame(fi, cm, bn, bt, fn, ft, dt, 42, a, b)

    @Test
    fun groupIdIsShownOnlyForEnabledTwoDigitCodes() {
        for (code in listOf(0, 9, 42, 99, 100, 127, 128, 170)) {
            val wire = ByteArray(46)
            wire[3] = code.toByte()
            assertEquals(code.takeIf { it <= 99 }, YsfFrame.fromNative(wire).dg)
        }
    }

    @Test
    fun damagedRepeatedCallerIdentityCannotAttributeNewPosition() {
        val events =
            run(
                listOf(
                    frame(0, 0, a = id, b = relay),
                    frame(dt = 0, fn = 0, ft = 3),
                    frame(dt = 0, fn = 1, ft = 3, a = relay),
                    frame(dt = 0, fn = 2, ft = 3, a = ByteArray(20)),
                    frame(dt = 0, fn = 3, ft = 3, a = gps),
                )
            )
        val report = events.filterIsInstance<YsfEvent.Data>().single()
        assertNull(report.identity.source)
        assertNull(report.fix)
    }

    @Test
    fun admissionUsesActualSpan() {
        val signal = DecoderSignal(433000000, 433000000, rate, 160000, DemodMode.NFM)
        for (sign in listOf(-1, 1)) {
            fun ok(hz: Int) =
                DecoderEligibility.match("YSF", signal.copy(listening = signal.center + sign * hz))
                    .eligible
            assertTrue(ok(12345))
            assertTrue(ok(73750))
            assertFalse(ok(73751))
        }
        assertFalse(DecoderEligibility.match("YSF", signal.copy(audioOnly = true)).eligible)
        assertFalse(DecoderEligibility.match("YSF", signal.copy(bandwidth = 12499)).eligible)
    }

    private fun run(frames: List<YsfFrame>): List<YsfEvent> {
        val p = YsfProtocol(rate)
        val events = mutableListOf<YsfEvent>()
        for ((i, f) in frames.withIndex()) p.accept(f, i * (rate / 10L), events::add)
        p.end(false, events::add)
        p.end(false, events::add)
        return events
    }

    @Test
    fun independentShortGpsAndIntegrity() {
        val good = assertNotNull(YsfGps.parse(gps))
        // YSFGateway's network writer intercepted on the same encoded frames.
        assertEquals(41.158333, good.latitude, .000001)
        assertEquals(-8.604167, good.longitude, .000001)
        assertNull(YsfGps.parse(gps.copyOf(15)))
        assertNull(YsfGps.parse(gps.copyOf().also { it[15] = 0 }))
        for ((index, value) in listOf(1 to 0x47, 7 to 0x59, 12 to 0x7f, 8 to 0x6e)) {
            val wrong = gps.copyOf()
            wrong[index] = value.toByte()
            wrong[15] = (0..14).sumOf { wrong[it].toInt() }.toByte()
            assertNull(YsfGps.parse(wrong))
        }
    }

    @Test
    fun voiceTypesSwitchAndVerifiedPositionNeedsCompleteSource() {
        val half = listOf(frame(0, 0, a = id, b = relay), frame(dt = 0, fn = 0, ft = 0, a = id))
        val roll =
            (0..7).map { n ->
                frame(
                    fn = n,
                    a =
                        when (n) {
                            0 -> id.copyOfRange(0, 10)
                            1 -> id.copyOfRange(10, 20)
                            6 -> gps.copyOfRange(0, 10)
                            7 -> gps.copyOfRange(10, 20)
                            else -> "          ".toByteArray()
                        },
                )
            }
        val normal = run(half + roll)
        assertEquals(1, normal.filterIsInstance<YsfEvent.End>().size)
        assertNotNull(normal.filterIsInstance<YsfEvent.Data>().single().fix)
        for (broken in
            listOf(
                roll.filterIndexed { i, _ -> i != 6 },
                roll.toMutableList().also { it[6] = it[6].copy(first = null) },
                roll.take(6) + roll[7] + roll[6],
                roll.toMutableList().also { it[1] = it[1].copy(first = null) },
            )) {
            assertTrue(run(broken).filterIsInstance<YsfEvent.Data>().none { it.fix != null })
        }
        val late = run(listOf(frame(fn = 7, a = gps.copyOfRange(10, 20))))
        assertNull(late.filterIsInstance<YsfEvent.Frame>().single().identity.source)
    }

    @Test
    fun adjacentCallersAndRadioIdsStaySeparate() {
        val broadcast = run(listOf(frame(0, 2, a = "**********TEST1     ".toByteArray())))
        assertEquals(
            "**********",
            broadcast.filterIsInstance<YsfEvent.Frame>().single().identity.destination,
        )
        val events =
            run(
                listOf(
                    frame(0, 0, a = id, b = relay),
                    frame(dt = 0, fn = 0, a = id),
                    frame(0, 1, a = "0001300042TEST2     ".toByteArray(), b = relay, cm = 1),
                    frame(2, 1, a = "0001300042TEST2     ".toByteArray(), cm = 1),
                    frame(2, 1, a = null, cm = 1),
                    frame(fn = 3, a = null),
                )
            )
        val fields = events.filterIsInstance<YsfEvent.Frame>()
        assertEquals("TEST1", fields[0].identity.source)
        assertEquals("TEST2", fields[2].identity.source)
        assertEquals("00042", fields[2].identity.sourceId)
        assertEquals("00013", fields[2].identity.destinationId)
        assertNull(fields[2].identity.destination)
        assertNull(fields.last().identity.source)
        assertEquals(3, events.count { it is YsfEvent.End })
    }

    @Test
    fun multiBlockDataRejectsLostChangedOrReorderedContributors() {
        val frames =
            (0..1).flatMap { n ->
                listOf(
                    frame(dt = 1, fn = 0, ft = 2, a = id, b = relay, bn = n, bt = 1),
                    frame(
                        dt = 1,
                        fn = 1,
                        ft = 2,
                        a = ByteArray(20),
                        b = ByteArray(20) { (n + 1).toByte() },
                        bn = n,
                        bt = 1,
                    ),
                    frame(
                        dt = 1,
                        fn = 2,
                        ft = 2,
                        a = ByteArray(20) { 3 },
                        b = ByteArray(20) { 4 },
                        bn = n,
                        bt = 1,
                    ),
                )
            }
        val data = run(frames).filterIsInstance<YsfEvent.Data>().single().bytes
        assertEquals(120, data.size)
        assertEquals(2, data[60].toInt())
        for (bad in
            listOf(
                frames.filterIndexed { i, _ -> i != 2 },
                frames.toMutableList().also { it[2] = it[2].copy(second = null) },
                frames.toMutableList().also {
                    it[3] = it[3].copy(first = "CQ        OTHER     ".toByteArray())
                },
                frames.toMutableList().also { it[4] = it[4].copy(bn = 0) },
            )) {
            assertTrue(run(bad).none { it is YsfEvent.Data })
        }
    }
}
