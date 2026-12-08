package com.halna.voicediary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.halna.voicediary.data.RecordingEntry
import com.halna.voicediary.recording.PlaybackUiState

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RecordingDetailSheet(
    entry: RecordingEntry,
    playbackState: PlaybackUiState,
    onDismiss: () -> Unit,
    onTogglePlay: () -> Unit,
    onSeek: (Int) -> Unit,
    onRetry: () -> Unit,
    onOpenDebugLog: () -> Unit = {},
    onDelete: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val clipboard = LocalClipboardManager.current
    val isCurrent = playbackState.playingClientId == entry.clientId
    val totalMs = if (isCurrent && playbackState.durationMs > 0) playbackState.durationMs else entry.durationMs.toInt().coerceAtLeast(1)
    val livePosMs = if (isCurrent) playbackState.positionMs.coerceIn(0, totalMs) else 0

    // Smooth local drag state so dragging the slider never spams MediaPlayer.seekTo() per frame
    var isDraggingSlider by remember(entry.clientId) { mutableStateOf(false) }
    var dragPosMs by remember(entry.clientId) { mutableFloatStateOf(0f) }
    val displayPosMs = if (isDraggingSlider) dragPosMs.toInt().coerceIn(0, totalMs) else livePosMs

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${formatDateKey(entry.startedAt)} · ${formatTimeRange(entry.startedAt, entry.endedAt)}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = entry.displayTitle,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                StatusPill(entry)
            }

            val hasAudio = entry.fileSizeBytes > 0L || !entry.localEncPath.isNullOrBlank()
            if (hasAudio) {
            // Player card
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    FilledIconButton(
                        onClick = onTogglePlay,
                        modifier = Modifier.size(44.dp)
                    ) {
                        when {
                            isCurrent && playbackState.isLoading ->
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                            isCurrent && playbackState.isPlaying ->
                                Icon(Icons.Rounded.Pause, contentDescription = "暂停")
                            else ->
                                Icon(Icons.Rounded.PlayArrow, contentDescription = "播放")
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Slider(
                            value = displayPosMs.toFloat().coerceIn(0f, totalMs.toFloat()),
                            onValueChange = { newVal ->
                                isDraggingSlider = true
                                dragPosMs = newVal
                            },
                            onValueChangeFinished = {
                                val target = dragPosMs.toInt().coerceIn(0, totalMs)
                                isDraggingSlider = false
                                onSeek(target)
                            },
                            valueRange = 0f..totalMs.toFloat(),
                            enabled = isCurrent && !playbackState.isLoading
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = formatDurationMs(displayPosMs.toLong()),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = formatDurationMs(totalMs.toLong()),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
            } else {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                ) {
                    Text(
                        text = "语音输入法文字补录 · 已自动并入声记与待办分析（无音频文件）",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    )
                }
            }

            // Diary sync banner
            if (entry.diarySynced) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.AutoStories, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(
                            text = "已同步至 Obsidian 日记与 Halna AI 笔记",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            // Metadata chips
            if (entry.mood.isNotBlank() || entry.scene.isNotBlank() || entry.speakers.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (entry.mood.isNotBlank()) {
                        AssistChip(onClick = {}, label = { Text("情绪：${entry.mood}") })
                    }
                    if (entry.scene.isNotBlank()) {
                        AssistChip(onClick = {}, label = { Text("场景：${entry.scene}") })
                    }
                    entry.speakers.forEach { sp ->
                        AssistChip(onClick = {}, label = { Text(sp) })
                    }
                }
            }

            // Transcript section
            if (entry.segments.isNotEmpty()) {
                Text(
                    text = "说话人时间轴",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        entry.segments.forEachIndexed { index, seg ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = seg.speaker.ifBlank { "说话人" },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = formatTimer(seg.startSec.toInt()),
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.outline
                                    )
                                }
                                Text(
                                    text = seg.text,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                            if (index < entry.segments.lastIndex) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            }
                        }
                    }
                }
            } else if (entry.transcript.isNotBlank()) {
                Text(
                    text = "转写全文",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest
                ) {
                    Text(
                        text = entry.transcript,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp)
                    )
                }
            }

            // Always show rich expandable error details whenever errorMessage exists or status is FAILED
            val showErrCard = !entry.errorMessage.isNullOrBlank() ||
                entry.status == RecordingEntry.STATUS_FAILED ||
                (isCurrent && !playbackState.error.isNullOrBlank())
            if (showErrCard) {
                var showFullDiag by remember(entry.clientId, entry.errorMessage, playbackState.error) {
                    mutableStateOf(false)
                }
                val errSummary = listOfNotNull(
                    entry.errorMessage?.takeIf { it.isNotBlank() },
                    if (isCurrent) playbackState.error?.takeIf { it.isNotBlank() } else null
                ).joinToString("\n").ifBlank { "处理失败（状态：${entry.status}）" }
                val diagText = buildString {
                    appendLine("状态: ${entry.status}")
                    appendLine("clientId: ${entry.clientId}")
                    appendLine("serverId: ${entry.serverId ?: "(尚未上传)"}")
                    appendLine("音频大小: ${entry.fileSizeBytes} bytes")
                    appendLine("本地文件: ${if (!entry.localEncPath.isNullOrBlank()) "存在" else "无"}")
                    appendLine("时间: ${entry.startedAt} ~ ${entry.endedAt}")
                    appendLine("报错摘要: $errSummary")
                    if (isCurrent && !playbackState.errorDetail.isNullOrBlank()) {
                        appendLine("播放详情: ${playbackState.errorDetail}")
                    }
                }.trimEnd()

                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "报错详情",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            TextButton(onClick = { showFullDiag = !showFullDiag }) {
                                Text(if (showFullDiag) "收起诊断信息" else "展开完整诊断")
                            }
                        }
                        Text(text = errSummary, style = MaterialTheme.typography.bodyMedium)
                        if (showFullDiag) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.75f),
                                contentColor = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = diagText,
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { clipboard.setText(AnnotatedString(diagText)) }
                            ) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("复制报错")
                            }
                            TextButton(onClick = onOpenDebugLog) {
                                Text("打开调试日志")
                            }
                        }
                    }
                }
            }

            // Action row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (entry.transcript.isNotBlank()) {
                    FilledTonalButton(
                        onClick = { clipboard.setText(AnnotatedString(entry.transcript)) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("复制文本")
                    }
                }
                if (entry.status != RecordingEntry.STATUS_COMPLETED || !entry.diarySynced) {
                    OutlinedButton(
                        onClick = onRetry,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("重新同步")
                    }
                }
            }

            TextButton(
                onClick = {
                    onDelete()
                    onDismiss()
                },
                modifier = Modifier.align(Alignment.End)
            ) {
                Icon(
                    Icons.Rounded.DeleteOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("删除此条录音", color = MaterialTheme.colorScheme.error)
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}
