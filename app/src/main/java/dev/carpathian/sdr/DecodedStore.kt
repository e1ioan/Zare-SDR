package dev.carpathian.sdr

import android.content.Context
import android.graphics.Bitmap
import android.util.AtomicFile
import dev.carpathian.sdr.channels.*
import dev.carpathian.sdr.core.decoders.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * PNG + readable JSON are durable assets; Room's existing decoded table is their index. All
 * encoding, edits and index recovery happen on IO, independently of RF/decoder producers.
 */
data class DecodedItem(
    val id: String,
    val title: String,
    val notes: String,
    val path: String,
    val metadata: JSONObject,
) {
    val trashed
        get() = metadata.optLong("deletedAt", 0) > 0
}

class DecodedStore private constructor(context: Context) {
    private val root = File(context.applicationContext.filesDir, "decoded")
    private val storagePreferences =
        ImageStoragePreferences(
            context.applicationContext.getSharedPreferences("radio", Context.MODE_PRIVATE)
        )

    internal fun imageStorage(): DecodedImageStorage =
        DecodedImageStorage(
            root
                .listFiles()
                .orEmpty()
                .filter { it.isFile && it.extension.lowercase() in setOf("png", "jpg", "jpeg") }
                .sumOf { it.length() },
            storagePreferences.budgetMiB().toLong() * 1024 * 1024,
            (if (root.exists()) root else root.parentFile!!).usableSpace,
        )

    private val dao = ChannelDatabase.get(context).library()
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow<List<DecodedItem>>(emptyList())
    val items = mutable.asStateFlow()
    private val error = MutableStateFlow("")
    val status = error.asStateFlow()

    init {
        scope.launch {
            try {
                refresh()
            } catch (e: Exception) {
                error.value = "Cannot load decoded images: ${e.message}"
            }
        }
    }

    private fun file(id: String, suffix: String): File {
        require(id.matches(Regex("[a-f0-9-]{36}")))
        require(!Files.isSymbolicLink(root.toPath()))
        val metadataFile = File(root, "$id.json")
        require(!Files.isSymbolicLink(metadataFile.toPath()))
        val name =
            if (suffix == "png" && metadataFile.isFile)
                JSONObject(metadataFile.readText()).optString("imageFile", "$id.png")
            else "$id.$suffix"
        require(name == File(name).name && name.matches(Regex("[A-Za-z0-9_.-]+")))
        return File(root, name).also { require(!Files.isSymbolicLink(it.toPath())) }
    }

    private fun write(id: String, json: JSONObject) {
        val atomic = AtomicFile(file(id, "json"))
        val output = atomic.startWrite()
        try {
            output.write(json.toString(2).toByteArray())
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
    }

    private suspend fun load() {
        check(root.isDirectory || root.mkdirs())
        val rows = mutableListOf<DecodedItem>()
        val recordingIds = dao.all().map { it.id }.toSet()
        for (j in root.listFiles().orEmpty().filter { it.extension == "json" }) {
            val id = j.nameWithoutExtension
            try {
                require(j.length() <= 32768)
                val safe = file(id, "json")
                val json = JSONObject(safe.readText())
                val png = file(id, "png")
                require(png.isFile && png.length() <= DecodedPng.MAX_BYTES)
                val path = "decoded/${png.name}"
                dao.insertDecoded(
                    DecodedEntity(
                        id,
                        json.optString("recordingId").takeIf { it in recordingIds },
                        json.optString("decoder", "SSTV"),
                        path,
                        json.getLong("createdAt"),
                    )
                )
                rows +=
                    DecodedItem(id, json.getString("title"), json.optString("notes"), path, json)
            } catch (e: Exception) {
                error.value = "Some decoded files could not be indexed: ${e.message}"
            }
        }
        mutable.value = rows.sortedByDescending { it.metadata.optLong("createdAt") }
    }

    suspend fun refresh() = withContext(Dispatchers.IO) { lock.withLock { load() } }

    suspend fun save(view: DecoderView): String =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val image =
                    view.visibleImage?.let {
                        if (it.kind == ImageKind.RECOVERY_SCOPE)
                            it.copy(disposition = Disposition.PARTIAL)
                        else it
                    } ?: error("No image to save")
                require(image.frame.rows > 0)
                check(root.isDirectory || root.mkdirs())
                val id = UUID.randomUUID().toString()
                val partial = file(id, "partial")
                val date =
                    java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)
                        .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"))
                val modeToken =
                    image.frame.mode.replace(Regex("[^A-Za-z0-9_-]"), "_").take(32).ifBlank {
                        "SSTV"
                    }
                val imageName = "Zare-$date-$modeToken-${image.disposition}-$id.png"
                val png = File(root, imageName)
                val stamp = System.currentTimeMillis()
                val recording =
                    if (view.visibleSourcePath.isBlank()) null
                    else
                        dao.all().firstOrNull {
                            File(contextRoot(), it.path).canonicalPath ==
                                File(view.visibleSourcePath).canonicalPath
                        }
                val json =
                    JSONObject()
                        .put("formatVersion", 1)
                        .put("imageFile", imageName)
                        .put("id", id)
                        .put(
                            "title",
                            "${image.frame.mode} · ${image.disposition} · ${java.time.Instant.ofEpochMilli(stamp)}",
                        )
                        .put("notes", "")
                        .put("createdAt", stamp)
                        .put("origin", view.visibleOrigin)
                        .put("sourcePath", view.visibleSourcePath)
                        .put("mode", image.frame.mode)
                        .put("disposition", image.disposition.name)
                        .put("reason", image.reason)
                        .put("width", image.frame.width)
                        .put("height", image.frame.height)
                        .put("imageKind", image.kind.name)
                        .put("displayRows", image.frame.rows)
                        .put(
                            "validRows",
                            if (image.kind == ImageKind.FRAME) image.frame.rows else JSONObject.NULL,
                        )
                        .put("firstTick", image.firstTick)
                        .put("lastTick", image.lastTick)
                        .put("clockRate", image.clockRate)
                        .put(
                            "sourceFirstPosition",
                            image.sourceClock.sourcePosition(image.firstTick),
                        )
                        .put("sourceLastPosition", image.sourceClock.sourcePosition(image.lastTick))
                        .put("sourceRate", image.sourceClock.sourceRate)
                        .put("sourceFirstSample", image.sourceClock.sourceFirstSample)
                recording?.let { json.put("recordingId", it.id) }
                var committed = false
                try {
                    val bitmap =
                        Bitmap.createBitmap(
                            image.frame.copyPixels(),
                            image.frame.width,
                            image.frame.height,
                            Bitmap.Config.ARGB_8888,
                        )
                    try {
                        val allowance = imageStorage()
                        java.io.FileOutputStream(partial).use {
                            check(
                                bitmap.compress(
                                    Bitmap.CompressFormat.PNG,
                                    100,
                                    allowance.boundedOutput(it),
                                )
                            ) {
                                "PNG encode failed"
                            }
                            it.fd.sync()
                        }
                    } finally {
                        bitmap.recycle()
                    }
                    Files.move(partial.toPath(), png.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    write(id, json)
                    committed = true
                    load()
                } finally {
                    partial.delete()
                    if (!committed) png.delete()
                }
                "Image saved in Library → Images"
            }
        }

    /** Original SSDV JPEG, with an idempotent asset ID retained across failed-save retries. */
    suspend fun saveBalloon(
        id: String,
        jpeg: ByteArray,
        metadata: JSONObject,
        commitGate: (((() -> Unit) -> Boolean))? = null,
        current: () -> Boolean,
    ) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                require(jpeg.size in 4..(8 * 1024 * 1024))
                require(jpeg[0] == 0xff.toByte() && jpeg[1] == 0xd8.toByte())
                check(current()) { "Image source changed before save" }
                val bounds =
                    android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
                require(bounds.outWidth in 1..4080 && bounds.outHeight in 1..4080) {
                    "Invalid SSDV JPEG dimensions"
                }
                require(
                    bounds.outWidth == metadata.optInt("width") &&
                        bounds.outHeight == metadata.optInt("height")
                ) {
                    "SSDV dimensions do not match metadata"
                }
                check(root.isDirectory || root.mkdirs())
                // A durable prior commit wins after an index failure; never duplicate the image.
                if (file(id, "json").isFile) {
                    load()
                    return@withLock
                }
                imageStorage().requireRoom(jpeg.size.toLong())
                val partial = file(id, "partial")
                val target = file(id, "jpg")
                val stamp = System.currentTimeMillis()
                val json =
                    JSONObject(metadata.toString())
                        .put("formatVersion", 1)
                        .put("decoder", "BALLOON")
                        .put("mode", "SSDV")
                        .put("mimeType", "image/jpeg")
                        .put("imageFile", target.name)
                        .put("id", id)
                        .put(
                            "title",
                            "${metadata.optString("callsign")} / ${metadata.optInt("imageId")} · ${metadata.optString("disposition")}",
                        )
                        .put("notes", "")
                        .put("createdAt", stamp)
                val sourcePath = metadata.optString("sourcePath")
                if (sourcePath.isNotBlank())
                    dao.all()
                        .firstOrNull {
                            File(contextRoot(), it.path).canonicalPath ==
                                File(sourcePath).canonicalPath
                        }
                        ?.let { json.put("recordingId", it.id) }
                val manifest = file(id, "commit")
                var committed = false
                try {
                    java.io.FileOutputStream(partial).use {
                        it.write(jpeg)
                        it.fd.sync()
                    }
                    check(current()) { "Image source changed during save" }
                    Files.move(
                        partial.toPath(),
                        target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                    check(current()) { "Image source changed before commit" }
                    java.io.FileOutputStream(manifest).use {
                        it.write(json.toString(2).toByteArray())
                        it.fd.sync()
                    }
                    val publish = {
                        Files.move(
                            manifest.toPath(),
                            file(id, "json").toPath(),
                            StandardCopyOption.ATOMIC_MOVE,
                        )
                        Unit
                    }
                    committed =
                        commitGate?.invoke(publish)
                            ?: if (current()) {
                                publish()
                                true
                            } else false
                    check(committed) { "Image source changed before publication" }
                    load()
                } finally {
                    partial.delete()
                    manifest.delete()
                    if (!committed) target.delete()
                }
            }
        }

    private fun contextRoot() = root.parentFile!!

    suspend fun edit(id: String, title: String, notes: String) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                require(title.isNotBlank() && title.length <= 200 && notes.length <= 2000)
                val json =
                    JSONObject(file(id, "json").readText())
                        .put("title", title.trim())
                        .put("notes", notes)
                write(id, json)
                load()
            }
        }

    suspend fun trash(id: String, deleted: Boolean) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val json =
                    JSONObject(file(id, "json").readText())
                        .put("deletedAt", if (deleted) System.currentTimeMillis() else 0)
                write(id, json)
                load()
            }
        }

    suspend fun purge(id: String) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                require(JSONObject(file(id, "json").readText()).optLong("deletedAt") > 0)
                check(file(id, "png").delete() || !file(id, "png").exists())
                check(file(id, "json").delete())
                dao.deleteDecoded(id)
                load()
            }
        }

    fun imageFile(id: String) = file(id, "png")

    companion object {
        @Volatile private var instance: DecodedStore? = null

        fun get(context: Context) =
            instance
                ?: synchronized(this) { instance ?: DecodedStore(context).also { instance = it } }
    }
}
