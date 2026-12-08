package com.halna.voicediary.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.halna.voicediary.data.RecordingEntry
import com.halna.voicediary.recording.RecordingStateHolder
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Hardware-accelerated, zero-recomposition 60/120fps Canvas waveform visualizer.
 * Smoothly interpolates 24 bars purely in the draw phase without triggering layout passes.
 */
@Composable
fun LiveWaveformBars(
    isRecording: Boolean,
    barColor: Color,
    modifier: Modifier = Modifier
) {
    val barCount = 24
    val targetBars = remember { FloatArray(barCount) { 0.12f } }
    val displayBars = remember { FloatArray(barCount) { 0.12f } }
    var frameTick by remember { mutableLongStateOf(0L) }

    LaunchedEffect(isRecording) {
        if (!isRecording) {
            targetBars.fill(0.12f)
            // Settle smoothly back to idle line
            repeat(18) {
                withFrameNanos { ts ->
                    for (i in 0 until barCount) {
                        displayBars[i] += (0.12f - displayBars[i]) * 0.22f
                    }
                    frameTick = ts
                }
            }
            displayBars.fill(0.12f)
            frameTick += 1L
        } else {
            var lastTs = 0L
            while (true) {
                withFrameNanos { ts ->
                    val dt = if (lastTs == 0L) 1f / 60f else ((ts - lastTs) / 1_000_000_000f).coerceIn(0.002f, 0.05f)
                    lastTs = ts
                    val alpha = (1f - kotlin.math.exp(-15f * dt)).coerceIn(0.08f, 0.55f)
                    RecordingStateHolder.copyWaveformInto(targetBars)
                    for (i in 0 until barCount) {
                        val t = targetBars[i].coerceIn(0.10f, 1f)
                        displayBars[i] += (t - displayBars[i]) * alpha
                    }
                    frameTick = ts
                }
            }
        }
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
    ) {
        // Read frameTick inside draw lambda ONLY -> invalidates draw phase without recomposing!
        val unusedTick = frameTick
        if (unusedTick < 0L) return@Canvas

        val gapPx = 4.dp.toPx()
        val barWidth = ((size.width - gapPx * (barCount - 1)) / barCount).coerceAtLeast(2f)
        val radius = CornerRadius(barWidth / 2f, barWidth / 2f)
        val maxH = size.height * 0.92f

        for (i in 0 until barCount) {
            val v = displayBars[i].coerceIn(0.10f, 1f)
            val h = (maxH * v).coerceAtLeast(barWidth)
            val x = i * (barWidth + gapPx)
            val y = (size.height - h) / 2f
            val alpha = if (isRecording) (0.45f + 0.55f * v) else 0.25f
            drawRoundRect(
                color = barColor.copy(alpha = alpha),
                topLeft = Offset(x, y),
                size = Size(barWidth, h),
                cornerRadius = radius
            )
        }
    }
}

@Composable
fun StatusPill(entry: RecordingEntry) {
    val (label, icon, container, content) = when {
        entry.diarySynced && entry.status == RecordingEntry.STATUS_COMPLETED -> Quad(
            "已入日记",
            Icons.Rounded.CheckCircle,
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer
        )
        entry.status == RecordingEntry.STATUS_COMPLETED -> Quad(
            "已转写",
            Icons.Rounded.CheckCircle,
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
        entry.status == RecordingEntry.STATUS_UPLOADING -> Quad(
            "加密上传",
            Icons.Rounded.CloudUpload,
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer
        )
        entry.status == RecordingEntry.STATUS_QUEUED || entry.status == RecordingEntry.STATUS_TRANSCRIBING -> Quad(
            "转写中",
            Icons.Rounded.HourglassTop,
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer
        )
        entry.status == RecordingEntry.STATUS_PENDING_KEY -> Quad(
            "待配Key",
            Icons.Rounded.Key,
            MaterialTheme.colorScheme.surfaceContainerHighest,
            MaterialTheme.colorScheme.onSurfaceVariant
        )
        entry.status == RecordingEntry.STATUS_FAILED -> Quad(
            "失败",
            Icons.Rounded.ErrorOutline,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer
        )
        else -> Quad(
            "本地加密",
            Icons.Rounded.Lock,
            MaterialTheme.colorScheme.surfaceContainerHighest,
            MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    Surface(
        color = container,
        contentColor = content,
        shape = RoundedCornerShape(100)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(14.dp))
            Text(text = label, style = MaterialTheme.typography.labelSmall)
        }
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

fun formatTimer(totalSec: Int): String {
    val safe = totalSec.coerceAtLeast(0)
    val h = safe / 3600
    val m = (safe % 3600) / 60
    val s = safe % 60
    return if (h > 0) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}

fun formatDurationMs(ms: Long): String = formatTimer(((ms + 500L) / 1000L).toInt())

fun formatDurationHuman(totalMs: Long): String {
    val totalSec = ((totalMs + 500L) / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return when {
        h > 0 && m > 0 -> "${h}小时${m}分"
        h > 0 -> "${h}小时"
        m >= 10 -> "${m}分钟"
        m > 0 && s > 0 -> "${m}分${s}秒"
        m > 0 -> "${m}分钟"
        else -> "${s}秒"
    }
}

val SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai")
private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm")
private val DATE_FMT = DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.SIMPLIFIED_CHINESE)
private val DATE_YEAR_FMT = DateTimeFormatter.ofPattern("yyyy年M月d日 EEEE", Locale.SIMPLIFIED_CHINESE)

fun parseRecordingLocalDate(iso: String): LocalDate? {
    return runCatching {
        OffsetDateTime.parse(iso).atZoneSameInstant(SHANGHAI).toLocalDate()
    }.recoverCatching {
        LocalDate.parse(iso.take(10))
    }.getOrNull()
}

fun formatLocalDateLabel(dt: LocalDate): String {
    val today = LocalDate.now(SHANGHAI)
    val fmt = if (dt.year == today.year) DATE_FMT else DATE_YEAR_FMT
    return when (dt) {
        today -> "今天 · ${dt.format(DATE_FMT)}"
        today.minusDays(1) -> "昨天 · ${dt.format(DATE_FMT)}"
        else -> dt.format(fmt)
    }
}

fun formatDateKey(iso: String): String {
    val dt = parseRecordingLocalDate(iso) ?: return iso.take(10).ifBlank { "未知日期" }
    return formatLocalDateLabel(dt)
}

data class DayGroup(
    val date: LocalDate?,
    val key: String,
    val label: String,
    val entries: List<RecordingEntry>,
    val totalDurationMs: Long,
    val topMood: String?
)

fun groupRecordingsByDay(recordings: List<RecordingEntry>): List<DayGroup> {
    val buckets = LinkedHashMap<String, Pair<LocalDate?, MutableList<RecordingEntry>>>()
    for (entry in recordings) {
        val date = parseRecordingLocalDate(entry.startedAt)
        val key = date?.toString() ?: entry.startedAt.take(10).ifBlank { "unknown" }
        val pair = buckets.getOrPut(key) { date to mutableListOf() }
        pair.second.add(entry)
    }
    return buckets.entries.map { (key, pair) ->
        val (date, list) = pair
        val totalMs = list.sumOf { it.durationMs.coerceAtLeast(0L) }
        val topMood = list.asSequence()
            .map { it.mood.trim() }
            .filter { it.isNotBlank() && it != "中性无情绪" }
            .flatMap { it.split(" / ").asSequence() }
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .groupingBy { it }
            .eachCount()
            .maxByOrNull { it.value }
            ?.key
        DayGroup(
            date = date,
            key = key,
            label = date?.let { formatLocalDateLabel(it) } ?: "未知日期",
            entries = list,
            totalDurationMs = totalMs,
            topMood = topMood
        )
    }
}

fun formatTimeRange(startedIso: String, endedIso: String): String {
    val s = runCatching { OffsetDateTime.parse(startedIso).atZoneSameInstant(SHANGHAI).format(TIME_FMT) }
        .getOrDefault(startedIso.substringAfter("T", "").take(5))
    val e = runCatching { OffsetDateTime.parse(endedIso).atZoneSameInstant(SHANGHAI).format(TIME_FMT) }
        .getOrDefault(endedIso.substringAfter("T", "").take(5))
    return if (s.isNotBlank() && e.isNotBlank() && s != e) "$s – $e" else s.ifBlank { "--:--" }
}
