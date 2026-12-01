package dev.carpathian.sdr

import dev.carpathian.sdr.core.*
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

internal fun openRecordedIq(file: File): RecordedIqSource =
    if (file.extension == "sigmf") SigMfReplaySource(file)
    else ReplaySource(file)

internal fun importRecordedIq(input: InputStream, directory: File, originalName: String) {
    check(directory.isDirectory || directory.mkdirs()) { "Cannot create IQ storage" }
    val partial = File.createTempFile(".iq-import-", ".partial", directory)
    try {
        val source = input.buffered()
        source.mark(512)
        val magic = ByteArray(8)
        DataInputStream(source).readFully(magic)
        source.reset()
        val legacy = magic.toString(Charsets.US_ASCII) in setOf("ASDRIQ01", "ASDRIQ02")
        partial.outputStream().buffered().use { output ->
            if (legacy) ReferenceIq.copyClip(source, output)
            else {
                val header = ByteArray(512)
                DataInputStream(source).readFully(header)
                require(String(header, 257, 5, Charsets.US_ASCII) == "ustar") {
                    "Select an ASDRIQ clip or an uncompressed SigMF archive"
                }
                source.reset()
                val buffer = ByteArray(32768)
                val available = (directory.usableSpace - 16_000_000L).coerceAtLeast(0L)
                var remaining = minOf(SigMfArchive.MAX_BYTES, available)
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    require(count > 0 && count <= remaining) {
                        when {
                            count == 0 -> "No progress reading SigMF archive"
                            available < SigMfArchive.MAX_BYTES -> "Insufficient storage for SigMF import"
                            else -> "SigMF archive exceeds the size limit"
                        }
                    }
                    output.write(buffer, 0, count)
                    remaining -= count
                }
            }
        }
        if (legacy) ReferenceIq.inspect(partial)
        else {
            val contents = SigMfArchive.inspect(partial)
            val replay = SigMfReplaySource(partial, contents)
            AcquisitionSession.validateReceiver(
                replay,
                replay.replayConfig,
                dev.carpathian.sdr.core.ReceiverInput.from(replay),
            )
            require(
                contents.recording.samples <=
                    contents.recording.sampleRate * ReferenceIq.MAX_DURATION_SECONDS.toLong()
            ) {
                "IQ clips must be at most ${ReferenceIq.MAX_DURATION_SECONDS} seconds"
            }
        }
        val stem = originalName.substringBeforeLast('.').filter { it.isLetterOrDigit() || it in "._- " }
            .take(48).trim().ifBlank { "IQ" }
        val stamp = LocalDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        val extension = if (legacy) "asdriq" else "sigmf"
        val destination = File(directory, "Imported-$stamp-${UUID.randomUUID().toString().take(8)}-$stem.$extension")
        Files.move(partial.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
    } finally {
        partial.delete()
    }
}
