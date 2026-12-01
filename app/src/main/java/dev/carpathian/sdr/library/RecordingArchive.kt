package dev.carpathian.sdr.library

import androidx.room.withTransaction
import dev.carpathian.sdr.BackupFormat
import dev.carpathian.sdr.channels.ChannelDatabase
import dev.carpathian.sdr.channels.RecordingEntity
import dev.carpathian.sdr.core.LibraryFiles
import java.io.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** All operations run under the repository lock, shared with the live Library file observer. */
internal class RecordingArchive(private val root: File, private val db: ChannelDatabase) {
    private val dao = db.library()
    private val staging = File(root, ".recording-import")
    private val journal = File(staging, "pending.json")

    data class Result(val added: Int, val existing: Int)

    private companion object {
        const val MANIFEST = "zare-recordings.json"
        const val MAX_JSON = 24 * 1024 * 1024
        const val MAX_ITEMS = 20000
        val ids = Regex("[a-zA-Z0-9_-]{1,100}")
        val hashes = Regex("[0-9a-f]{64}")

        fun safeName(name: String) =
            name.isNotBlank() &&
                name !in listOf(".", "..") &&
                name.toByteArray().size <= 255 &&
                name.none { it == '/' || it == '\\' || it.isISOControl() }
    }

    private fun copy(input: InputStream, out: OutputStream?, size: Long): String {
        require(size >= 0)
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        var left = size
        while (left > 0) {
            val n = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            check(n > 0) { "Recording ended before its declared size" }
            md.update(buf, 0, n)
            out?.write(buf, 0, n)
            left -= n
        }
        check(input.read() < 0) { "Recording exceeds its declared size" }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun manifest(folder: RecordingFolder): JSONArray {
        val bytes = ByteArrayOutputStream()
        folder.read(MANIFEST).use { stream ->
            val buf = ByteArray(8192)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                require(n > 0 && bytes.size() <= MAX_JSON - n) {
                    "Recording metadata exceeds 24 MiB"
                }
                bytes.write(buf, 0, n)
            }
        }
        val text = bytes.toString("UTF-8")
        BackupFormat.validateDepth(text)
        val obj = JSONObject(text)
        require(obj.getString("format") == "Zare recordings" && obj.get("version") == 1) {
            "Unsupported recording collection"
        }
        return obj.getJSONArray("recordings").also { require(it.length() <= MAX_ITEMS) }
    }

    suspend fun export(folder: RecordingFolder, progress: (Int, Int) -> Unit): Int {
        val rows = dao.all().sortedBy { it.id }
        require(rows.size <= MAX_ITEMS)
        val entries = JSONArray()
        for ((index, r) in rows.withIndex()) {
            currentCoroutineContext().ensureActive()
            progress(index, rows.size)
            val f = LibraryFiles.resolve(root, r.path)
            check(f.isFile) { "Missing recording: ${r.title.ifBlank { f.name }}" }
            val size = f.length()
            var hash = ""
            val name =
                folder.write(
                    "${index+1}.${f.extension}",
                    if (f.extension == "wav") "audio/wav" else "application/octet-stream",
                ) { out ->
                    hash = f.inputStream().use { copy(it, out, size) }
                }
            require(safeName(name))
            entries.put(
                JSONObject().apply {
                    put("file", name)
                    put("name", f.name)
                    put("id", r.id)
                    put("bytes", size)
                    put("sha256", hash)
                    put("title", r.title)
                    put("notes", r.notes)
                    put("type", r.type)
                    put("startedAt", r.startedAt)
                    put("durationS", r.durationS)
                    put("frequencyHz", r.freqHz)
                    put("sampleRate", r.sampleRate)
                    put("mode", r.mode)
                    put("source", r.source)
                    put("audioChannels", r.audioChannels)
                    put("modifiedAt", r.modifiedAt)
                    put("channelId", r.channelId)
                    put("satelliteId", r.satelliteId)
                    put("deletedAt", r.deletedAt)
                }
            )
        }
        val doc =
            JSONObject()
                .put("format", "Zare recordings")
                .put("version", 1)
                .put("recordings", entries)
                .toString()
                .toByteArray()
        require(doc.size <= MAX_JSON)
        check(folder.write(MANIFEST, "application/json") { it.write(doc) } == MANIFEST) {
            "Could not create $MANIFEST"
        }
        return rows.size
    }

    /** Remove files moved before a failed Room transaction, and keep files from a committed one. */
    suspend fun recover() {
        if (!staging.exists()) return
        if (journal.isFile) {
            val pending = JSONArray(journal.readText())
            for (i in 0 until pending.length()) {
                val item = pending.getJSONObject(i)
                val path = item.getString("path")
                if (dao.get(item.getString("id"))?.path == path) continue
                val dest = LibraryFiles.resolve(root, path)
                if (!File(staging, item.getString("temp")).exists() && dest.exists())
                    check(dest.delete()) { "Cannot roll back recording import" }
            }
        }
        check(staging.deleteRecursively()) { "Cannot clear recording staging files" }
    }

    suspend fun import(folder: RecordingFolder, progress: (Int, Int) -> Unit): Result {
        recover()
        val entries = manifest(folder)
        check(staging.mkdir()) { "Cannot stage recordings" }
        val rows = mutableListOf<Pair<File, RecordingEntity>>()
        val seen = hashSetOf<String>()
        val files = hashSetOf<String>()
        var skipped = 0
        try {
            val reserved = dao.all().mapTo(hashSetOf()) { it.path }
            for (i in 0 until entries.length()) {
                currentCoroutineContext().ensureActive()
                progress(i, entries.length())
                val e = entries.getJSONObject(i)
                val name = e.getString("name")
                val id = e.getString("id")
                val file = e.getString("file")
                val size = e.getLong("bytes")
                val hash = e.getString("sha256")
                require(
                    ids.matches(id) &&
                        seen.add(id) &&
                        safeName(name) &&
                        safeName(file) &&
                        file != MANIFEST &&
                        files.add(file) &&
                        size >= 0 &&
                        hashes.matches(hash)
                ) {
                    "Invalid recording metadata at item ${i+1}"
                }
                val ext = name.substringAfterLast('.')
                val kind =
                    when (ext) {
                        "wav" -> "AUDIO"
                        "sigmf",
                        "asdriq" -> "IQ"
                        else -> error("Unsupported recording $name")
                    }
                require(kind == e.getString("type"))
                val old = dao.get(id)
                if (old != null) {
                    val local = LibraryFiles.resolve(root, old.path)
                    check(
                        local.isFile &&
                            local.length() == size &&
                            local.inputStream().use { copy(it, null, size) } == hash
                    ) {
                        "A different recording already uses the ID for $name"
                    }
                    check(folder.read(file).use { copy(it, null, size) } == hash) {
                        "Checksum mismatch for $name"
                    }
                    skipped++
                    continue
                }
                check(size <= staging.usableSpace) { "Insufficient space for $name" }
                val temp = File(staging, "$i.$ext")
                val digest =
                    folder.read(file).use { input ->
                        FileOutputStream(temp).use { out ->
                            copy(input, out, size).also { out.fd.sync() }
                        }
                    }
                check(digest == hash) { "Checksum mismatch for $name" }
                val dir = if (kind == "AUDIO") "audio" else "iq"
                var path = "$dir/$name"
                while (path in reserved || LibraryFiles.resolve(root, path).exists()) {
                    val suffix = "-${UUID.randomUUID()}.$ext"
                    val prefix =
                        name.substringBeforeLast('.').takeIf {
                            it.toByteArray().size + suffix.length <= 255
                        } ?: "Imported"
                    path = "$dir/$prefix$suffix"
                }
                reserved.add(path)
                val modified = e.getLong("modifiedAt")
                require(modified >= 0)
                temp.setLastModified(modified)
                val error = runCatching { LibraryFiles.inspect(temp) }.exceptionOrNull()
                fun optional(key: String) = if (e.isNull(key)) null else e.getString(key)
                val row =
                    RecordingEntity(
                        id,
                        kind,
                        path,
                        e.getLong("startedAt"),
                        e.getDouble("durationS"),
                        e.getLong("frequencyHz"),
                        e.getInt("sampleRate"),
                        e.getString("mode"),
                        optional("satelliteId"),
                        optional("channelId"),
                        size,
                        e.getString("notes"),
                        title = e.getString("title"),
                        modifiedAt = temp.lastModified(),
                        source = e.getString("source"),
                        audioChannels = e.getInt("audioChannels"),
                        deletedAt = if (e.isNull("deletedAt")) null else e.getLong("deletedAt"),
                        error =
                            error?.let { (it.message ?: "Invalid recording").take(200) }.orEmpty(),
                    )
                require(
                    row.title.length <= 1024 &&
                        row.notes.length <= 2000 &&
                        row.durationS.isFinite() &&
                        row.durationS >= 0 &&
                        row.sampleRate >= 0 &&
                        row.freqHz >= 0 &&
                        row.audioChannels >= 0
                )
                rows.add(temp to row)
            }
            val pending = JSONArray()
            rows.forEach { (tmp, r) ->
                pending.put(JSONObject().put("id", r.id).put("path", r.path).put("temp", tmp.name))
            }
            val writing = File(staging, "pending.tmp")
            FileOutputStream(writing).use {
                it.write(pending.toString().toByteArray())
                it.fd.sync()
            }
            Files.move(writing.toPath(), journal.toPath())
            db.withTransaction {
                val channels = db.catalog().channels().mapTo(hashSetOf()) { it.id }
                rows.forEach { (tmp, r) ->
                    val dest = LibraryFiles.resolve(root, r.path)
                    val parent = checkNotNull(dest.parentFile)
                    check(parent.isDirectory || parent.mkdirs())
                    Files.move(tmp.toPath(), dest.toPath())
                    dao.insert(r.copy(channelId = r.channelId?.takeIf(channels::contains)))
                }
            }
            return Result(rows.size, skipped)
        } finally {
            withContext(NonCancellable) { recover() }
        }
    }
}
