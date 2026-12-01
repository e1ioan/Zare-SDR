package dev.carpathian.sdr

import dev.carpathian.sdr.core.Channel
import dev.carpathian.sdr.core.StationPreset
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel as WakeChannel
import kotlinx.coroutines.flow.*

internal enum class ScanCommand {
    HOLD,
    RESUME,
    SKIP,
    LOCKOUT,
}

internal data class ScanHopTiming(
    val kind: ScanHop,
    val lastMs: Long,
    val count: Int,
    val totalMs: Long,
)

internal data class FavoriteScanState(
    val active: Boolean = false,
    val ready: Boolean = false,
    val manualHold: Boolean = false,
    val channel: Channel? = null,
    val position: Int = 0,
    val total: Int = 0,
    val status: String = "Scan off",
    val lockouts: Set<String> = emptySet(),
    val skipped: Map<String, String> = emptyMap(),
    val timings: List<ScanHopTiming> = emptyList(),
    val receipt: ChannelRecallReceipt? = null,
    val applied: Long = 0,
)

/**
 * One service-scoped scanner. Signal waits are conflated; commands are bounded and channel-tagged.
 */
internal class FavoriteScanner {
    private val gate = Any()
    private val generation = AtomicLong()
    private val mutable = MutableStateFlow(FavoriteScanState())
    val state = mutable.asStateFlow()
    private var scope: CoroutineScope? = null
    private var factory: ((StationPreset) -> ScanBackend)? = null
    private var backend: ScanBackend? = null
    private var job: Job? = null
    private val wake = WakeChannel<Unit>(WakeChannel.CONFLATED)
    private val commands = ArrayDeque<Pair<String, ScanCommand>>()

    fun attach(scope: CoroutineScope, factory: (StationPreset) -> ScanBackend) {
        this.scope = scope
        this.factory = factory
    }

    fun detach() {
        stop("Receiver service stopped")
        scope = null
        factory = null
    }

    fun stop(reason: String = "Scan stopped") =
        synchronized(gate) {
            generation.incrementAndGet()
            job?.cancel()
            job = null
            backend?.mute(false)
            backend = null
            commands.clear()
            mutable.value =
                mutable.value.copy(
                    active = false,
                    ready = false,
                    manualHold = false,
                    lockouts = emptySet(),
                    status = if (mutable.value.active) reason else mutable.value.status,
                )
        }

    fun command(command: ScanCommand) =
        synchronized(gate) {
            val s = state.value
            val id = s.channel?.id ?: return@synchronized
            if (!s.active || !s.ready || commands.size >= 16) return@synchronized
            commands.addLast(id to command)
            wake.trySend(Unit)
        }

    private fun publish(token: Long, change: (FavoriteScanState) -> FavoriteScanState) =
        synchronized(gate) { if (generation.get() == token) mutable.value = change(mutable.value) }

    fun start(
        channels: List<Channel>,
        options: FavoriteScanOptions,
        base: StationPreset,
        beforeStart: () -> Unit = {},
    ) {
        val owner = checkNotNull(scope) { "Start a live receiver first" }
        val next = checkNotNull(factory)(base)
        next.startIssue()?.let { error(it) }
        val session = FavoriteScanCursor(channels, options)
        if (session.channels.none { it.id !in session.excluded }) {
            synchronized(gate) {
                if (!state.value.active)
                    mutable.value =
                        FavoriteScanState(
                            total = session.channels.size,
                            skipped = session.excluded.toMap(),
                            status = "No eligible favorites",
                        )
            }
            error("No eligible favorites. Check scan settings and favorite channels.")
        }
        beforeStart()
        synchronized(gate) {
            stop()
            val token = generation.incrementAndGet()
            backend = next
            mutable.value =
                FavoriteScanState(
                    active = true,
                    total = session.channels.size,
                    status = "Starting scan",
                    skipped = session.excluded.toMap(),
                )
            job = owner.launch { run(token, session, next) }
        }
    }

    private suspend fun run(token: Long, cursor: FavoriteScanCursor, input: ScanBackend) =
        coroutineScope {
            val release = input.watch()
            val notifier = launch { input.observations.collect { wake.trySend(Unit) } }
            val valid = { generation.get() == token && state.value.active }
            try {
                while (isActive && generation.get() == token) {
                    input.continueIssue()?.let { error(it) }
                    val channel = cursor.next()
                    if (channel == null) {
                        publish(token) { it.copy(status = "No eligible channels remaining") }
                        break
                    }
                    input.mute(true)
                    publish(token) {
                        it.copy(
                            channel = channel,
                            position = cursor.position(),
                            ready = false,
                            manualHold = false,
                            status = "Tuning ${channel.name}",
                            lockouts = cursor.lockouts.toSet(),
                            skipped = cursor.excluded.toMap(),
                        )
                    }
                    val tuned =
                        try {
                            input.apply(channel, valid)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            cursor.exclude(channel.id, e.message ?: "Cannot apply channel")
                            publish(token) { it.copy(skipped = cursor.excluded.toMap()) }
                            continue
                        }
                    currentCoroutineContext().ensureActive()
                    // A successful command is not ready input. Wait for a fresh, current pool
                    // delivery.
                    val first =
                        withTimeout(15000) {
                            input.observations.filterNotNull().first {
                                generation.get() == token && input.current(it, tuned)
                            }
                        }
                    val readyAt = input.nowMs()
                    val tuneMs = (readyAt - tuned.requestedAt).coerceAtLeast(0)
                    input.ready(tuned, tuneMs)
                    publish(token) { old ->
                        val previous = old.timings.firstOrNull { it.kind == tuned.hop }
                        old.copy(
                            ready = true,
                            status = "Checking ${channel.name}",
                            receipt = tuned.receipt,
                            applied = old.applied + 1,
                            timings =
                                old.timings.filterNot { it.kind == tuned.hop } +
                                    ScanHopTiming(
                                        tuned.hop,
                                        tuneMs,
                                        (previous?.count ?: 0) + 1,
                                        (previous?.totalMs ?: 0) + tuneMs,
                                    ),
                        )
                    }
                    val activity = ScanActivityGate(cursor.options.threshold(channel).toFloat())
                    val deadline =
                        first.inputMs + cursor.options.observeMs(channel, tuned.hop == ScanHop.NCO)
                    var last = first.timeMs - 1
                    var lastInput = first.inputMs - 1
                    var lastFresh = readyAt
                    var held = false
                    var advance = false
                    while (!advance && isActive && generation.get() == token) {
                        val pending =
                            synchronized(gate) { commands.toList().also { commands.clear() } }
                        pending
                            .filter { it.first == channel.id }
                            .forEach { (_, action) ->
                                when (action) {
                                    ScanCommand.HOLD -> held = true
                                    ScanCommand.RESUME -> held = false
                                    ScanCommand.SKIP -> advance = true
                                    ScanCommand.LOCKOUT -> {
                                        cursor.lockout(channel.id)
                                        advance = true
                                    }
                                }
                            }
                        if (advance) break
                        input.continueIssue()?.let { error(it) }
                        val now = input.nowMs()
                        check(now - lastFresh < 1500) {
                            "Scan stopped: live input stalled or changed"
                        }
                        val observation = input.observations.value
                        if (observation != null && observation.timeMs > last) {
                            check(input.current(observation, tuned)) {
                                "Scan stopped: receiver input changed"
                            }
                            check(
                                observation.epoch == first.epoch &&
                                    observation.revision == first.revision &&
                                    observation.generation == first.generation &&
                                    observation.timeMs - last <= 500 && observation.inputMs - lastInput <= 500
                            ) {
                                "Scan stopped: live input boundary or interrupted observations"
                            }
                            check(observation.inputMs > lastInput) {
                                "Scan stopped: input clock changed"
                            }
                            last = observation.timeMs
                            lastInput = observation.inputMs
                            lastFresh = now
                            activity.observe(
                                lastInput,
                                observation.levelDbfs,
                                input.callActive(channel),
                            )
                        }
                        if (
                            !held &&
                                ((!activity.open && lastInput >= deadline) ||
                                    (activity.open &&
                                        activity.quietFor(lastInput) >=
                                            maxOf(50, cursor.options.resumeMs)))
                        )
                            break
                        input.mute(!held && !activity.audible)
                        publish(token) {
                            it.copy(
                                manualHold = held,
                                status =
                                    when {
                                        held -> "Hold · ${channel.name}"
                                        activity.audible -> "Receiving · ${channel.name}"
                                        activity.open -> "Waiting · ${channel.name}"
                                        else -> "Checking · ${channel.name}"
                                    },
                            )
                        }
                        // Observation and quiet windows advance only with fresh input, never a wall
                        // timer.
                        // The only timer here detects a stalled source; activity/commands signal
                        // the wait.
                        withTimeoutOrNull((1500 - (now - lastFresh)).coerceAtLeast(1)) {
                            wake.receive()
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (e is TimeoutCancellationException)
                    publish(token) {
                        it.copy(status = "Scan stopped: channel input did not become ready")
                    }
                else throw e
            } catch (e: Exception) {
                publish(token) { it.copy(status = e.message ?: "Scan failed") }
            } finally {
                notifier.cancel()
                release()
                synchronized(gate) {
                    if (generation.get() == token) {
                        input.mute(false)
                        backend = null
                        mutable.value =
                            mutable.value.copy(
                                active = false,
                                ready = false,
                                manualHold = false,
                                lockouts = emptySet(),
                            )
                    }
                }
            }
        }
}
