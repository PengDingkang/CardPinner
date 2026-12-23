package org.hdhmc.cardpinner.hook

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Recent log lines of one hooked process, kept for the module app's log export. Bounded by
 * line count and characters; the oldest lines go first. Callers log scenarios, outcomes and
 * counts, never card data, and pass errors through [describeErrorForExport]. Thread-safe.
 */
internal class LogBuffer(private val maxLines: Int = MAX_LINES, private val maxChars: Int = MAX_CHARS) {
    companion object {
        const val MAX_LINES = 600
        const val MAX_CHARS = 96 * 1024
        private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")

        /** One line: local time, a level letter and the message. */
        fun line(timeMillis: Long, level: Char, message: String, zone: ZoneId = ZoneId.systemDefault()): String =
            "${TIME.format(Instant.ofEpochMilli(timeMillis).atZone(zone))} $level $message"
    }

    private val lines = ArrayDeque<String>()
    private var chars = 0

    /** Changes with every change of the lines, so a flush can skip a buffer it already wrote. */
    @Volatile var version = 0L
        private set

    /** Adds [text]; each of its lines becomes one entry. */
    @Synchronized
    fun add(text: String) {
        for (line in text.lineSequence()) {
            val entry = line.take(maxChars)
            lines.addLast(entry)
            chars += entry.length + 1
        }
        version++
        trim()
    }

    /** Puts [older] lines, from an earlier process or module generation, before the current ones. */
    @Synchronized
    fun restore(older: List<String>) {
        for (index in older.indices.reversed()) {
            val entry = older[index].take(maxChars)
            lines.addFirst(entry)
            chars += entry.length + 1
        }
        version++
        trim()
    }

    @Synchronized
    fun snapshot(): List<String> = lines.toList()

    @Synchronized
    fun text(): String = lines.joinToString("\n")

    private fun trim() {
        while (lines.size > maxLines || chars > maxChars) chars -= lines.removeFirst().length + 1
    }
}

/**
 * [error] for the log export: the class of each cause and the first [frames] frames of the
 * innermost one. A message is kept only for errors the runtime raises about code symbols
 * (reflection, linkage, casts), which name classes and members and help tell which tsmclient
 * member changed. Other messages may come from tsmclient code that saw card data, so they are
 * left out, as in [describeError].
 */
internal fun describeErrorForExport(error: Throwable, frames: Int = 8): List<String> {
    val chain = generateSequence(error) { it.cause }.take(8).toList()
    val causes = chain.joinToString(" <- ") { cause ->
        val aboutSymbols = cause is ReflectiveOperationException || cause is LinkageError || cause is ClassCastException
        val message = cause.message?.takeIf { aboutSymbols && it.isNotBlank() }?.take(300)
        if (message == null) cause.javaClass.name else "${cause.javaClass.name}: $message"
    }
    return listOf(causes) + chain.last().stackTrace.take(frames).map { "at $it" }
}

/** The start of a check ID, enough to match a log line to a receipt. */
internal fun shortId(id: String): String = id.take(8).ifBlank { "none" }
