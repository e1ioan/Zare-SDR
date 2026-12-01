package dev.carpathian.sdr

import org.junit.Assert.*
import org.junit.Test

class PoolRouteTest {
    private class Harness : PoolRoute.Reader {
        val events = mutableListOf<String>()
        val batches = ArrayDeque<PoolRoute.Stamp>()
        var selection = 0
        var nativeEpoch = 1L
        var atFence = false
        var delivery: (() -> Boolean)? = null

        val route = PoolRoute(
            name = "test",
            selection = { selection },
            attach = { events += "attach:$it"; this },
            currentInput = { generation, _ -> generation == selection },
            onError = { error(it) },
        )

        fun start() {
            route.startOnOwner()
            assertFalse(route.poll())
            assertTrue(route.awaitReady())
        }

        fun push(epoch: Long = nativeEpoch, generation: Int = selection) {
            batches.addLast(PoolRoute.Stamp(epoch, generation, 100L))
        }

        override fun read() = batches.removeFirstOrNull()
        override fun current(epoch: Long) = epoch == nativeEpoch
        override fun epoch() = nativeEpoch
        override fun reached(fence: PoolRoute.Fence): Boolean {
            events += "progress:${fence.through}"
            return atFence
        }
        override fun deliver(stamp: PoolRoute.Stamp, current: () -> Boolean) {
            assertTrue(current())
            delivery = current
            events += "deliver:${stamp.epoch}"
        }
        override fun gap() { events += "gap" }
        override fun finish(current: (() -> Boolean)?): Boolean {
            assertTrue(checkNotNull(current)())
            events += "finish"
            return true
        }
        override fun retire() { events += "retire" }
        override fun detach(): Boolean { events += "detach"; return true }
        override fun release() { events += "release" }
    }

    @Test fun startAndRetuneReplaceTheBindingBeforeReading() = with(Harness()) {
        start()
        push()
        assertTrue(route.poll())
        val old = checkNotNull(delivery)
        selection++
        assertFalse(old())
        push(generation = 0)
        push()
        assertTrue(route.poll())
        assertTrue(route.poll())
        assertEquals(
            listOf("attach:0", "deliver:1", "retire", "detach", "release", "attach:1", "deliver:1"),
            events,
        )
        route.closeOnOwner()
    }

    @Test fun stopInvalidatesACopiedDeliveryBeforeDetach() = with(Harness()) {
        start()
        push()
        assertTrue(route.poll())
        route.stop()
        assertFalse(checkNotNull(delivery)())
        assertFalse(route.poll())
        assertTrue(route.isClosed)
        assertEquals(listOf("retire", "detach", "release"), events.takeLast(3))
    }

    @Test fun eofWaitsForProgressAndDrainsBeforeSealing() = with(Harness()) {
        start()
        route.requestEnd(PoolRoute.Fence(0, 8))
        assertFalse(route.poll())
        assertFalse(route.isClosed)
        push()
        atFence = true
        assertTrue(route.poll())
        assertFalse(route.poll())
        assertTrue(route.isClosed)
        assertEquals(
            listOf("attach:0", "progress:8", "progress:8", "detach", "deliver:1", "finish", "retire", "release"),
            events,
        )
        nativeEpoch++
        assertTrue(checkNotNull(delivery)())
        route.stop()
        assertFalse(checkNotNull(delivery)())
    }

    @Test fun overflowRetiresCurrencyEvenWithoutNewOutput() = with(Harness()) {
        start()
        push()
        assertTrue(route.poll())
        val stale = checkNotNull(delivery)
        nativeEpoch++
        assertFalse(stale())
        assertFalse(route.poll())
        push(epoch = 1)
        push()
        assertTrue(route.poll())
        assertTrue(route.poll())
        assertEquals(listOf("attach:0", "deliver:1", "gap", "deliver:2"), events)
        route.requestEnd(null)
        assertFalse(route.poll())
        assertTrue(checkNotNull(delivery)())
        assertFalse(stale())
    }

    @Test fun aLocatedPcmGapResetsContinuityWithinTheSameEpoch() = with(Harness()) {
        start()
        batches += PoolRoute.Stamp(1, 0, 100, first = 0, through = 4)
        batches += PoolRoute.Stamp(1, 0, 100, first = 4, through = 8)
        batches += PoolRoute.Stamp(1, 0, 100, first = 12, through = 16)
        repeat(3) { assertTrue(route.poll()) }
        assertEquals(listOf("attach:0", "deliver:1", "deliver:1", "gap", "deliver:1"), events)
        route.closeOnOwner()
    }
}
