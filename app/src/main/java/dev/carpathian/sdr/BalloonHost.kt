package dev.carpathian.sdr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.carpathian.sdr.core.decoders.*
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

internal data class BalloonView(
    val enabled: Boolean = false,
    val profile: Int = BalloonMode.AUTO,
    val status: String = "Balloon stopped",
    val image: Bitmap? = null,
    val imageLabel: String = "",
    val liveKey: String = "",
    val liveTransport: String = "",
    val window: DecoderWindow = DecoderWindow.HIDDEN,
    val savedImage: String = "",
    val savedAt: Long = 0,
    val detectedProfile: Int = -1,
    val eligibleMask: Int = -1,
    val activeMask: Int = 0,
    val diagnosticsRunning: Boolean = false,
    val diagnosticsPhase: String = "",
    val stats: List<Long> = emptyList(),
    val messages: List<String> = emptyList(),
    val unsupported: Long = 0,
    val ssdvRejected: Long = 0,
    val ssdvLimited: Long = 0,
    val saveError: String = "",
    val pendingSaves: Int = 0,
    val storageWarning: String = "",
    val admissionPaused: Boolean = false,
    val pausedPackets: Long = 0,
    val targets: List<ReceivedTarget> = emptyList(),
    val workerStats: List<Long> = emptyList(),
    val workerCpuPercent: Double? = null,
    val processCpuPercent: Double? = null,
)

/** Service-owned control; all assembly/preview/storage work is confined to its pool reader. */
internal class BalloonHost {
    private val publication = Any()
    @Volatile private var liveSnapshot: SsdvLiveSnapshot? = null

    fun snapshotForAction() = liveSnapshot

    fun showWindow() {
        LiveImagePopupOwner.ssdv.value = true
        mutable.update { it.copy(window = DecoderWindow.WINDOW) }
    }

    fun minimizeWindow() {
        mutable.update { it.copy(window = DecoderWindow.MINIMIZED) }
    }

    fun dismissWindow() {
        mutable.update { it.copy(window = DecoderWindow.DISMISSED) }
    }

    fun maximizeWindow() {
        mutable.update {
            it.copy(
                window =
                    if (it.window == DecoderWindow.MAXIMIZED) DecoderWindow.WINDOW
                    else DecoderWindow.MAXIMIZED
            )
        }
    }

    private fun commit(ticket: Long, current: () -> Boolean, publish: () -> Unit): Boolean =
        synchronized(publication) {
            if (!this.current(ticket) || !current()) false
            else {
                publish()
                true
            }
        }

    private val revision = AtomicLong()
    private val packets = IqPacketHost(WenetPoolPlugin())
    private val horusPackets = IqPacketHost(HorusPoolPlugin())

    internal fun updateCurrent(
        ticket: Long,
        current: () -> Boolean,
        transform: (BalloonView) -> BalloonView,
    ): Boolean = commit(ticket, current) { mutable.update(transform) }

    private val targets = ReceivedTargetReducer()

    fun beginSource(id: String): Unit =
        synchronized(publication) {
            revision.incrementAndGet()
            packets.beginSource(id)
            horusPackets.beginSource(id)
            synchronized(targets) { targets.clear("horus") }
            mutable.update {
                it.copy(
                    targets = emptyList(),
                    status = if (it.enabled) "Searching" else "Balloon stopped",
                    workerCpuPercent = null,
                    processCpuPercent = null,
                    workerStats = emptyList(),
                    diagnosticsRunning = false,
                    detectedProfile = -1,
                    eligibleMask = -1,
                    activeMask = 0,
                )
            }
        }

    private data class Pending(val id: String, val jpeg: ByteArray, val metadata: JSONObject)

    private val pending = linkedMapOf<String, Pending>()
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun retrySaves() {
        io.launch {
            val work = synchronized(pending) { pending.values.toList() }
            for (item in work) try {
                checkNotNull(store).saveBalloon(item.id, item.jpeg, item.metadata) { true }
                synchronized(pending) { pending.remove(item.id) }
            } catch (e: Exception) {
                mutable.update { it.copy(saveError = "Save failed: ${e.message}") }
            }
            mutable.update {
                it.copy(
                    pendingSaves = synchronized(pending) { pending.size },
                    admissionPaused = synchronized(pending) { pending.isNotEmpty() },
                    saveError =
                        if (synchronized(pending) { pending.isEmpty() }) "" else it.saveError,
                )
            }
        }
    }

    private fun retainFailed(id: String, jpeg: ByteArray, metadata: JSONObject): Boolean =
        synchronized(pending) {
            if (id !in pending && pending.size >= 4) false
            else {
                pending[id] = Pending(id, jpeg, metadata)
                true
            }
        }

    private val mutable = MutableStateFlow(BalloonView())
    val state = mutable.asStateFlow()
    @Volatile var signalRoute: (() -> Unit)? = null
    @Volatile private var store: DecodedStore? = null
    private var prefs: android.content.SharedPreferences? = null

    fun initialize(context: Context) {
        store = DecodedStore.get(context)
        prefs = context.getSharedPreferences("radio", Context.MODE_PRIVATE)
        mutable.update {
            it.copy(
                profile =
                    BalloonMode.restored(
                        if (prefs!!.contains("balloonProfileV1"))
                            prefs!!.getInt("balloonProfileV1", BalloonMode.AUTO)
                        else null
                    )
            )
        }
    }

    fun ticket() = revision.get()

    fun current(ticket: Long) = state.value.enabled && revision.get() == ticket

    fun setEnabled(enabled: Boolean): Unit =
        synchronized(publication) {
            revision.incrementAndGet()
            packets.setEnabled(enabled)
            horusPackets.setEnabled(enabled)
            mutable.update {
                it.copy(
                    enabled = enabled,
                    window =
                        if (enabled && it.window == DecoderWindow.DISMISSED) DecoderWindow.HIDDEN
                        else it.window,
                    status = if (enabled) "Searching" else "Balloon stopped",
                    detectedProfile = -1,
                    activeMask = 0,
                    diagnosticsRunning = false,
                    workerStats = if (enabled) emptyList() else it.workerStats,
                    workerCpuPercent = if (enabled) null else it.workerCpuPercent,
                    processCpuPercent = if (enabled) null else it.processCpuPercent,
                )
            }
            signalRoute?.invoke()
        }

    fun profile(value: Int): Unit =
        synchronized(publication) {
            require(value in 0..3)
            revision.incrementAndGet()
            packets.invalidate("Balloon profile changed")
            horusPackets.invalidate("Balloon profile changed")
            mutable.update {
                it.copy(
                    profile = value,
                    detectedProfile = -1,
                    eligibleMask = -1,
                    activeMask = 0,
                    status = if (it.enabled) "Searching" else "Balloon stopped",
                )
            }
            prefs?.edit()?.putInt("balloonProfileV1", value)?.apply()
            signalRoute?.invoke()
        }

    fun error(message: String) {
        mutable.update { it.copy(status = message) }
    }

    internal fun finalDiagnostics(ticket: Long, values: LongArray) =
        synchronized(publication) {
            // Stop changes revision once. Never let a retired source overwrite a new
            // source/session.
            if ((!state.value.enabled && revision.get() == ticket + 1) || current(ticket))
                mutable.update {
                    it.copy(workerStats = values.toList(), diagnosticsRunning = false)
                }
        }

    fun openImageOwner(plan: WenetPoolRoute.Selection, source: String, path: String) =
        ImageOwner(plan, source, path)

    inner class ImageOwner(
        private val plan: WenetPoolRoute.Selection,
        private val source: String,
        private val path: String,
    ) : AutoCloseable {
        private val session = sessions.incrementAndGet()
        private val native = BalloonImageNative.create(session, 256)
        private val packetTicket = packets.ticket()
        private val horusTicket = horusPackets.ticket()
        private val imageProfiles = mutableMapOf<Pair<Long, Int>, Int>()
        private var publishedWenet = false
        private var publishedHorus = false
        private val clock = IqClock(source, "$source-wenet-$session", plan.rate, plan.center)
        private var nextPreview = 0L
        private var nextSaveAttempt = 0L
        private var ended = false
        private var dirty = false
        private val previewVersions = mutableMapOf<Pair<Long, Int>, Long>()
        private var invalid = 0L
        private var limited = 0L
        private val ids = mutableMapOf<Pair<Long, Int>, String>() // at most four active images

        fun accept(
            bytes: ByteArray,
            count: Int,
            samples: LongArray,
            stats: LongArray,
            throughSample: Long,
            profiles: LongArray =
                longArrayOf(
                    plan.profile.toLong(),
                    plan.profile.toLong(),
                    plan.profile.toLong(),
                    plan.profile.toLong(),
                ),
            current: () -> Boolean,
        ) {
            if (ended || !current()) return
            for (i in 0 until count) {
                val profile = profiles[i].toInt()
                if (profile !in 0..2) continue
                if (!current()) return
                if (
                    profile != 2 &&
                        state.value.admissionPaused &&
                        (bytes[i * 256].toInt() and 255) == 0x55 &&
                        (bytes[i * 256 + 1].toInt() and 255) in 0x66..0x67
                ) {
                    updateCurrent(plan.ticket, current) {
                        it.copy(pausedPackets = it.pausedPackets + 1)
                    }
                    continue
                }
                val offset = i * 256
                if (profile == 2) {
                    val length = bytes[offset + 255].toInt() and 255
                    if (length != 22 && length != 32) continue
                    val report =
                        HorusPacketReport.parse(
                            clock,
                            samples[i],
                            System.currentTimeMillis(),
                            bytes.copyOfRange(offset, offset + length),
                        ) ?: continue
                    if (
                        horusPackets.publishExternal(
                            source,
                            horusTicket,
                            listOf(PacketOutput.Data(report)),
                            current,
                        )
                    ) {
                        synchronized(publication) {
                            if (current() && this@BalloonHost.current(plan.ticket)) {
                                val snapshot =
                                    synchronized(targets) {
                                        targets.accept(report)
                                        targets.snapshot()
                                    }
                                mutable.update {
                                    it.copy(
                                        targets = snapshot,
                                        messages =
                                            (it.messages +
                                                    "Horus v${report.version} · Payload ${report.payloadId} #${report.sequence} · payload UTC ${report.payloadTime ?: "unknown"} · ${report.latitude ?: "no fix"}, ${report.longitude ?: "no fix"} · ${report.altitudeMetres} m · ${"%.2f".format(report.batteryVolts)} V · received ${java.util.Date(report.receivedAtMillis)}")
                                                .takeLast(128),
                                    )
                                }
                            }
                        }
                    }
                    publishedHorus = true
                    continue
                }
                if (
                    !packets.publishExternal(
                        source,
                        packetTicket,
                        listOf(
                            PacketOutput.Data(
                                WenetPacketReport(
                                    clock,
                                    samples[i],
                                    bytes.copyOfRange(offset, offset + 256),
                                )
                            )
                        ),
                        current,
                    )
                )
                    return
                publishedWenet = true
                if (
                    (bytes[offset].toInt() and 255) == 0x55 &&
                        (bytes[offset + 1].toInt() and 255) in 0x66..0x67
                ) {
                    var result =
                        BalloonImageNative.accept(
                            native,
                            bytes,
                            offset,
                            session,
                            samples[i],
                            System.currentTimeMillis(),
                            plan.center + plan.offset,
                        )
                    if (result == 3) {
                        snapshots(current, finalOnly = true)
                        if (current())
                            result =
                                BalloonImageNative.accept(
                                    native,
                                    bytes,
                                    offset,
                                    session,
                                    samples[i],
                                    System.currentTimeMillis(),
                                    plan.center + plan.offset,
                                )
                    }
                    if (result == 0) {
                        dirty = true
                        val accepted = LongArray(18)
                        if (BalloonImageNative.acceptedInfo(native, accepted) && current()) {
                            imageProfiles.putIfAbsent(accepted[0] to accepted[1].toInt(), profile)
                            val key = "$session:${accepted[0]}:${accepted[1]}:${accepted[12]}"
                            val name =
                                BalloonImageNative.callsign(
                                        native,
                                        accepted[0],
                                        accepted[1].toInt(),
                                    )
                                    .orEmpty()
                            synchronized(publication) {
                                if (current() && this@BalloonHost.current(plan.ticket)) {
                                    if (state.value.liveKey != key) {
                                        liveSnapshot = null
                                        LiveImagePopupOwner.ssdv.value = true
                                    }
                                    mutable.update { previous ->
                                        previous.copy(
                                            liveKey = key,
                                            liveTransport =
                                                if (profile == 0) "Wenet Classic" else "Wenet v2",
                                            window =
                                                if (previous.liveKey == key) previous.window
                                                else
                                                    LiveImageWindowPolicy.detected(previous.window),
                                            image =
                                                if (previous.liveKey == key) previous.image
                                                else null,
                                            imageLabel = ssdvHeader(name, accepted),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (result == 2 || result == 4) invalid++
                    if (result == 3) limited++
                } else telemetry(bytes.copyOfRange(offset, offset + 256), current)
            }
            updateCurrent(plan.ticket, current) {
                it.copy(stats = stats.toList(), ssdvRejected = invalid, ssdvLimited = limited)
            }
            if (dirty && System.nanoTime() >= nextPreview) {
                nextPreview = System.nanoTime() + 500_000_000L
                BalloonImageNative.expireBefore(native, throughSample - plan.rate * 300L)
                snapshots(current, finalOnly = false)
            }
        }

        fun diagnostics(
            values: LongArray,
            percent: Double?,
            processPercent: Double?,
            current: () -> Boolean,
        ) {
            updateCurrent(plan.ticket, current) {
                it.copy(
                    workerStats = values.toList(),
                    workerCpuPercent = percent,
                    processCpuPercent = processPercent,
                    diagnosticsRunning = true,
                )
            }
        }

        fun gap() {
            /* Verified image packets survive modem gaps; no fabricated bytes. */
        }

        fun finish(current: () -> Boolean) {
            if (ended) return
            ended = true
            if (publishedWenet)
                packets.publishExternal(source, packetTicket, listOf(PacketOutput.End), current)
            if (publishedHorus)
                horusPackets.publishExternal(source, horusTicket, listOf(PacketOutput.End), current)
            BalloonImageNative.finish(native)
            snapshots(current, finalOnly = false, eof = true)
        }

        private fun snapshots(current: () -> Boolean, finalOnly: Boolean, eof: Boolean = false) {
            val images = mutableListOf<LongArray>()
            for (index in 0..3) {
                val m = LongArray(18)
                if (BalloonImageNative.info(native, index, m) == 0) break
                images += m
            }
            for (m in images) {
                if (!current()) return
                if (finalOnly && m[11] == 0L) continue
                val call = m[0]
                val id = m[1].toInt()
                val imageKey = call to id
                val terminal = eof || m[11] != 0L || imageKey in ids
                if (terminal && !eof && System.nanoTime() < nextSaveAttempt) continue
                if (!terminal && previewVersions[imageKey] == m[4]) continue
                val jpeg = BalloonImageNative.snapshot(native, call, id, m) ?: continue
                if (!current()) return
                previewVersions[imageKey] = m[4]
                val name = BalloonImageNative.callsign(native, call, id).orEmpty()
                val label = ssdvHeader(name, m)
                if (!finalOnly && state.value.liveKey == "$session:$call:$id:${m[12]}") {
                    val options =
                        BitmapFactory.Options().apply {
                            inSampleSize = 1
                            while (maxOf(m[2], m[3]) / inSampleSize > 1024) inSampleSize *= 2
                        }
                    val bitmap =
                        try {
                            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
                        } catch (_: OutOfMemoryError) {
                            null
                        }
                    updateCurrent(plan.ticket, current) {
                        it.copy(image = bitmap, imageLabel = label)
                    }
                }
                val metadata =
                    ssdvMetadata(
                            name,
                            m,
                            if (imageProfiles[imageKey] == 0) "Wenet Classic" else "Wenet v2",
                            256,
                        )
                        .put("frequencyHz", plan.center + plan.offset)
                        .put("sourceId", source)
                        .put("sourcePath", path)
                        .put("sourceRate", plan.rate)
                        .put("session", session)
                commit(plan.ticket, current) {
                    if (state.value.liveKey == "$session:$call:$id:${m[12]}")
                        liveSnapshot =
                            SsdvLiveSnapshot(jpeg, metadata, ssdvHeader(name, m), m[10] == 2L)
                }
                if (
                    (eof || m[11] != 0L || m[10] == 2L) &&
                        (eof || System.nanoTime() >= nextSaveAttempt)
                ) {
                    val key = call to id
                    val assetId = ids.getOrPut(key) { java.util.UUID.randomUUID().toString() }
                    try {
                        runBlocking {
                            checkNotNull(store) { "Image store unavailable" }
                                .saveBalloon(
                                    assetId,
                                    jpeg,
                                    metadata,
                                    commitGate = { publish ->
                                        commit(plan.ticket, current, publish)
                                    },
                                    current = current,
                                )
                        }
                        // Release only after durable save, never in a finally block.
                        BalloonImageNative.releaseImage(native, call, id)
                        ids.remove(key)
                        previewVersions.remove(key)
                        imageProfiles.remove(key)
                        synchronized(pending) { pending.remove(assetId) }
                        updateCurrent(plan.ticket, current) {
                            it.copy(
                                pendingSaves = synchronized(pending) { pending.size },
                                admissionPaused = synchronized(pending) { pending.isNotEmpty() },
                                savedImage = "$name / $id",
                                savedAt = System.currentTimeMillis(),
                                saveError = "",
                                storageWarning = store?.imageStorage()?.warning.orEmpty(),
                            )
                        }
                    } catch (e: Exception) {
                        nextSaveAttempt = System.nanoTime() + 5_000_000_000L
                        if (current()) {
                            val retained = retainFailed(assetId, jpeg, metadata)
                            updateCurrent(plan.ticket, current) {
                                it.copy(
                                    pendingSaves = synchronized(pending) { pending.size },
                                    admissionPaused = true,
                                    saveError =
                                        "Save failed: ${e.message}. " +
                                            if (retained)
                                                "Snapshot retained until app exit; retry from this panel."
                                            else
                                                "Retry queue full; current native image retained while this source stays active.",
                                )
                            }
                        }
                    }
                }
            }
            dirty = true // retry/coalesce while retained; bounded to 2 previews/s
        }

        private fun telemetry(bytes: ByteArray, current: () -> Boolean) {
            val text = WenetTelemetry.text(bytes)
            updateCurrent(plan.ticket, current) {
                if (text == null) it.copy(unsupported = it.unsupported + 1)
                else it.copy(messages = (it.messages + text).takeLast(128))
            }
        }

        override fun close() {
            BalloonImageNative.close(native)
        }
    }

    companion object {
        private val sessions = AtomicLong()
    }
}

internal object BalloonRuntime {
    val host = BalloonHost()
}
