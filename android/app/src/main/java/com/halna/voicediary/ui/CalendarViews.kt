package com.halna.voicediary.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale

private val WEEKDAY_SHORT = listOf("一", "二", "三", "四", "五", "六", "日")
private val SHORT_MD_FMT = DateTimeFormatter.ofPattern("M月d日", Locale.SIMPLIFIED_CHINESE)

fun startOfWeekMonday(date: LocalDate): LocalDate =
    date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

@Composable
fun CollapsibleDayHeader(
    group: DayGroup,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val containerColor = if (expanded) {
        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle),
        shape = RoundedCornerShape(16.dp),
        color = containerColor
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = group.label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val summaryLine = buildString {
                    append("${group.entries.size} 段 · ")
                    append(formatDurationHuman(group.totalDurationMs))
                    if (!group.topMood.isNullOrBlank()) {
                        append(" · ${group.topMood}")
                    }
                }
                Text(
                    text = summaryLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (!expanded) {
                    Surface(
                        shape = RoundedCornerShape(100),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest
                    ) {
                        Text(
                            text = "${group.entries.size}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "折叠" else "展开",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
fun WeekOverviewCard(
    weekStart: LocalDate,
    today: LocalDate,
    dayMap: Map<LocalDate, DayGroup>,
    selectedDate: LocalDate?,
    onPrevWeek: () -> Unit,
    onNextWeek: () -> Unit,
    onJumpThisWeek: () -> Unit,
    onSelectDate: (LocalDate?) -> Unit,
    modifier: Modifier = Modifier
) {
    val weekDates = (0L..6L).map { weekStart.plusDays(it) }
    val weekEnd = weekStart.plusDays(6)
    val thisWeekStart = startOfWeekMonday(today)
    val isCurrentWeek = weekStart == thisWeekStart

    val weekGroups = weekDates.mapNotNull { dayMap[it] }
    val totalSegments = weekGroups.sumOf { it.entries.size }
    val totalMs = weekGroups.sumOf { it.totalDurationMs }
    val activeDays = weekGroups.size
    val maxDayMs = weekGroups.maxOfOrNull { it.totalDurationMs }?.coerceAtLeast(1L) ?: 1L

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Navigation header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(onClick = onPrevWeek, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.ChevronLeft, contentDescription = "上一周")
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.weight(1f)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "${weekStart.format(SHORT_MD_FMT)} – ${weekEnd.format(SHORT_MD_FMT)}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (isCurrentWeek) {
                            Surface(
                                shape = RoundedCornerShape(100),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                            ) {
                                Text(
                                    text = "本周",
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = "共 $totalSegments 段 · ${formatDurationHuman(totalMs)} · 活跃 $activeDays/7 天",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onNextWeek, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.ChevronRight, contentDescription = "下一周")
                }
            }

            // 7-day bar strip
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                weekDates.forEachIndexed { idx, date ->
                    val group = dayMap[date]
                    val count = group?.entries?.size ?: 0
                    val durMs = group?.totalDurationMs ?: 0L
                    val isSelected = selectedDate == date
                    val isToday = date == today
                    val ratio = if (durMs > 0L) {
                        (durMs.toFloat() / maxDayMs.toFloat()).coerceIn(0.18f, 1f)
                    } else 0f

                    val bgColor = when {
                        isSelected -> MaterialTheme.colorScheme.primary
                        count > 0 -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                        else -> MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.4f)
                    }
                    val fgColor = if (isSelected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                    val subFg = if (isSelected) {
                        MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.85f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }

                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .clickable {
                                onSelectDate(if (isSelected) null else date)
                            },
                        shape = RoundedCornerShape(14.dp),
                        color = bgColor,
                        border = if (isToday && !isSelected) {
                            BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                        } else null
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp, horizontal = 2.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = WEEKDAY_SHORT[idx],
                                style = MaterialTheme.typography.labelSmall,
                                color = subFg
                            )
                            // Vertical mini activity bar
                            Box(
                                modifier = Modifier
                                    .height(26.dp)
                                    .fillMaxWidth(),
                                contentAlignment = Alignment.BottomCenter
                            ) {
                                if (ratio > 0f) {
                                    Box(
                                        modifier = Modifier
                                            .size(width = 8.dp, height = (26f * ratio).dp.coerceAtLeast(5.dp))
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(
                                                if (isSelected) MaterialTheme.colorScheme.onPrimary
                                                else MaterialTheme.colorScheme.primary
                                            )
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .size(width = 6.dp, height = 3.dp)
                                            .clip(RoundedCornerShape(2.dp))
                                            .background(subFg.copy(alpha = 0.25f))
                                    )
                                }
                            }
                            Text(
                                text = date.dayOfMonth.toString(),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (isToday || isSelected) FontWeight.Bold else FontWeight.Medium,
                                color = fgColor
                            )
                            Text(
                                text = if (count > 0) "${count}段" else "–",
                                style = MaterialTheme.typography.labelSmall,
                                color = subFg,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            if (!isCurrentWeek || selectedDate != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (selectedDate != null) {
                            "已选：${formatLocalDateLabel(selectedDate)}"
                        } else {
                            "点击上方任意一天可单独筛选"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (selectedDate != null) {
                            TextButton(onClick = { onSelectDate(null) }) {
                                Text("看整周", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        if (!isCurrentWeek) {
                            TextButton(onClick = onJumpThisWeek) {
                                Text("回本周", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MonthCalendarCard(
    yearMonth: YearMonth,
    today: LocalDate,
    dayMap: Map<LocalDate, DayGroup>,
    selectedDate: LocalDate?,
    onPrevMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onJumpThisMonth: () -> Unit,
    onSelectDate: (LocalDate?) -> Unit,
    modifier: Modifier = Modifier
) {
    val thisMonth = YearMonth.from(today)
    val isCurrentMonth = yearMonth == thisMonth
    val firstDay = yearMonth.atDay(1)
    val daysInMonth = yearMonth.lengthOfMonth()
    val leadingBlanks = firstDay.dayOfWeek.value - 1 // Monday = 1 -> 0 blanks
    val totalCells = ((leadingBlanks + daysInMonth + 6) / 7) * 7

    val monthGroups = (1..daysInMonth).mapNotNull { dayMap[yearMonth.atDay(it)] }
    val totalSegments = monthGroups.sumOf { it.entries.size }
    val totalMs = monthGroups.sumOf { it.totalDurationMs }
    val activeDays = monthGroups.size

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Month navigation header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(onClick = onPrevMonth, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.ChevronLeft, contentDescription = "上个月")
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.weight(1f)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "${yearMonth.year}年${yearMonth.monthValue}月",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (isCurrentMonth) {
                            Surface(
                                shape = RoundedCornerShape(100),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                            ) {
                                Text(
                                    text = "本月",
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = "共 $totalSegments 段 · ${formatDurationHuman(totalMs)} · 活跃 $activeDays 天",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onNextMonth, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.ChevronRight, contentDescription = "下个月")
                }
            }

            // Weekday header row
            Row(modifier = Modifier.fillMaxWidth()) {
                WEEKDAY_SHORT.forEach { dayName ->
                    Text(
                        text = dayName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Calendar grid rows
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val rows = totalCells / 7
                for (r in 0 until rows) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        for (c in 0 until 7) {
                            val cellIdx = r * 7 + c
                            val dayNum = cellIdx - leadingBlanks + 1
                            if (dayNum !in 1..daysInMonth) {
                                Spacer(modifier = Modifier.weight(1f).height(44.dp))
                            } else {
                                val date = yearMonth.atDay(dayNum)
                                val group = dayMap[date]
                                val count = group?.entries?.size ?: 0
                                val durMs = group?.totalDurationMs ?: 0L
                                val isSelected = selectedDate == date
                                val isToday = date == today

                                val (bg, fg, badgeColor) = when {
                                    isSelected -> Triple(
                                        MaterialTheme.colorScheme.primary,
                                        MaterialTheme.colorScheme.onPrimary,
                                        MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.9f)
                                    )
                                    durMs >= 30 * 60_000L -> Triple(
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.78f),
                                        MaterialTheme.colorScheme.onPrimary,
                                        MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.88f)
                                    )
                                    durMs >= 10 * 60_000L -> Triple(
                                        MaterialTheme.colorScheme.primaryContainer,
                                        MaterialTheme.colorScheme.onPrimaryContainer,
                                        MaterialTheme.colorScheme.primary
                                    )
                                    count > 0 -> Triple(
                                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                                        MaterialTheme.colorScheme.onSecondaryContainer,
                                        MaterialTheme.colorScheme.primary
                                    )
                                    else -> Triple(
                                        Color.Transparent,
                                        MaterialTheme.colorScheme.onSurface.copy(alpha = if (date.isAfter(today)) 0.38f else 0.85f),
                                        Color.Transparent
                                    )
                                }

                                Surface(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(44.dp)
                                        .clickable {
                                            onSelectDate(if (isSelected) null else date)
                                        },
                                    shape = RoundedCornerShape(12.dp),
                                    color = bg,
                                    border = if (isToday && !isSelected) {
                                        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                                    } else null
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center
                                    ) {
                                        Text(
                                            text = dayNum.toString(),
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = if (isToday || isSelected || count > 0) FontWeight.SemiBold else FontWeight.Normal,
                                            color = fg
                                        )
                                        if (count > 0) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(4.dp)
                                                        .clip(CircleShape)
                                                        .background(badgeColor)
                                                )
                                                Text(
                                                    text = count.toString(),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = badgeColor
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (!isCurrentMonth || selectedDate != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (selectedDate != null) {
                            "已选：${formatLocalDateLabel(selectedDate)}"
                        } else {
                            "点击日期查看当天录音，再点一次看整月"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (selectedDate != null) {
                            TextButton(onClick = { onSelectDate(null) }) {
                                Text("看整月", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        if (!isCurrentMonth) {
                            TextButton(onClick = onJumpThisMonth) {
                                Text("回本月", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun EmptyPeriodCard(
    title: String,
    subtitle: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 26.dp, horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.CalendarMonth,
                contentDescription = null,
                modifier = Modifier.size(30.dp),
                tint = MaterialTheme.colorScheme.outline
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) {
                    Text(actionLabel)
                }
            }
        }
    }
}
