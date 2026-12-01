package dev.carpathian.sdr

import android.content.Context
import android.net.Uri
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class SsdvImportState(
    val running: Boolean = false,
    val message: String = "",
    val saved: Int = 0,
)

/** Process-owned IO job: rotation and dialog dismissal do not cancel a running import. */
internal object SsdvPacketImport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow(SsdvImportState())
    val state = mutable.asStateFlow()
    @Volatile private var job: Job? = null

    fun cancel() {
        job?.cancel()
    }

    @Synchronized
    fun start(context: Context, uri: Uri, length: Int) {
        require(length in 52..256)
        if (job?.isActive == true) return
        mutable.value = SsdvImportState(true, "Reading raw SSDV packets…")
        val app = context.applicationContext
        job =
            scope.launch {
                var spool: File? = null
                var saved = 0
                var owner = 0L
                var invalid = 0L
                var duplicates = 0L
                var limited = 0L
                var conflicts = 0L
                var stale = 0L
                try {
                    val packetFile = File.createTempFile("ssdv-import-", ".packets", app.cacheDir)
                    spool = packetFile
                    val digest = MessageDigest.getInstance("SHA-256")
                    (app.contentResolver.openInputStream(uri) ?: error("Cannot open packet file"))
                        .use { input ->
                            packetFile.outputStream().use { output ->
                                val chunk = ByteArray(16384)
                                var total = 0L
                                while (true) {
                                    ensureActive()
                                    val count = input.read(chunk)
                                    if (count < 0) break
                                    if (count == 0) continue
                                    total += count
                                    check(total <= 64L * 1024 * 1024) {
                                        "Packet file exceeds 64 MiB"
                                    }
                                    digest.update(chunk, 0, count)
                                    output.write(chunk, 0, count)
                                }
                            }
                        }
                    val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                    check(BalloonImageNative.apiVersion() == 2) { "SSDV native API mismatch" }
                    val session = System.nanoTime()
                    owner = BalloonImageNative.create(session, length)
                    val store = DecodedStore.get(app)
                    suspend fun save(finalOnly: Boolean) {
                        var index = 0
                        while (true) {
                            ensureActive()
                            val m = LongArray(18)
                            if (BalloonImageNative.info(owner, index, m) == 0) break
                            if (finalOnly && m[11] == 0L) {
                                index++
                                continue
                            }
                            val jpeg = BalloonImageNative.snapshot(owner, m[0], m[1].toInt(), m)
                            if (jpeg == null) {
                                index++
                                continue
                            }
                            val name =
                                BalloonImageNative.callsign(owner, m[0], m[1].toInt()).orEmpty()
                            val id =
                                UUID.nameUUIDFromBytes(
                                        "$sha:$length:${m[0]}:${m[1]}:${m[12]}".toByteArray()
                                    )
                                    .toString()
                            val metadata =
                                ssdvMetadata(name, m, "Raw SSDV packets", length)
                                    .put("importSha256", sha)
                                    .put("importUri", uri.toString())
                                    .put("sourceClock", "packet-file byte offsets; not IQ samples")
                                    .put("sourceId", "import:$sha")
                            store.saveBalloon(id, jpeg, metadata) { isActive }
                            check(BalloonImageNative.releaseImage(owner, m[0], m[1].toInt()))
                            saved++
                            mutable.value =
                                SsdvImportState(true, "Importing · $saved images saved", saved)
                        }
                    }
                    var offset = 0L
                    var trailing = 0
                    packetFile.inputStream().buffered().use { input ->
                        val packet = ByteArray(length)
                        while (true) {
                            ensureActive()
                            val count = readSsdvPacket(input, packet)
                            if (count == 0) break
                            if (count < length) {
                                trailing = count
                                break
                            }
                            var result =
                                BalloonImageNative.accept(
                                    owner,
                                    packet,
                                    0,
                                    session,
                                    offset,
                                    System.currentTimeMillis(),
                                    0,
                                )
                            if (result == 3) {
                                save(true)
                                result =
                                    BalloonImageNative.accept(
                                        owner,
                                        packet,
                                        0,
                                        session,
                                        offset,
                                        System.currentTimeMillis(),
                                        0,
                                    )
                            }
                            when (result) {
                                1 -> duplicates++
                                2 -> invalid++
                                3 -> limited++
                                4 -> conflicts++
                                5 -> stale++
                            }
                            save(true)
                            offset += length
                        }
                    }
                    BalloonImageNative.finish(owner)
                    save(false)
                    mutable.value =
                        SsdvImportState(
                            false,
                            "Saved $saved images · invalid $invalid · duplicates $duplicates · conflicts $conflicts · capacity refusals $limited · stale $stale · trailing bytes $trailing",
                            saved,
                        )
                } catch (e: CancellationException) {
                    mutable.value =
                        SsdvImportState(
                            false,
                            "Import cancelled · $saved images already saved; original packet file unchanged",
                            saved,
                        )
                } catch (e: Exception) {
                    mutable.value =
                        SsdvImportState(
                            false,
                            "Import stopped: ${e.message} · $saved images already saved. Retry from the original file; previously committed images are reused.",
                            saved,
                        )
                } finally {
                    if (owner != 0L) BalloonImageNative.close(owner)
                    spool?.delete()
                }
            }
    }
}
