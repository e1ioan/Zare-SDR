package dev.carpathian.sdr.core.decoders.ais

import kotlin.test.*

class AisStateTest {
    private fun events() = AisTestData.events().filter { it.channel == AisChannel.A }

    @Test
    fun staticIdentityAndPartBDoNotRefreshOrErasePositionTime() {
        val events = events()
        val store = AisVessels()
        val dynamic = events.first { it.message.type == 1 }
        store.accept(dynamic)
        val pos = store.snapshot().single().lastPosition
        store.accept(events.first { it.message.type == 5 })
        var v = store.snapshot().single()
        assertEquals(pos, v.lastPosition)
        assertEquals("ZARE TEST", v.name?.value)
        assertEquals("CTTEST", v.callsign?.value)
        val partB =
            events.first { it.message.type == 24 && (it.report as AisReport.Static).part == 1 }
        store.accept(partB)
        v = store.snapshot().single()
        assertEquals(pos, v.lastPosition)
        assertEquals("ZARE TEST", v.name?.value)
        assertEquals(36, v.shipType?.value)
        assertEquals(partB.observedSample, v.callsign?.observedSample)
    }

    @Test
    fun partAAndBMergeInEitherArrivalOrderWithoutTransportAssembly() {
        val parts = events().filter { it.message.type == 24 }
        for (order in listOf(parts, parts.reversed())) {
            val store = AisVessels()
            order.forEach { store.accept(it.copy(observedSample = 1000)) }
            val v = store.snapshot().single()
            assertEquals("PORTO TEST", v.name?.value)
            assertEquals("CTTEST", v.callsign?.value)
            assertEquals(36, v.shipType?.value)
            assertNull(v.lastPosition)
        }
    }

    @Test
    fun unknownPositionAndLateStaticRetainOriginalPositionClock() {
        val base = events().first()
        val store = AisVessels()
        store.accept(base)
        val unknown = AisTestData.vectors().getValue("unknown")
        store.accept(
            base.copy(
                observedSample = base.observedSample + 100,
                message = unknown,
                report = AisParser.parse(unknown),
            )
        )
        val v = store.snapshot().single()
        assertEquals(base.observedSample, v.lastPosition?.observedSample)
        assertNull(v.dynamic?.value?.position)
        val before = v
        store.accept(base.copy(observedSample = base.observedSample - 1))
        assertEquals(before, store.snapshot().single())
    }

    @Test
    fun boundedNamespacesUnknownFieldClearingAndNonVesselClassification() {
        val base = events().first()
        val store = AisVessels(2)
        store.accept(base)
        store.accept(base.copy(source = base.source.copy(sourceId = "recording")))
        assertEquals(2, store.snapshot().size)
        val aux = AisTestData.vectors().getValue("auxiliary")
        store.accept(
            base.copy(
                message = aux,
                report = AisParser.parse(aux),
                observedSample = base.observedSample + 1,
            )
        )
        assertEquals(2, store.snapshot().size)
        assertEquals(AisEntityKind.AUXILIARY_CRAFT, store.snapshot().last().kind)
        val unsupported = events().first { it.message.type == 14 }
        val empty = AisVessels()
        empty.accept(unsupported)
        assertTrue(empty.snapshot().isEmpty())
        val named = events().first { it.message.type == 5 }
        empty.accept(named)
        val clear = AisTestData.vectors().getValue("static-unknown")
        empty.accept(
            named.copy(
                observedSample = named.observedSample + 1,
                message = clear,
                report = AisParser.parse(clear),
            )
        )
        assertNull(empty.snapshot().single().name?.value)
        val safety = (base.report as AisReport.Dynamic).copy(navigationStatus = 14)
        val ss = AisVessels()
        ss.accept(base.copy(report = safety))
        assertEquals(AisEntityKind.SAFETY_DEVICE, ss.snapshot().single().kind)
    }
}
