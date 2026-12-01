package dev.carpathian.sdr

import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.library.*
import java.io.File
import kotlinx.coroutines.*

/** Activity-scoped file operations; launcher registrations remain in their original owner/order. */
internal class ActivityMediaFiles(private val activity: ComponentActivity) {
    var fileBusy by mutableStateOf(false)
    var audioActionStatus by mutableStateOf("")
    var exportRecordingId: String? = null
    var exportDecodedId: String? = null
    private val library
        get() = LibraryRepository.get(activity)

    private val decoded
        get() = DecodedStore.get(activity)

    private val radio
        get() = RadioService.radio

    private val audioDirectory
        get() = File(activity.filesDir, "audio")

    private val iqDirectory
        get() = File(activity.filesDir, "iq")

    private suspend fun refreshLibrary() = library.refresh()

    fun saveDecoded() =
        with(activity) {
            registerForActivityResult(
                object : ActivityResultContracts.CreateDocument("image/png") {
                    override fun createIntent(
                        context: android.content.Context,
                        input: String,
                    ): android.content.Intent =
                        super.createIntent(context, input)
                            .setType(
                                if (input.endsWith(".jpg", true)) "image/jpeg" else "image/png"
                            )
                }
            ) { uri ->
                val id = exportDecodedId
                exportDecodedId = null
                if (uri != null && id != null)
                    lifecycleScope.launch(Dispatchers.IO) {
                        try {
                            (contentResolver.openOutputStream(uri) ?: error("Cannot open output"))
                                .use { output ->
                                    decoded.imageFile(id).inputStream().use { it.copyTo(output) }
                                }
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) {
                                audioActionStatus = "Image export failed: ${e.message}"
                            }
                        }
                    }
            }
        }

    @android.annotation.SuppressLint(
        "UsableSpace"
    ) // Budget actual free bytes, without claiming reclaimable caches.
    fun importAudio() =
        with(activity) {
            registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null)
                    lifecycleScope.launch {
                        fileBusy = true
                        audioActionStatus = "Importing WAV…"
                        try {
                            withContext(Dispatchers.IO) {
                                check(audioDirectory.isDirectory || audioDirectory.mkdirs()) {
                                    "Cannot create audio folder"
                                }
                                val available = audioDirectory.usableSpace
                                check(available > 32_000_000) { "Less than 32 MB free storage" }
                                val original =
                                    runCatching {
                                            contentResolver
                                                .query(
                                                    uri,
                                                    arrayOf(OpenableColumns.DISPLAY_NAME),
                                                    null,
                                                    null,
                                                    null,
                                                )
                                                ?.use { cursor ->
                                                    if (cursor.moveToFirst()) cursor.getString(0)
                                                    else "audio"
                                                }
                                        }
                                        .getOrNull() ?: "audio"
                                val stem =
                                    original
                                        .substringBeforeLast('.', original)
                                        .filter { it.isLetterOrDigit() || it in "._- " }
                                        .take(48)
                                        .trim()
                                        .ifBlank { "audio" }
                                val stamp =
                                    java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)
                                        .format(
                                            java.time.format.DateTimeFormatter.ofPattern(
                                                "yyyyMMdd-HHmmss"
                                            )
                                        )
                                val file =
                                    File(
                                        audioDirectory,
                                        "Imported-$stamp-${java.util.UUID.randomUUID().toString().take(8)}-$stem.wav",
                                    )
                                val job = currentCoroutineContext()
                                (contentResolver.openInputStream(uri) ?: error("Cannot open WAV"))
                                    .use { input ->
                                        WavImport.copy(
                                            input,
                                            file,
                                            minOf(WavFile.MAX_BYTES, available - 16_000_000),
                                        ) {
                                            job.ensureActive()
                                        }
                                    }
                            }
                            refreshLibrary()
                            audioActionStatus = "WAV imported"
                            radio.log("WAV import complete")
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            audioActionStatus = "Cannot import WAV: ${e.message}"
                            radio.log(audioActionStatus)
                        } finally {
                            fileBusy = false
                        }
                    }
            }
        }

    fun saveRecording() =
        with(activity) {
            registerForActivityResult(
                ActivityResultContracts.CreateDocument("application/octet-stream")
            ) { uri ->
                val id = exportRecordingId
                exportRecordingId = null
                if (uri != null && id != null)
                    lifecycleScope.launch {
                        fileBusy = true
                        try {
                            withContext(Dispatchers.IO) {
                                (contentResolver.openOutputStream(uri, "wt")
                                        ?: error("Cannot open destination"))
                                    .use { library.export(id, it) }
                            }
                            audioActionStatus = "Recording exported"
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            audioActionStatus = "Cannot export recording: ${e.message}"
                        } finally {
                            fileBusy = false
                        }
                    }
            }
        }

    fun openIq() =
        with(activity) {
            registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null)
                    lifecycleScope.launch {
                        fileBusy = true
                        try {
                            withContext(Dispatchers.IO) {
                                val original =
                                    contentResolver
                                        .query(
                                            uri,
                                            arrayOf(OpenableColumns.DISPLAY_NAME),
                                            null,
                                            null,
                                            null,
                                        )
                                        ?.use { if (it.moveToFirst()) it.getString(0) else "IQ" }
                                        ?: "IQ"
                                (contentResolver.openInputStream(uri) ?: error("Cannot open clip"))
                                    .use { importRecordedIq(it, iqDirectory, original) }
                            }
                            refreshLibrary()
                            audioActionStatus = "IQ imported; open it in Library to replay"
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            audioActionStatus = "Cannot import IQ: ${e.message}"
                        } finally {
                            fileBusy = false
                        }
                    }
            }
        }
}
