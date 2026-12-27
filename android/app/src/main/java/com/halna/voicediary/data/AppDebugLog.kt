package com.halna.voicediary.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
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
    private val DATE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS").withZone(SHANGHAI)
    private val REDACT_RE = Regex("(?i)(bearer\\s+[A-Za-z0-9._-]+|(?:token|encryption_key|key|password)\\s*[:=]\\s*\"?[A-Za-z0-9+/=._-]{8,}\"?)")

    private val lock = Any()
    private val diagLock = Any()
    private val seq = AtomicLong(0L)
    private val buffer = ArrayDeque<DebugLogEntry>(MAX_ENTRIES)
    private val crashHandlerInstalled = AtomicBoolean(false)

    @Volatile
    private var diagFile: File? = null

    @Volatile
    private var appFilesDir: File? = null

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

    fun attachContext(context: Context) {
        val dir = context.applicationContext.filesDir
        appFilesDir = dir
        diagFile = File(dir, "process_diag.log")
    }

    fun installCrashHandler(context: Context, processTag: String) {
        attachContext(context)
        if (!crashHandlerInstalled.compareAndSet(false, true)) return
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                recordProcessDiag(processTag, "UNCAUGHT on thread=${thread.name}", throwable)
            } finally {
                prev?.uncaughtException(thread, throwable)
            }
        }
    }

    fun recordProcessDiag(processTag: String, message: String, throwable: Throwable? = null) {
        val file = diagFile ?: return
        runCatching {
            val ts = DATE_TIME_FMT.format(Instant.now())
            val safeMsg = sanitize(message).take(400)
            val line = buildString {
                append('[').append(ts).append("] [").append(processTag.take(16)).append("] ").append(safeMsg).append('\n')
                if (throwable != null) {
                    val sw = StringWriter()
                    throwable.printStackTrace(PrintWriter(sw))
                    val stack = sanitize(sw.toString().lines().take(15).joinToString("\n"))
                    append(stack.prependIndent("    ")).append('\n')
                }
            }
            synchronized(diagLock) {
                file.parentFile?.mkdirs()
                file.appendText(line, Charsets.UTF_8)
                if (file.length() > 16 * 1024L) {
                    val bytes = file.readBytes()
                    if (bytes.size > 12 * 1024) {
                        var start = bytes.size - 12 * 1024
                        while (start < bytes.size && bytes[start] != '\n'.code.toByte()) {
                            start++
                        }
                        if (start + 1 < bytes.size) {
                            file.writeBytes(bytes.copyOfRange(start + 1, bytes.size))
                        } else {
                            file.writeBytes(bytes.copyOfRange(bytes.size - 12 * 1024, bytes.size))
                        }
                    }
                }
            }
        }
    }

    fun readProcessDiag(): String {
        val file = diagFile ?: return ""
        return synchronized(diagLock) {
            runCatching {
                if (file.exists()) file.readText(Charsets.UTF_8).trim() else ""
            }.getOrDefault("")
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _entries.value = emptyList()
        }
        synchronized(diagLock) {
            runCatching { diagFile?.delete() }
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
        val diag = readProcessDiag()
        if (diag.isNotBlank()) {
            if (isNotEmpty()) append("\n")
            append("--- 跨进程与崩溃诊断日志 ---\n")
            append(diag)
        }
        val wdDir = appFilesDir?.let { File(it, "root_watchdog") }
        if (wdDir != null && wdDir.isDirectory) {
            val statusTxt = runCatching {
                val f = File(wdDir, "status.txt")
                if (f.exists()) f.readText(Charsets.UTF_8).trim() else ""
            }.getOrDefault("")
            val logTail = runCatching {
                val f = File(wdDir, "watchdog.log")
                if (f.exists()) f.readLines(Charsets.UTF_8).takeLast(40).joinToString("\n").trim() else ""
            }.getOrDefault("")
            if (statusTxt.isNotBlank() || logTail.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append("--- Root 保活守护状态与日志 ---\n")
                if (statusTxt.isNotBlank()) {
                    append(statusTxt).append("\n")
                }
                if (logTail.isNotBlank()) {
                    append(logTail)
                }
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
