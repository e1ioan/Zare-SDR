package dev.carpathian.sdr.core

/** Compact export with explicit eviction count; bounded by characters and lines. */
class DiagnosticLog(private val maxChars: Int = 8000, private val maxLines: Int = 80) {
    init {
        require(maxChars >= 512 && maxLines > 0)
    }

    private val lines = ArrayDeque<String>()
    private var chars = 0
    private var omitted = 0

    @Synchronized
    fun add(line: String) {
        val value = line.take(500)
        while (
            lines.isNotEmpty() && (chars + value.length + 1 > maxChars || lines.size >= maxLines)
        ) {
            chars -= lines.removeFirst().length + 1
            omitted++
        }
        lines.addLast(value)
        chars += value.length + 1
    }

    @Synchronized
    fun text(): String = buildString {
        if (omitted > 0) appendLine("$omitted older log lines omitted")
        lines.forEach { appendLine(it) }
    }
}
