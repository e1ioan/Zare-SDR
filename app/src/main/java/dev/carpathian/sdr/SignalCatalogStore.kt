package dev.carpathian.sdr

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import dev.carpathian.sdr.core.signalid.SignalCatalog
import dev.carpathian.sdr.core.signalid.SignalCatalogFile
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class SignalCatalogState(
    val catalog: SignalCatalog? = null,
    val busy: Boolean = false,
    val message: String? = null,
)

/** Separate from radio/session settings. One app-private validated copy; import is atomic. */
internal class SignalCatalogStore(
    context: Context,
    storageName: String = "signal-catalog-v1.json",
) {
    private val app = context.applicationContext
    private val disk = AtomicFile(File(app.filesDir, storageName))
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(SignalCatalogState())
    val state = mutable.asStateFlow()
    private var loaded = false

    suspend fun load() = withContext(Dispatchers.IO) { mutex.withLock { loadLocked() } }

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        try {
            val parsed =
                disk.openRead().use { SignalCatalogFile.parse(SignalCatalogFile.readBytes(it)) }
            mutable.value = SignalCatalogState(parsed)
        } catch (_: FileNotFoundException) {
            // No imported database on a clean installation.
        } catch (e: Exception) {
            mutable.value =
                SignalCatalogState(message = "Stored database is unreadable. Import a new file.")
        }
    }

    suspend fun import(uri: Uri) = importFrom {
        app.contentResolver.openInputStream(uri) ?: error("Cannot open selected database")
    }

    internal suspend fun importFrom(open: () -> InputStream) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                loadLocked()
                mutable.value = mutable.value.copy(busy = true, message = null)
                try {
                    val bytes = open().use { SignalCatalogFile.readBytes(it) }
                    install(bytes, "Database imported")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    mutable.value =
                        mutable.value.copy(
                            message = "Import failed: ${e.message?.take(180) ?: "invalid database"}"
                        )
                } finally {
                    mutable.value = mutable.value.copy(busy = false)
                }
            }
        }

    private fun install(bytes: ByteArray, message: String) {
        val catalog = SignalCatalogFile.parse(bytes)
        val stream = disk.startWrite()
        try {
            stream.write(bytes)
            disk.finishWrite(stream)
        } catch (e: Exception) {
            disk.failWrite(stream)
            throw e
        }
        loaded = true
        mutable.value = SignalCatalogState(catalog, message = message)
    }

    suspend fun backup(): String =
        mutex.withLock {
            try {
                val bytes = disk.openRead().use(SignalCatalogFile::readBytes)
                SignalCatalogFile.parse(bytes)
                java.util.Base64.getEncoder().encodeToString(bytes)
            } catch (e: FileNotFoundException) {
                if (disk.baseFile.exists()) throw e
                ""
            }
        }

    suspend fun restore(encoded: String) =
        mutex.withLock {
            if (encoded.isEmpty()) {
                disk.delete()
                check(!disk.baseFile.exists()) { "Cannot reset signal database" }
                loaded = true
                mutable.value = SignalCatalogState()
            } else install(java.util.Base64.getDecoder().decode(encoded), "Database restored")
        }

    companion object {
        private var shared: SignalCatalogStore? = null

        @Synchronized
        fun get(context: Context): SignalCatalogStore =
            shared ?: SignalCatalogStore(context).also { shared = it }
    }
}
