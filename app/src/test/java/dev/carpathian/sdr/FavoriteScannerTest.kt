package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class FavoriteScannerTest {
    private fun c(id: String) =
        Channel(id, id, 146000000L + id.first().code * 12500, DemodMode.NFM, 12500, favorite = true)

    private val base =
        StationPreset("current", "Current", RadioConfig(146000000), ReceiverSettings(DemodMode.NFM))

    private class Fake(private val base: StationPreset) : ScanBackend {
        val flow = MutableStateFlow<ChannelObservation?>(null)
        override val observations = flow.asStateFlow()
        var clock = 1000L
        var muted = false
        var watchers = 0
        var autoSignal = true
        var issue: String? = null
        var continueError: String? = null
        var delayed: CompletableDeferred<Unit>? = null
        val requests = mutableListOf<String>()
        var expected: ScanTuned? = null
        val reject = mutableSetOf<String>()

        override fun nowMs() = clock

        override fun startIssue() = issue

        override fun continueIssue() = continueError

        override fun watch(): () -> Unit {
            watchers++
            return { watchers-- }
        }

        override fun mute(value: Boolean) {
            muted = value
        }

        override fun callActive(channel: Channel) = false

        override suspend fun apply(channel: Channel, permitted: () -> Boolean): ScanTuned {
            requests += channel.id
            delayed?.await()
            check(permitted())
            check(channel.id !in reject) { "Unsupported saved rate" }
            val p = channel.resolve(base)
            val t = ScanTuned(ChannelRecallReceipt(channel, p), 1, ScanHop.NCO, clock)
            expected = t
            clock++
            if (autoSignal) signal(-110f)
            return t
        }

        fun signal(level: Float, source: Long = 1, epoch: Long = 1, inputMs: Long = clock) {
            val t = expected ?: return
            flow.value =
                ChannelObservation(
                    source,
                    0,
                    1,
                    epoch,
                    t.receipt.channel.freqHz,
                    0,
                    t.receipt.preset.receiver,
                    clock,
                    level,
                    inputMs,
                )
        }

        override fun current(observation: ChannelObservation, tuned: ScanTuned) =
            observation.source == tuned.source &&
                observation.frequencyHz == tuned.receipt.channel.freqHz &&
                observation.timeMs > tuned.requestedAt
    }

    private suspend fun settle() {
        repeat(8) { yield() }
    }

    private suspend fun ready(scanner: FavoriteScanner, id: String) =
        withTimeout(2000) { scanner.state.first { it.active && it.ready && it.channel?.id == id } }

    private suspend fun tick(fake: Fake, ms: Long, level: Float = -110f) {
        fake.clock += ms
        fake.signal(level)
        settle()
    }

    @Test
    fun quietChannelsAdvanceAndSkipRevisitsNextSweep() =
        runBlocking<Unit> {
            val fake = Fake(base)
            val scanner = FavoriteScanner()
            scanner.attach(this) { fake }
            try {
                scanner.start(listOf(c("a"), c("b")), FavoriteScanOptions(), base)
                ready(scanner, "a")
                tick(fake, 200)
                tick(fake, 200)
                ready(scanner, "b")
                scanner.command(ScanCommand.SKIP)
                ready(scanner, "a")
                assertEquals(listOf("a", "b", "a"), fake.requests)
            } finally {
                scanner.stop()
                settle()
            }
            assertFalse(fake.muted)
            assertEquals(0, fake.watchers)
        }

    @Test
    fun activityPausesAndResumesOnlyAfterQuietDelay() =
        runBlocking<Unit> {
            val fake = Fake(base)
            val scanner = FavoriteScanner()
            scanner.attach(this) { fake }
            try {
                scanner.start(listOf(c("a"), c("b")), FavoriteScanOptions(resumeMs = 1000), base)
                ready(scanner, "a")
                tick(fake, 100, -50f)
                tick(fake, 100, -50f)
                assertTrue(scanner.state.value.status.startsWith("Receiving"))
                assertFalse(fake.muted)
                repeat(4) { tick(fake, 200) }
                assertEquals(listOf("a"), fake.requests)
                tick(fake, 200)
                ready(scanner, "b")
            } finally {
                scanner.stop()
                settle()
            }
        }

    @Test
    fun manualHoldSkipAndLockoutRemainAvailableDuringScan() =
        runBlocking<Unit> {
            val fake = Fake(base)
            val scanner = FavoriteScanner()
            scanner.attach(this) { fake }
            try {
                scanner.start(listOf(c("a"), c("b")), FavoriteScanOptions(), base)
                ready(scanner, "a")
                scanner.command(ScanCommand.HOLD)
                settle()
                repeat(4) { tick(fake, 200) }
                assertTrue(scanner.state.value.manualHold)
                assertEquals(listOf("a"), fake.requests)
                scanner.command(ScanCommand.LOCKOUT)
                ready(scanner, "b")
                assertEquals(setOf("a"), scanner.state.value.lockouts)
                tick(fake, 200)
                tick(fake, 200)
                settle()
                assertEquals(listOf("a", "b", "b"), fake.requests)
                scanner.command(ScanCommand.LOCKOUT)
                withTimeout(2000) { scanner.state.first { !it.active } }
                assertTrue(scanner.state.value.status.contains("No eligible"))
                assertTrue(scanner.state.value.lockouts.isEmpty())
            } finally {
                scanner.stop()
                settle()
            }
        }

    @Test
    fun stopDuringApplyPreventsLateReadyOrAnotherHop() =
        runBlocking<Unit> {
            val fake = Fake(base)
            fake.delayed = CompletableDeferred()
            val scanner = FavoriteScanner()
            scanner.attach(this) { fake }
            scanner.start(listOf(c("a"), c("b")), FavoriteScanOptions(), base)
            settle()
            assertEquals(listOf("a"), fake.requests)
            scanner.stop("Manual tuning")
            fake.delayed!!.complete(Unit)
            settle()
            assertFalse(scanner.state.value.active)
            assertNull(scanner.state.value.receipt)
            assertEquals("Manual tuning", scanner.state.value.status)
            assertEquals(listOf("a"), fake.requests)
            assertFalse(fake.muted)
            assertEquals(0, fake.watchers)
        }

    @Test
    fun sourceBoundariesAndRecordingStopRatherThanMasqueradingAsQuietRf() =
        runBlocking<Unit> {
            for (boundary in listOf(true, false)) {
                val fake = Fake(base)
                val scanner = FavoriteScanner()
                scanner.attach(this) { fake }
                try {
                    scanner.start(listOf(c("a"), c("b")), FavoriteScanOptions(), base)
                    ready(scanner, "a")
                    fake.clock += 100
                    if (boundary) fake.signal(-110f, epoch = 2)
                    else {
                        fake.continueError = "Recording started"
                        fake.signal(-110f)
                    }
                    withTimeout(2000) { scanner.state.first { !it.active } }
                    assertEquals(listOf("a"), fake.requests)
                    assertFalse(fake.muted)
                } finally {
                    scanner.stop()
                    settle()
                }
            }
        }

    @Test
    fun invalidChannelIsVisibleAndDoesNotBlockOtherFavorites() =
        runBlocking<Unit> {
            val fake = Fake(base)
            fake.reject += "a"
            val scanner = FavoriteScanner()
            scanner.attach(this) { fake }
            try {
                scanner.start(listOf(c("a"), c("b")), FavoriteScanOptions(), base)
                ready(scanner, "b")
                assertEquals("Unsupported saved rate", scanner.state.value.skipped["a"])
                assertEquals(listOf("a", "b"), fake.requests)
            } finally {
                scanner.stop()
                settle()
            }
        }

    @Test
    fun aStalledFeedCannotCompleteAnObservationWindowOrQuietDelay() =
        runBlocking<Unit> {
            val fake = Fake(base)
            val scanner = FavoriteScanner()
            scanner.attach(this) { fake }
            try {
                scanner.start(listOf(c("a"), c("b")), FavoriteScanOptions(), base)
                ready(scanner, "a")
                fake.clock += 1000
                scanner.command(ScanCommand.RESUME)
                settle()
                assertEquals(listOf("a"), fake.requests)
                assertTrue(scanner.state.value.active)
                fake.clock += 600
                scanner.command(ScanCommand.RESUME)
                withTimeout(2000) { scanner.state.first { !it.active } }
                assertTrue(scanner.state.value.status.contains("stalled"))
                assertEquals(listOf("a"), fake.requests)
            } finally {
                scanner.stop()
                settle()
            }
        }

    @Test
    fun staleSourceCannotStartObservationAndChangingSourceStopsAnActiveProbe() =
        runBlocking<Unit> {
            val fake = Fake(base)
            fake.autoSignal = false
            val scanner = FavoriteScanner()
            scanner.attach(this) { fake }
            try {
                scanner.start(listOf(c("a"), c("b")), FavoriteScanOptions(), base)
                settle()
                fake.signal(-20f, source = 99)
                settle()
                assertFalse(scanner.state.value.ready)
                assertTrue(fake.muted)
                fake.clock++
                fake.signal(-110f)
                ready(scanner, "a")
                fake.clock++
                fake.signal(-20f, source = 99)
                withTimeout(2000) { scanner.state.first { !it.active } }
                assertEquals(listOf("a"), fake.requests)
                assertTrue(scanner.state.value.status.contains("input changed"))
            } finally {
                scanner.stop()
                settle()
            }
        }

    @Test
    fun restartingCannotBeUnmutedByAnOldSessionsFinallyBlock() =
        runBlocking<Unit> {
            val first = Fake(base)
            val second = Fake(base)
            var next = first
            val scanner = FavoriteScanner()
            scanner.attach(this) { next }
            try {
                scanner.start(listOf(c("a")), FavoriteScanOptions(), base)
                ready(scanner, "a")
                scanner.command(ScanCommand.LOCKOUT)
                settle()
                scanner.stop()
                next = second
                scanner.start(listOf(c("a")), FavoriteScanOptions(), base)
                ready(scanner, "a")
                settle()
                assertTrue(second.muted)
                assertEquals(0, first.watchers)
                assertEquals(1, second.watchers)
                assertTrue(scanner.state.value.lockouts.isEmpty())
            } finally {
                scanner.stop()
                settle()
            }
        }

    @Test
    fun observationWindowUsesInputClockRatherThanDeliveryDelay() =
        runBlocking<Unit> {
            val fake = Fake(base)
            val scanner = FavoriteScanner()
            scanner.attach(this) { fake }
            try {
                scanner.start(listOf(c("a"), c("b")), FavoriteScanOptions(), base)
                ready(scanner, "a")
                val origin = fake.flow.value!!.inputMs
                fake.clock += 200
                fake.signal(-110f, inputMs = origin + 100)
                settle()
                fake.clock += 200
                fake.signal(-110f, inputMs = origin + 200)
                settle()
                assertEquals(listOf("a"), fake.requests) // 400 ms wall time is only 200 ms input.
                fake.clock += 100
                fake.signal(-110f, inputMs = origin + 400)
                ready(scanner, "b")
            } finally {
                scanner.stop()
                settle()
            }
        }

    @Test
    fun excludedOnlyListShowsReasonsAndDoesNotRecordUndoOrStartBackend() =
        runBlocking<Unit> {
            val fake = Fake(base)
            val scanner = FavoriteScanner()
            scanner.attach(this) { fake }
            var snapshots = 0
            assertTrue(
                runCatching {
                        scanner.start(
                            listOf(c("a").copy(decoder = "APRS")),
                            FavoriteScanOptions(),
                            base,
                        ) {
                            snapshots++
                        }
                    }
                    .isFailure
            )
            assertEquals(0, snapshots)
            assertTrue(fake.requests.isEmpty())
            assertTrue(scanner.state.value.skipped.getValue("a").contains("voice-only"))
            assertFalse(scanner.state.value.active)
        }
}
