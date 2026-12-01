package dev.carpathian.sdr.core

/** Bounded UI history only. Navigation must never control receiver/decoder lifetime. */
object ScreenHistory {
    private val screens = setOf("Radio", "Channels", "Library", "Satellites")

    fun sanitize(history: List<String>) =
        history.filter { it in screens }.ifEmpty { listOf("Radio") }

    fun push(history: List<String>, target: String): List<String> {
        require(target in screens)
        val valid = sanitize(history)
        if (valid.last() == target) return valid
        return (valid + target).let {
            if (it.size <= 32) it else listOf(it.first()) + it.takeLast(31)
        }
    }

    fun back(history: List<String>): List<String> =
        sanitize(history).let { if (it.size > 1) it.dropLast(1) else listOf("Radio") }
}
