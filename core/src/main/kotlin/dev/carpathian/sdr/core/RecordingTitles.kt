package dev.carpathian.sdr.core

object RecordingTitles {
    private val imported = Regex("^Imported-[0-9]{8}-[0-9]{6}-[a-fA-F0-9]{8}-(.+)$")

    fun fromFilename(filename: String): String {
        val stem = filename.substringBeforeLast('.', filename)
        return imported.matchEntire(stem)?.groupValues?.get(1) ?: stem
    }

    fun display(title: String, path: String): String {
        val filename = path.substringAfterLast('/')
        return if (title.isBlank() || title == filename.substringBeforeLast('.', filename))
            fromFilename(filename)
        else title
    }

    fun exportName(title: String, extension: String): String =
        title
            .filter { it.isLetterOrDigit() || it in " ._-" }
            .trim()
            .take(80)
            .ifBlank { "Recording" } + "." + extension
}
