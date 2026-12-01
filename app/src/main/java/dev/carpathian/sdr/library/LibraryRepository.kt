package dev.carpathian.sdr.library

import android.content.Context
import android.icu.text.BreakIterator
import android.os.FileObserver
import androidx.room.*
import dev.carpathian.sdr.RadioService
import dev.carpathian.sdr.channels.*
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.textpaint.PaintPlan
import dev.carpathian.sdr.core.textpaint.PaintTarget
import dev.carpathian.sdr.core.textpaint.PaintedFiles
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel as Events
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Dao
interface LibraryDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertDecoded(row: DecodedEntity)

    @Query("DELETE FROM decoded WHERE id=:id") suspend fun deleteDecoded(id: String)

    @Query("SELECT * FROM recordings ORDER BY startedAt DESC,id")
    fun observe(): Flow<List<RecordingEntity>>

    @Query("SELECT * FROM recordings") suspend fun all(): List<RecordingEntity>

    @Query("SELECT * FROM recordings WHERE id=:id") suspend fun get(id: String): RecordingEntity?

    @Insert suspend fun insert(row: RecordingEntity)

    @Query(
        "UPDATE recordings SET startedAt=:startedAt,durationS=:duration,freqHz=:hz,sampleRate=:rate,mode=:mode,sizeBytes=:bytes,modifiedAt=:modified,error=:error,source=:source,audioChannels=:channels WHERE id=:id"
    )
    suspend fun metadata(
        id: String,
        startedAt: Long,
        duration: Double,
        hz: Long,
        rate: Int,
        mode: String,
        bytes: Long,
        modified: Long,
        error: String,
        source: String,
        channels: Int,
    )

    @Query("UPDATE recordings SET title=:title,notes=:notes,channelId=:channel WHERE id=:id")
    suspend fun edit(id: String, title: String, notes: String, channel: String?)

    @Query("UPDATE recordings SET deletedAt=:time WHERE id=:id")
    suspend fun trash(id: String, time: Long?)

    @Query("DELETE FROM recordings WHERE id=:id") suspend fun delete(id: String)
}

fun RecordingEntity.model(channelName: String = "") =
    LibraryItem(
        id,
        AssetKind.valueOf(type),
        RecordingTitles.display(title, path),
        path,
        startedAt,
        durationS,
        freqHz,
        sampleRate,
        mode,
        sizeBytes,
        notes,
        source,
        error,
        deletedAt,
        channelId,
        satelliteId,
        channelName,
        audioChannels,
    )

data class LibraryStatus(
    val ready: Boolean = false,
    val busy: Boolean = false,
    val error: String = "",
)

/**
 * File events are hints; startup/manual reconciliation recovers a missed finalize or index write.
 */
class LibraryRepository(
    private val root: File,
    private val db: ChannelDatabase,
    private val isProtected: (RecordingEntity) -> Boolean = { false },
) {
    private val dao = db.library()
    private val lock = Mutex()
    val entries = dao.observe()
    private val mutableStatus = MutableStateFlow(LibraryStatus())
    val status = mutableStatus.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val events = Events<Unit>(Events.CONFLATED)
    private val observers = mutableListOf<FileObserver>()

    fun watch() {
        scope.launch {
            try {
                listOf(File(root, "audio"), File(root, "iq")).forEach {
                    check(it.isDirectory || it.mkdirs()) { "Cannot create recording storage" }
                }
                @Suppress("DEPRECATION")
                fun observer(dir: File) =
                    object :
                        FileObserver(
                            dir.absolutePath,
                            CLOSE_WRITE or MOVED_TO or DELETE or MOVED_FROM,
                        ) {
                        override fun onEvent(event: Int, path: String?) {
                            if (path != null && (path.endsWith(".wav") || path.endsWith(".asdriq") || path.endsWith(".sigmf")))
                                events.trySend(Unit)
                        }
                    }
                listOf(root, File(root, "audio"), File(root, "iq")).forEach { dir ->
                    observers += observer(dir).also { it.startWatching() }
                }
                events.trySend(Unit)
                for (event in events) {
                    delay(200)
                    refresh()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableStatus.value = LibraryStatus(error = e.message ?: "Cannot watch recordings")
            }
        }
    }

    suspend fun refresh() =
        withContext(Dispatchers.IO) {
            lock.withLock {
                mutableStatus.value = mutableStatus.value.copy(busy = true, error = "")
                try {
                    RecordingArchive(root, db).recover()
                    val known = dao.all().associateBy { it.path }
                    val reindexIq = db.catalog().meta("iqHeaderIndexV2") != "1"
                    val channels = db.catalog().channels().map { it.model() }
                    val files =
                        listOf(File(root, "audio") to setOf("wav"), File(root, "iq") to setOf("asdriq", "sigmf"))
                            .flatMap { (dir, extensions) ->
                                if (!dir.exists()) emptyList()
                                else
                                    (dir.listFiles() ?: error("Cannot read recording storage"))
                                        .filter { it.isFile && it.extension in extensions }
                            } + listOf(File(root, "reference.asdriq")).filter { it.isFile }
                    val paths = hashSetOf<String>()
                    for (file in files) {
                        val path = file.relativeTo(root).invariantSeparatorsPath
                        paths += path
                        val old = known[path]
                        LibraryFiles.resolve(
                            root,
                            path,
                        ) // Reject links/outside paths before opening.
                        if (
                            old != null &&
                                old.modifiedAt == file.lastModified() &&
                                old.sizeBytes == file.length() &&
                                old.error.isBlank() &&
                                !(reindexIq && old.type == "IQ")
                        )
                            continue
                        val inspected = runCatching { LibraryFiles.inspect(file) }
                        val m = inspected.getOrNull()
                        val error =
                            inspected.exceptionOrNull()?.let { e ->
                                (e.message?.takeIf { it.isNotBlank() }
                                        ?: "Invalid or incomplete recording (${e.javaClass.simpleName})")
                                    .take(200)
                            } ?: ""
                        if (old == null) {
                            val channel =
                                channels
                                    .filter {
                                        m != null &&
                                            it.freqHz == m.freqHz &&
                                            (m.mode.isBlank() || it.mode.name == m.mode)
                                    }
                                    .singleOrNull()
                            val row =
                                RecordingEntity(
                                    UUID.randomUUID().toString(),
                                    m?.kind?.name ?: if (file.extension == "wav") "AUDIO" else "IQ",
                                    path,
                                    m?.startedAt ?: file.lastModified(),
                                    m?.durationS ?: 0.0,
                                    m?.freqHz ?: 0,
                                    m?.sampleRate ?: 0,
                                    m?.mode ?: "",
                                    null,
                                    channel?.id,
                                    file.length(),
                                    "",
                                    title =
                                        if (m?.receivedText == true)
                                            "${channel?.name ?: "%.6f MHz".format(Locale.US, m.freqHz / 1e6)} - Spectro WAV"
                                        else
                                            channel?.name
                                                ?: RecordingTitles.fromFilename(file.name),
                                    modifiedAt = file.lastModified(),
                                    error = error,
                                    source = m?.source ?: "UNKNOWN",
                                    audioChannels = m?.audioChannels ?: 0,
                                )
                            db.withTransaction {
                                // A concurrent channel deletion must not prevent file discovery.
                                val id =
                                    row.channelId?.takeIf { candidate ->
                                        db.catalog().channels().any { it.id == candidate }
                                    }
                                dao.insert(row.copy(channelId = id))
                            }
                        } else
                            dao.metadata(
                                old.id,
                                m?.startedAt ?: old.startedAt,
                                m?.durationS ?: old.durationS,
                                m?.freqHz ?: old.freqHz,
                                m?.sampleRate ?: old.sampleRate,
                                m?.mode ?: old.mode,
                                file.length(),
                                file.lastModified(),
                                error,
                                m?.source ?: old.source,
                                m?.audioChannels ?: old.audioChannels,
                            )
                    }
                    known.values
                        .filter { it.path !in paths }
                        .forEach { old ->
                            if (old.error != "File is missing")
                                dao.metadata(
                                    old.id,
                                    old.startedAt,
                                    old.durationS,
                                    old.freqHz,
                                    old.sampleRate,
                                    old.mode,
                                    old.sizeBytes,
                                    old.modifiedAt,
                                    "File is missing",
                                    old.source,
                                    old.audioChannels,
                                )
                        }
                    db.catalog().meta(CatalogMeta("iqHeaderIndexV2", "1"))
                    mutableStatus.value = LibraryStatus(ready = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    mutableStatus.value =
                        LibraryStatus(ready = true, error = e.message ?: "Cannot index recordings")
                }
            }
        }

    private suspend fun row(id: String) = dao.get(id) ?: error("Recording no longer exists")

    suspend fun edit(id: String, title: String, notes: String, channel: String?) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                require(title.isNotBlank() && title.length <= 120) {
                    "Enter a title (up to 120 characters)"
                }
                require(notes.length <= 2000)
                row(id)
                db.withTransaction {
                    require(channel == null || db.catalog().channels().any { it.id == channel }) {
                        "Channel no longer exists"
                    }
                    dao.edit(id, title.trim(), notes, channel)
                }
            }
        }

    suspend fun trash(ids: List<String>) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val rows = ids.map { row(it) }
                check(rows.none(isProtected)) { "Stop playback before deleting these recordings" }
                db.withTransaction {
                    val now = System.currentTimeMillis()
                    rows.forEach { dao.trash(it.id, now) }
                }
            }
        }

    suspend fun restore(ids: List<String>) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                db.withTransaction {
                    ids.forEach {
                        row(it)
                        dao.trash(it, null)
                    }
                }
            }
        }

    suspend fun trash(id: String) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val r = row(id)
                check(!isProtected(r)) { "Stop playback before deleting this recording" }
                dao.trash(id, System.currentTimeMillis())
            }
        }

    suspend fun restore(id: String) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                row(id)
                dao.trash(id, null)
            }
        }

    suspend fun purge(ids: List<String>) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val rows = ids.map { row(it) }
                require(rows.all { it.deletedAt != null }) {
                    "Only items in Trash can be permanently deleted"
                }
                check(rows.none(isProtected)) { "Stop playback before emptying Trash" }
                for (r in rows) {
                    val file = LibraryFiles.resolve(root, r.path)
                    check(!file.exists() || file.delete()) { "Cannot delete ${file.name}" }
                    dao.delete(r.id)
                }
            }
        }

    private fun paintingTitle(target: PaintTarget, message: String): String {
        val text = message.trim()
        val end = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(text) }.next(32)
        val prefix =
            if (end == BreakIterator.DONE || end == text.length) text
            else text.take(end).trimEnd() + "…"
        val suffix = if (target == PaintTarget.WAV) "Spectro WAV" else "Spectro IQ"
        return if (prefix.isEmpty()) suffix else "$prefix - $suffix"
    }

    internal suspend fun savePainting(
        plan: PaintPlan,
        centerHz: Long,
        snrDb: Int?,
        message: String,
        progress: (Int) -> Unit,
    ): String =
        withContext(Dispatchers.IO) {
            plan.validate()
            val wav = plan.target == PaintTarget.WAV
            val dir = File(root, if (wav) "audio" else "iq")
            check(dir.isDirectory || dir.mkdirs()) { "Cannot create recording storage." }
            check(dir.usableSpace >= plan.estimatedBytes) {
                "Insufficient space for this recording."
            }
            val id = UUID.randomUUID().toString()
            val name = "Spectrogram-${plan.target.name}-$id." + if (wav) "wav" else "sigmf"
            val dest = File(dir, name)
            val temp = File(dir, "$name.partial")
            val context = currentCoroutineContext()
            try {
                var reported = -1
                PaintedFiles.write(temp, plan, centerHz, snrDb) { done, total ->
                    context.ensureActive()
                    val percent = (100 * done / total).toInt()
                    if (percent != reported) {
                        reported = percent
                        progress(percent)
                    }
                }
                lock.withLock {
                    context.ensureActive()
                    // Once publication starts, finish the move and database insert together.
                    // File-event reconciliation takes this same lock and cannot see a partial item.
                    withContext(NonCancellable) {
                        Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        try {
                            val m = LibraryFiles.inspect(dest)
                            check(m.source == "Synthetic")
                            dao.insert(
                                RecordingEntity(
                                    id,
                                    m.kind.name,
                                    dest.relativeTo(root).invariantSeparatorsPath,
                                    m.startedAt,
                                    m.durationS,
                                    m.freqHz,
                                    m.sampleRate,
                                    m.mode,
                                    null,
                                    null,
                                    m.sizeBytes,
                                    "",
                                    title = paintingTitle(plan.target, message),
                                    modifiedAt = dest.lastModified(),
                                    source = m.source,
                                    audioChannels = m.audioChannels,
                                )
                            )
                        } catch (e: Exception) {
                            dest.delete()
                            throw e
                        }
                    }
                }
                id
            } finally {
                temp.delete()
            }
        }

    internal suspend fun exportAll(
        folder: RecordingFolder,
        progress: (Int, Int) -> Unit = { _, _ -> },
    ): Int = withContext(Dispatchers.IO) {
        refresh()
        check(status.value.error.isEmpty()) { status.value.error }
        lock.withLock { RecordingArchive(root, db).export(folder, progress) }
    }

    internal suspend fun importAll(
        folder: RecordingFolder,
        progress: (Int, Int) -> Unit = { _, _ -> },
    ): RecordingArchive.Result = withContext(Dispatchers.IO) {
        lock.withLock { RecordingArchive(root, db).import(folder, progress) }
    }

    suspend fun export(id: String, output: OutputStream) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val r = row(id)
                require(r.deletedAt == null) { "Restore this recording before exporting" }
                LibraryFiles.resolve(root, r.path).inputStream().use { it.copyTo(output) }
            }
        }

    suspend fun playable(id: String): File =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val r = row(id)
                require(r.deletedAt == null && r.error.isBlank()) { "Recording is unavailable" }
                LibraryFiles.resolve(root, r.path).also {
                    require(LibraryFiles.inspect(it).kind.name == r.type) { "Recording type changed" }
                }
            }
        }

    companion object {
        @Volatile private var instance: LibraryRepository? = null

        fun get(context: Context): LibraryRepository {
            val app = context.applicationContext
            return instance
                ?: synchronized(this) {
                    instance
                        ?: LibraryRepository(app.filesDir, ChannelDatabase.get(app)) { r ->
                                RadioService.protectsRecording(
                                    File(app.filesDir, r.path).canonicalPath,
                                    r.type,
                                )
                            }
                            .also {
                                instance = it
                                it.watch()
                            }
                }
        }
    }
}
