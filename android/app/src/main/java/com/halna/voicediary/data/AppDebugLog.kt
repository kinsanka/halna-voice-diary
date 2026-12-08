package com.halna.voicediary.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

enum class DebugLevel(val label: String) {
    INFO("INFO"),
    WARN("WARN"),
    ERROR("ERROR")
}

data class DebugLogEntry(
    val id: Long,
    val timestamp: String,
    val level: DebugLevel,
    val tag: String,
    val message: String,
    val detail: String = ""
)

/**
 * Ephemeral in-memory ring-buffer debug logger (max 300 entries, never written to disk).
 * Automatically redacts Bearer tokens and encryption keys so copied logs stay safe to share.
 */
object AppDebugLog {

    private const val MAX_ENTRIES = 300
    private val SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai")
    private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(SHANGHAI)
    private val REDACT_RE = Regex("(?i)(bearer\\s+[A-Za-z0-9._-]+|(?:token|encryption_key|key|password)\\s*[:=]\\s*\"?[A-Za-z0-9+/=._-]{8,}\"?)")

    private val lock = Any()
    private val seq = AtomicLong(0L)
    private val buffer = ArrayDeque<DebugLogEntry>(MAX_ENTRIES)

    private val _entries = MutableStateFlow<List<DebugLogEntry>>(emptyList())
    val entries: StateFlow<List<DebugLogEntry>> = _entries.asStateFlow()

    fun i(tag: String, message: String, detail: String = "") {
        append(DebugLevel.INFO, tag, message, detail)
    }

    fun w(tag: String, message: String, detail: String = "") {
        append(DebugLevel.WARN, tag, message, detail)
    }

    fun e(tag: String, message: String, throwable: Throwable? = null, detail: String = "") {
        val stack = if (throwable != null) {
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            sw.toString().lines().take(18).joinToString("\n")
        } else {
            ""
        }
        val combined = listOf(detail.trim(), stack.trim()).filter { it.isNotEmpty() }.joinToString("\n\n")
        append(DebugLevel.ERROR, tag, message, combined)
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _entries.value = emptyList()
        }
    }

    fun exportText(list: List<DebugLogEntry> = _entries.value): String = buildString {
        for (e in list) {
            append("[${e.timestamp}] [${e.level.label}] [${e.tag}] ${e.message}\n")
            if (e.detail.isNotBlank()) {
                append(e.detail.prependIndent("    "))
                append("\n")
            }
        }
    }.trimEnd()

    private fun append(level: DebugLevel, tag: String, message: String, detail: String) {
        val entry = DebugLogEntry(
            id = seq.incrementAndGet(),
            timestamp = TIME_FMT.format(Instant.now()),
            level = level,
            tag = tag.take(16),
            message = sanitize(message).take(400),
            detail = sanitize(detail).take(2400)
        )
        synchronized(lock) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            _entries.value = buffer.toList().asReversed()
        }
    }

    private fun sanitize(raw: String): String {
        if (raw.isEmpty()) return ""
        return REDACT_RE.replace(raw, "[REDACTED]")
    }
}
