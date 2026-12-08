package com.halna.voicediary.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.halna.voicediary.data.CoachFeedback
import com.halna.voicediary.data.CoachOverview
import com.halna.voicediary.data.CoachTask
import com.halna.voicediary.data.UsageSnapshot
import com.halna.voicediary.recording.UsageStatsCollector

/**
 * Minimal voice-driven Todo / Done + Haruna strict-coach status view.
 * Users simply talk to ShengJi; AI extracts todos, willingness, completions, and Haruna coaches them.
 */
@Composable
fun CoachTabContent(
    overview: CoachOverview,
    isServerConfigured: Boolean,
    onToggleTask: (String) -> Unit,
    onDeleteTask: (String) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    var selectedSegment by remember { mutableIntStateOf(0) } // 0 = 待办, 1 = 已办
    var showFeedbackHistory by remember { mutableStateOf(false) }

    val items = if (selectedSegment == 0) overview.todos else overview.done

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "haruna_mood_card") {
            HarunaCoachHeroCard(
                feedback = overview.latestFeedback,
                historyCount = overview.recentFeedback.size,
                expanded = showFeedbackHistory,
                recentHistory = overview.recentFeedback,
                isServerConfigured = isServerConfigured,
                onToggleExpand = { showFeedbackHistory = !showFeedbackHistory },
                onOpenSettings = onOpenSettings
            )
        }

        item(key = "segment_toggle") {
            val segments = listOf(
                0 to "待办 (${overview.stats.todoCount})",
                1 to "已办 (${overview.done.size})"
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                segments.forEachIndexed { idx, (value, label) ->
                    SegmentedButton(
                        selected = selectedSegment == value,
                        onClick = { selectedSegment = value },
                        shape = SegmentedButtonDefaults.itemShape(index = idx, count = segments.size)
                    ) {
                        Text(label, maxLines = 1)
                    }
                }
            }
        }

        if (items.isEmpty()) {
            item(key = "empty_tasks") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp, horizontal = 20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CuteAiBotIcon(
                            mood = if (selectedSegment == 0) "calm" else "proud",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(44.dp)
                        )
                        Text(
                            text = if (selectedSegment == 0) "暂无待办事项" else "暂无已完成事项",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "直接开口对「声记」说你想做的事、不想做的理由，或者刚做完的事，AI 会自动归类到待办/已办，不需要手动打字。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(items = items, key = { it.id }) { task ->
                MinimalTaskCard(
                    task = task,
                    onToggle = { onToggleTask(task.id) },
                    onDelete = { onDeleteTask(task.id) }
                )
            }
        }

        item(key = "usage_summary_card") {
            val ctx = LocalContext.current
            val hasUsage = remember(overview.usageToday) { UsageStatsCollector.hasPermission(ctx) }
            UsageSummaryCard(
                usage = overview.usageToday,
                hasPermission = hasUsage,
                onGrantClick = { UsageStatsCollector.openUsageAccessSettings(ctx) }
            )
        }

        item(key = "bottom_pad") {
            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

@Composable
private fun UsageSummaryCard(
    usage: UsageSnapshot?,
    hasPermission: Boolean,
    onGrantClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (!hasPermission) Modifier.clickable(onClick = onGrantClick) else Modifier),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "今日应用使用时长",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
                if (hasPermission && usage != null) {
                    val hrs = usage.totalMinutes / 60
                    val mins = usage.totalMinutes % 60
                    val updatedHm = usage.updatedAt.takeIf { it.length >= 16 }?.substring(11, 16)
                    val totalStr = if (hrs > 0) "共 ${hrs}小时${mins}分" else "共 ${mins} 分钟"
                    Text(
                        text = if (updatedHm != null) "$totalStr · $updatedHm" else totalStr,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (!hasPermission) {
                Text(
                    text = "点此开启「使用情况访问权限」，让哈尔娜知道你各应用用了多久，发现你摸鱼刷手机时直接提醒你。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else if (usage == null || usage.apps.isEmpty()) {
                Text(
                    text = "已授权，稍后刷新即可同步今日各应用使用时长。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                var showAllApps by remember { mutableStateOf(false) }
                val visibleApps = if (showAllApps) usage.apps else usage.apps.take(8)
                visibleApps.forEach { app ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = app.label,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        val durText = if (app.totalMinutes >= 60) {
                            "${app.totalMinutes / 60}h ${app.totalMinutes % 60}m"
                        } else {
                            "${app.totalMinutes} 分钟"
                        }
                        val recentSuffix = if (app.recentMinutes >= 5) " · 近半小时 ${app.recentMinutes}m" else ""
                        Text(
                            text = durText + recentSuffix,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (app.recentMinutes >= 18) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (usage.apps.size > 8) {
                    TextButton(
                        onClick = { showAllApps = !showAllApps },
                        modifier = Modifier.align(Alignment.End),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = if (showAllApps) "收起" else "展开全部（共 ${usage.apps.size} 个应用）",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HarunaCoachHeroCard(
    feedback: CoachFeedback?,
    historyCount: Int,
    expanded: Boolean,
    recentHistory: List<CoachFeedback>,
    isServerConfigured: Boolean,
    onToggleExpand: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val mood = feedback?.mood ?: "calm"
    val (moodLabel, container, onContainer) = when (mood) {
        "annoyed" -> Triple(
            "有点生气",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer
        )
        "pouty" -> Triple(
            "闹别扭中",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer
        )
        "strict", "concerned" -> Triple(
            if (mood == "strict") "严格督促中" else "发现异常提醒",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
        "proud" -> Triple(
            "认可进步",
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer
        )
        else -> Triple(
            "待命中",
            MaterialTheme.colorScheme.surfaceContainerHigh,
            MaterialTheme.colorScheme.onSurface
        )
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                if (!isServerConfigured) onOpenSettings() else if (historyCount > 1) onToggleExpand()
            },
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = container, contentColor = onContainer)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CuteAiBotIcon(
                        mood = mood,
                        tint = onContainer,
                        modifier = Modifier.size(26.dp)
                    )
                    Text(
                        text = "哈尔娜 · $moodLabel",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (feedback != null && feedback.createdAt.length >= 16) {
                    Text(
                        text = feedback.createdAt.substring(5, 16).replace("T", " "),
                        style = MaterialTheme.typography.labelSmall,
                        color = onContainer.copy(alpha = 0.72f)
                    )
                }
            }

            if (feedback != null) {
                if (feedback.title.isNotBlank()) {
                    Text(
                        text = feedback.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium
                    )
                }
                Text(
                    text = feedback.message,
                    style = MaterialTheme.typography.bodyMedium
                )
                if (historyCount > 1) {
                    Text(
                        text = if (expanded) "收起历史点评" else "点击查看最近 $historyCount 条督促记录",
                        style = MaterialTheme.typography.labelSmall,
                        color = onContainer.copy(alpha = 0.7f)
                    )
                }
                if (expanded && recentHistory.size > 1) {
                    Column(
                        modifier = Modifier.padding(top = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        recentHistory.drop(1).take(5).forEach { old ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.35f),
                                contentColor = onContainer
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = "${old.createdAt.take(16).replace("T", " ")} · ${old.title.ifBlank { old.mood }}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(text = old.message, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            } else {
                Text(
                    text = if (isServerConfigured) {
                        "对着声记说出你想做、不想做或刚做完的事——逾期、临近截止或一直拖延，哈尔娜会在 QQ、飞书和电话里直接督促你。"
                    } else {
                        "点此配置同步后端后，即可自动开启语音待办提取与哈尔娜督促。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = onContainer.copy(alpha = 0.85f)
                )
            }
        }
    }
}

@Composable
private fun MinimalTaskCard(
    task: CoachTask,
    onToggle: () -> Unit,
    onDelete: () -> Unit
) {
    val isDone = task.status == "done"
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            IconButton(onClick = onToggle) {
                Icon(
                    imageVector = if (isDone) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                    contentDescription = if (isDone) "标为未完成" else "标为已完成",
                    tint = if (isDone) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None
                    ),
                    color = if (isDone) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!isDone) {
                        if (task.overdue) {
                            TinyTag("已逾期", isAlert = true)
                        }
                        when (task.willingness) {
                            "want" -> TinyTag("想做", isPositive = true)
                            "reluctant" -> TinyTag("不太想做")
                            "avoiding" -> TinyTag("在拖延", isAlert = true)
                        }
                        if (task.postponeCount > 0) {
                            TinyTag("延期${task.postponeCount}次", isAlert = task.postponeCount >= 2)
                        }
                        task.dueAt?.takeIf { it.length >= 16 }?.let { due ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Icon(
                                    Icons.Rounded.Schedule,
                                    contentDescription = null,
                                    modifier = Modifier.size(12.dp),
                                    tint = MaterialTheme.colorScheme.outline
                                )
                                Text(
                                    text = due.substring(5, 16).replace("T", " "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline
                                )
                            }
                        }
                    } else {
                        val doneTime = (task.completedAt ?: task.createdAt).take(16).replace("T", " ")
                        if (doneTime.isNotBlank()) {
                            Text(
                                text = "完成于 $doneTime",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.outline
                            )
                        }
                    }
                }

                val subNote = if (isDone) task.completionNote else task.reason
                if (!subNote.isNullOrBlank()) {
                    Text(
                        text = subNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Rounded.DeleteOutline,
                    contentDescription = "删除",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.outline
                )
            }
        }
    }
}

@Composable
private fun TinyTag(
    label: String,
    isAlert: Boolean = false,
    isPositive: Boolean = false
) {
    val bg = when {
        isAlert -> MaterialTheme.colorScheme.errorContainer
        isPositive -> MaterialTheme.colorScheme.tertiaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val fg = when {
        isAlert -> MaterialTheme.colorScheme.onErrorContainer
        isPositive -> MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(color = bg, contentColor = fg, shape = RoundedCornerShape(6.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

/**
 * Cute AI companion icon (rounded mini robot + glowing antenna + expressive eyes + AI sparkle star)
 * replacing the generic head-with-gear icon. Adapts expression to Haruna's current mood.
 */
@Composable
private fun CuteAiBotIcon(
    mood: String,
    tint: Color,
    modifier: Modifier = Modifier
) {
    val blushColor = Color(0xFFFF8FAB)
    val sparkleColor = Color(0xFFFDE047)
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val strokeW = (w * 0.068f).coerceAtLeast(1.6f)

        // Top antenna stem + glowing ball
        val antX = w * 0.46f
        val antTopY = h * 0.13f
        val headTop = h * 0.27f
        drawLine(
            color = tint,
            start = Offset(antX, headTop),
            end = Offset(antX, antTopY + h * 0.04f),
            strokeWidth = strokeW,
            cap = StrokeCap.Round
        )
        drawCircle(
            color = if (mood == "annoyed" || mood == "pouty") blushColor else tint,
            radius = w * 0.068f,
            center = Offset(antX, antTopY)
        )

        // Side cute ear nubs
        val headLeft = w * 0.14f
        val headRight = w * 0.78f
        val headBottom = h * 0.88f
        val earMidY = (headTop + headBottom) * 0.52f
        drawRoundRect(
            color = tint.copy(alpha = 0.85f),
            topLeft = Offset(headLeft - w * 0.075f, earMidY - h * 0.09f),
            size = Size(w * 0.075f, h * 0.18f),
            cornerRadius = CornerRadius(w * 0.04f, w * 0.04f)
        )
        drawRoundRect(
            color = tint.copy(alpha = 0.85f),
            topLeft = Offset(headRight, earMidY - h * 0.09f),
            size = Size(w * 0.075f, h * 0.18f),
            cornerRadius = CornerRadius(w * 0.04f, w * 0.04f)
        )

        // Rounded bot head shell (soft translucent fill + crisp outline)
        val headW = headRight - headLeft
        val headH = headBottom - headTop
        val headRadius = CornerRadius(w * 0.22f, w * 0.22f)
        drawRoundRect(
            color = tint.copy(alpha = 0.16f),
            topLeft = Offset(headLeft, headTop),
            size = Size(headW, headH),
            cornerRadius = headRadius
        )
        drawRoundRect(
            color = tint,
            topLeft = Offset(headLeft, headTop),
            size = Size(headW, headH),
            cornerRadius = headRadius,
            style = Stroke(width = strokeW)
        )

        // Expressive cute eyes
        val leftEyeX = headLeft + headW * 0.32f
        val rightEyeX = headLeft + headW * 0.68f
        val eyeY = headTop + headH * 0.45f
        when (mood) {
            "proud" -> {
                // Happy ^ ^ crescent eyes
                val ew = headW * 0.12f
                val eh = headH * 0.11f
                for (cx in listOf(leftEyeX, rightEyeX)) {
                    val p = Path().apply {
                        moveTo(cx - ew, eyeY + eh * 0.35f)
                        quadraticTo(cx, eyeY - eh, cx + ew, eyeY + eh * 0.35f)
                    }
                    drawPath(p, color = tint, style = Stroke(width = strokeW, cap = StrokeCap.Round))
                }
            }
            "annoyed", "pouty" -> {
                // Cute focused/pouty eyes
                drawCircle(color = tint, radius = w * 0.055f, center = Offset(leftEyeX, eyeY + h * 0.02f))
                drawCircle(color = tint, radius = w * 0.055f, center = Offset(rightEyeX, eyeY + h * 0.02f))
                drawLine(
                    color = tint,
                    start = Offset(leftEyeX - w * 0.06f, eyeY - h * 0.07f),
                    end = Offset(leftEyeX + w * 0.06f, eyeY - h * 0.03f),
                    strokeWidth = strokeW * 0.85f,
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = tint,
                    start = Offset(rightEyeX + w * 0.06f, eyeY - h * 0.07f),
                    end = Offset(rightEyeX - w * 0.06f, eyeY - h * 0.03f),
                    strokeWidth = strokeW * 0.85f,
                    cap = StrokeCap.Round
                )
            }
            else -> {
                // Bright cute oval eyes with tiny catchlight
                val ew = w * 0.095f
                val eh = h * 0.135f
                for (cx in listOf(leftEyeX, rightEyeX)) {
                    drawRoundRect(
                        color = tint,
                        topLeft = Offset(cx - ew / 2f, eyeY - eh / 2f),
                        size = Size(ew, eh),
                        cornerRadius = CornerRadius(ew / 2f, ew / 2f)
                    )
                }
            }
        }

        // Cute rosy cheek blushes
        val blushY = headTop + headH * 0.64f
        drawCircle(color = blushColor.copy(alpha = 0.65f), radius = w * 0.048f, center = Offset(headLeft + headW * 0.19f, blushY))
        drawCircle(color = blushColor.copy(alpha = 0.65f), radius = w * 0.048f, center = Offset(headLeft + headW * 0.81f, blushY))

        // Cute mouth
        val mouthCx = headLeft + headW * 0.5f
        val mouthY = headTop + headH * 0.68f
        if (mood == "annoyed" || mood == "pouty") {
            drawLine(
                color = tint,
                start = Offset(mouthCx - w * 0.055f, mouthY),
                end = Offset(mouthCx + w * 0.055f, mouthY),
                strokeWidth = strokeW * 0.85f,
                cap = StrokeCap.Round
            )
        } else {
            val smile = Path().apply {
                moveTo(mouthCx - w * 0.075f, mouthY - h * 0.01f)
                quadraticTo(mouthCx, mouthY + h * 0.075f, mouthCx + w * 0.075f, mouthY - h * 0.01f)
            }
            drawPath(smile, color = tint, style = Stroke(width = strokeW * 0.85f, cap = StrokeCap.Round))
        }

        // Floating 4-point AI sparkle star at top-right
        val sx = w * 0.86f
        val sy = h * 0.18f
        val sr = w * 0.125f
        val ir = sr * 0.30f
        val star = Path().apply {
            moveTo(sx, sy - sr)
            lineTo(sx + ir, sy - ir)
            lineTo(sx + sr, sy)
            lineTo(sx + ir, sy + ir)
            lineTo(sx, sy + sr)
            lineTo(sx - ir, sy + ir)
            lineTo(sx - sr, sy)
            lineTo(sx - ir, sy - ir)
            close()
        }
        drawPath(star, color = sparkleColor.copy(alpha = 0.92f))
    }
}
