package com.halna.voicediary.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.halna.voicediary.data.CoachOverview
import com.halna.voicediary.data.ErrorTranslator
import com.halna.voicediary.data.HealthStatus
import com.halna.voicediary.data.LifeOverview
import com.halna.voicediary.data.RecordingEntry
import com.halna.voicediary.recording.PlaybackUiState
import com.halna.voicediary.recording.RecordingStateHolder
import java.time.LocalDate
import java.time.YearMonth

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    recordings: List<RecordingEntry>,
    coachOverview: CoachOverview,
    lifeOverview: LifeOverview = LifeOverview(),
    playbackState: PlaybackUiState,
    uploadProgress: Map<String, Float> = emptyMap(),
    health: HealthStatus?,
    isSyncing: Boolean,
    hasMicPermission: Boolean,
    hasLocationPermission: Boolean = false,
    hasBackgroundLocation: Boolean = false,
    hasActivityPermission: Boolean = false,
    healthConnectAvailable: Boolean = false,
    hasHealthConnectPermission: Boolean = false,
    hasAppUpdate: Boolean = false,
    isServerConfigured: Boolean,
    initialViewMode: Int = 0,
    onViewModeChanged: (Int) -> Unit = {},
    onToggleRecording: (Boolean) -> Unit,
    onSplitNow: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onRequestLocationPermission: () -> Unit = {},
    onRequestBackgroundLocation: () -> Unit = {},
    onRequestActivityPermission: () -> Unit = {},
    onRequestHealthConnect: () -> Unit = {},
    onOpenHealthConnectSettings: () -> Unit = {},
    onRefresh: () -> Unit,
    onRefreshCoach: () -> Unit = {},
    onRefreshLife: (Boolean) -> Unit = {},
    onSavePlace: (String, String) -> Unit = { _, _ -> },
    onDeletePlace: (String) -> Unit = {},
    onOpenSettings: () -> Unit,
    onOpenUpdater: () -> Unit = {},
    onOpenDebugLog: () -> Unit = {},
    onSelectRecording: (RecordingEntry) -> Unit,
    onRetryRecording: (RecordingEntry) -> Unit = {},
    onRetryRecordingsAll: (List<RecordingEntry>) -> Unit = { list -> list.forEach(onRetryRecording) },
    onTogglePlay: (RecordingEntry) -> Unit,
    onTogglePauseResume: () -> Unit = {},
    onStopPlayback: () -> Unit = {},
    onClearPlaybackError: () -> Unit = {},
    onToggleCoachTask: (String) -> Unit,
    onDeleteCoachTask: (String) -> Unit
) {
    var activeTab by remember { mutableIntStateOf(0) } // 0 = 录音, 1 = 待办, 2 = 状态
    var viewMode by remember { mutableIntStateOf(initialViewMode.coerceIn(0, 2)) } // 0 = 按天, 1 = 周视图, 2 = 月视图

    val today = remember(recordings.size) { LocalDate.now(SHANGHAI) }
    val dayGroups = remember(recordings) { groupRecordingsByDay(recordings) }
    val dayMap = remember(dayGroups) {
        dayGroups.mapNotNull { g -> g.date?.let { it to g } }.toMap()
    }

    // Track user overrides for day collapse/expand state (key = dayGroup.key)
    val expandedOverrides = remember { mutableStateMapOf<String, Boolean>() }
    val pendingEntries = remember(recordings) {
        recordings.filter { it.status == RecordingEntry.STATUS_LOCAL_PENDING }
    }
    val uploadingEntries = remember(recordings, uploadProgress) {
        recordings.filter { it.status == RecordingEntry.STATUS_UPLOADING || uploadProgress.containsKey(it.clientId) }
    }
    val transcribingEntries = remember(recordings) {
        recordings.filter {
            it.status == RecordingEntry.STATUS_QUEUED ||
                it.status == RecordingEntry.STATUS_TRANSCRIBING ||
                it.status == RecordingEntry.STATUS_PENDING_KEY ||
                (it.status == RecordingEntry.STATUS_COMPLETED && !it.diarySynced)
        }
    }
    val failedEntries = remember(recordings) {
        recordings.filter { it.status == RecordingEntry.STATUS_FAILED }
    }
    var showStatusTable by remember { mutableStateOf(false) }
    var selectedStatusTab by remember { mutableIntStateOf(3) } // 0=待上传, 1=上传中, 2=转写中, 3=失败

    // Week view state
    var activeWeekStart by remember { mutableStateOf(startOfWeekMonday(today)) }
    var weekSelectedDate by remember { mutableStateOf<LocalDate?>(null) }

    // Month view state
    var activeYearMonth by remember { mutableStateOf(YearMonth.from(today)) }
    var monthSelectedDate by remember { mutableStateOf<LocalDate?>(null) }

    fun isDayExpanded(groupKey: String, defaultExpanded: Boolean): Boolean {
        return expandedOverrides[groupKey] ?: defaultExpanded
    }

    fun toggleDayExpanded(groupKey: String, defaultExpanded: Boolean) {
        expandedOverrides[groupKey] = !isDayExpanded(groupKey, defaultExpanded)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "声记",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            shape = RoundedCornerShape(100)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.VerifiedUser,
                                    contentDescription = null,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(text = "AES-256", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onRefresh, enabled = !isSyncing) {
                        if (isSyncing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(Icons.Rounded.Refresh, contentDescription = "同步")
                        }
                    }
                    IconButton(onClick = onOpenUpdater) {
                        BadgedBox(
                            badge = {
                                if (hasAppUpdate) {
                                    Badge(containerColor = MaterialTheme.colorScheme.error)
                                }
                            }
                        ) {
                            Icon(Icons.Rounded.SystemUpdate, contentDescription = "检查升级")
                        }
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Rounded.Settings, contentDescription = "设置")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        bottomBar = {
            Column(modifier = Modifier.fillMaxWidth()) {
                // Playback error banner with human-friendly Chinese guidance (raw codes stay in Debug Log)
                val playErr = playbackState.error
                if (!playErr.isNullOrBlank()) {
                    val friendlyErr = ErrorTranslator.toFriendlyMessage(playErr)
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.ErrorOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                                Text(
                                    text = friendlyErr,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            TextButton(onClick = onOpenDebugLog) {
                                Text("日志", maxLines = 1, softWrap = false)
                            }
                            IconButton(onClick = onClearPlaybackError, modifier = Modifier.size(32.dp)) {
                                Icon(Icons.Rounded.Close, contentDescription = "关闭", modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }

                // Persistent floating audio mini-player with dedicated Pause / Resume & Stop controls
                val playingId = playbackState.playingClientId
                if (playingId != null) {
                    val playingEntry = recordings.firstOrNull { it.clientId == playingId }
                    val dur = playbackState.durationMs.coerceAtLeast(1)
                    val pos = playbackState.positionMs.coerceIn(0, dur)
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        tonalElevation = 4.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            LinearProgressIndicator(
                                progress = { pos.toFloat() / dur.toFloat() },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(2.5.dp)
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (playingEntry != null) onSelectRecording(playingEntry)
                                    }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                FilledTonalIconButton(
                                    onClick = onTogglePauseResume,
                                    enabled = !playbackState.isLoading,
                                    modifier = Modifier.size(38.dp)
                                ) {
                                    when {
                                        playbackState.isLoading -> CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp
                                        )
                                        playbackState.isPlaying -> Icon(
                                            imageVector = Icons.Rounded.Pause,
                                            contentDescription = "暂停播放"
                                        )
                                        else -> Icon(
                                            imageVector = Icons.Rounded.PlayArrow,
                                            contentDescription = "继续播放"
                                        )
                                    }
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = playbackState.playingTitle.ifBlank { playingEntry?.displayTitle ?: "正在播放录音" },
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${if (playbackState.isPlaying) "播放中" else "已暂停"} · ${formatDurationMs(pos.toLong())} / ${formatDurationMs(dur.toLong())}",
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                                    )
                                }
                                IconButton(onClick = onStopPlayback) {
                                    Icon(Icons.Rounded.Close, contentDescription = "停止播放")
                                }
                            }
                        }
                    }
                }

                NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                NavigationBarItem(
                    selected = activeTab == 0,
                    onClick = { activeTab = 0 },
                    icon = { Icon(Icons.Rounded.Mic, contentDescription = "录音") },
                    label = { Text("录音") }
                )
                NavigationBarItem(
                    selected = activeTab == 1,
                    onClick = {
                        activeTab = 1
                        onRefreshCoach()
                    },
                    icon = {
                        BadgedBox(
                            badge = {
                                val badgeNum = coachOverview.stats.todoCount
                                if (badgeNum > 0) {
                                    Badge(
                                        containerColor = if (coachOverview.stats.overdueCount > 0) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        }
                                    ) {
                                        Text(badgeNum.coerceAtMost(99).toString())
                                    }
                                }
                            }
                        ) {
                            Icon(Icons.Rounded.CheckCircle, contentDescription = "待办")
                        }
                    },
                    label = { Text("待办") }
                )
                NavigationBarItem(
                    selected = activeTab == 2,
                    onClick = {
                        activeTab = 2
                        onRefreshLife(false)
                    },
                    icon = { Icon(Icons.Rounded.Explore, contentDescription = "状态") },
                    label = { Text("状态") }
                )
                }
            }
        }
    ) { innerPadding ->
        if (activeTab == 1) {
            CoachTabContent(
                overview = coachOverview,
                isServerConfigured = isServerConfigured,
                onToggleTask = onToggleCoachTask,
                onDeleteTask = onDeleteCoachTask,
                onOpenSettings = onOpenSettings,
                modifier = Modifier.padding(innerPadding)
            )
            return@Scaffold
        }
        if (activeTab == 2) {
            LifeStatusTabContent(
                overview = lifeOverview,
                hasLocationPermission = hasLocationPermission,
                hasBackgroundLocation = hasBackgroundLocation,
                hasActivityPermission = hasActivityPermission,
                healthConnectAvailable = healthConnectAvailable,
                hasHealthConnectPermission = hasHealthConnectPermission,
                onRequestLocation = onRequestLocationPermission,
                onRequestBackgroundLocation = onRequestBackgroundLocation,
                onRequestActivity = onRequestActivityPermission,
                onRequestHealthConnect = onRequestHealthConnect,
                onOpenHealthConnectSettings = onOpenHealthConnectSettings,
                onRefreshLife = { onRefreshLife(true) },
                onSavePlace = onSavePlace,
                onDeletePlace = onDeletePlace,
                modifier = Modifier.padding(innerPadding)
            )
            return@Scaffold
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "hero_recorder") {
                LiveRecorderHeroCard(
                    hasMicPermission = hasMicPermission,
                    health = health,
                    isServerConfigured = isServerConfigured,
                    onToggleRecording = onToggleRecording,
                    onSplitNow = onSplitNow,
                    onRequestMicPermission = onRequestMicPermission,
                    onOpenSettings = onOpenSettings
                )
            }

            item(key = "view_mode_switcher") {
                val modes = listOf(0 to "按天", 1 to "周视图", 2 to "月视图")
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        modes.forEachIndexed { idx, (modeVal, label) ->
                            SegmentedButton(
                                selected = viewMode == modeVal,
                                onClick = {
                                    viewMode = modeVal
                                    onViewModeChanged(modeVal)
                                },
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = modes.size)
                            ) {
                                Text(label, maxLines = 1, softWrap = false)
                            }
                        }
                    }

                    if (viewMode == 0 && recordings.isNotEmpty()) {
                        val allExpanded = dayGroups.indices.all { idx ->
                            isDayExpanded(dayGroups[idx].key, defaultExpanded = idx == 0)
                        }
                        val activeIssueCount = pendingEntries.size + uploadingEntries.size + transcribingEntries.size + failedEntries.size
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "共 ${dayGroups.size} 天 · ${recordings.size} 段录音",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 4.dp)
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                TextButton(
                                    onClick = {
                                        if (!showStatusTable) {
                                            selectedStatusTab = when {
                                                uploadingEntries.isNotEmpty() -> 1
                                                failedEntries.isNotEmpty() -> 3
                                                transcribingEntries.isNotEmpty() -> 2
                                                pendingEntries.isNotEmpty() -> 0
                                                else -> selectedStatusTab
                                            }
                                        }
                                        showStatusTable = !showStatusTable
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = when {
                                            showStatusTable -> "返回时间轴"
                                            activeIssueCount > 0 -> "状态表 ($activeIssueCount)"
                                            else -> "状态表"
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (!showStatusTable && failedEntries.isNotEmpty()) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        }
                                    )
                                }
                                if (!showStatusTable && dayGroups.size >= 2) {
                                    TextButton(
                                        onClick = {
                                            val target = !allExpanded
                                            dayGroups.forEach { expandedOverrides[it.key] = target }
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = if (allExpanded) "全部折叠" else "全部展开",
                                            style = MaterialTheme.typography.labelMedium
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (viewMode == 0 && showStatusTable) {
                item(key = "four_status_table") {
                    FourStatusTableCard(
                        selectedTab = selectedStatusTab,
                        onSelectTab = { selectedStatusTab = it },
                        pendingEntries = pendingEntries,
                        uploadingEntries = uploadingEntries,
                        transcribingEntries = transcribingEntries,
                        failedEntries = failedEntries,
                        uploadProgress = uploadProgress,
                        onSelectEntry = onSelectRecording,
                        onRetryEntry = onRetryRecording,
                        onRetryAll = onRetryRecordingsAll
                    )
                }
            } else when (viewMode) {
                0 -> {
                    // 按天折叠视图
                    if (dayGroups.isEmpty()) {
                        item(key = "empty_state") {
                            EmptyHistoryCard(isSyncing = isSyncing && isServerConfigured)
                        }
                    } else {
                        dayGroups.forEachIndexed { idx, group ->
                            val expanded = isDayExpanded(group.key, defaultExpanded = idx == 0)
                            item(key = "day_header_${group.key}") {
                                CollapsibleDayHeader(
                                    group = group,
                                    expanded = expanded,
                                    onToggle = { toggleDayExpanded(group.key, defaultExpanded = idx == 0) }
                                )
                            }
                            if (expanded) {
                                items(items = group.entries, key = { it.clientId }) { entry ->
                                    RecordingHistoryCard(
                                        entry = entry,
                                        playbackState = playbackState,
                                        uploadProgress = uploadProgress[entry.clientId],
                                        onClick = { onSelectRecording(entry) },
                                        onTogglePlay = { onTogglePlay(entry) }
                                    )
                                }
                            }
                        }
                    }
                }

                1 -> {
                    // 周视图
                    item(key = "week_overview_card") {
                        WeekOverviewCard(
                            weekStart = activeWeekStart,
                            today = today,
                            dayMap = dayMap,
                            selectedDate = weekSelectedDate,
                            onPrevWeek = {
                                activeWeekStart = activeWeekStart.minusWeeks(1)
                                weekSelectedDate = null
                            },
                            onNextWeek = {
                                activeWeekStart = activeWeekStart.plusWeeks(1)
                                weekSelectedDate = null
                            },
                            onJumpThisWeek = {
                                activeWeekStart = startOfWeekMonday(today)
                                weekSelectedDate = null
                            },
                            onSelectDate = { d -> weekSelectedDate = d }
                        )
                    }

                    val weekEnd = activeWeekStart.plusDays(6)
                    val visibleGroups = if (weekSelectedDate != null) {
                        listOfNotNull(dayMap[weekSelectedDate])
                    } else {
                        dayGroups.filter { g ->
                            val d = g.date
                            d != null && !d.isBefore(activeWeekStart) && !d.isAfter(weekEnd)
                        }
                    }

                    if (visibleGroups.isEmpty()) {
                        item(key = "week_empty") {
                            EmptyPeriodCard(
                                title = if (weekSelectedDate != null) "当天暂无录音" else "本周暂无录音",
                                subtitle = if (weekSelectedDate != null) {
                                    "点击上方其他日期或「看整周」查看本周记录。"
                                } else {
                                    "可点击左右箭头切换其他周，或开启录音开始记录。"
                                },
                                actionLabel = if (weekSelectedDate != null) "查看本周全部" else null,
                                onAction = if (weekSelectedDate != null) ({ weekSelectedDate = null }) else null
                            )
                        }
                    } else {
                        visibleGroups.forEachIndexed { idx, group ->
                            val scopeKey = "week_${group.key}"
                            val defaultExp = weekSelectedDate != null || idx == 0
                            val expanded = isDayExpanded(scopeKey, defaultExpanded = defaultExp)
                            item(key = "week_header_${group.key}") {
                                CollapsibleDayHeader(
                                    group = group,
                                    expanded = expanded,
                                    onToggle = { toggleDayExpanded(scopeKey, defaultExpanded = defaultExp) }
                                )
                            }
                            if (expanded) {
                                items(items = group.entries, key = { "w_${it.clientId}" }) { entry ->
                                    RecordingHistoryCard(
                                        entry = entry,
                                        playbackState = playbackState,
                                        uploadProgress = uploadProgress[entry.clientId],
                                        onClick = { onSelectRecording(entry) },
                                        onTogglePlay = { onTogglePlay(entry) }
                                    )
                                }
                            }
                        }
                    }
                }

                else -> {
                    // 月视图
                    item(key = "month_calendar_card") {
                        MonthCalendarCard(
                            yearMonth = activeYearMonth,
                            today = today,
                            dayMap = dayMap,
                            selectedDate = monthSelectedDate,
                            onPrevMonth = {
                                activeYearMonth = activeYearMonth.minusMonths(1)
                                monthSelectedDate = null
                            },
                            onNextMonth = {
                                activeYearMonth = activeYearMonth.plusMonths(1)
                                monthSelectedDate = null
                            },
                            onJumpThisMonth = {
                                activeYearMonth = YearMonth.from(today)
                                monthSelectedDate = null
                            },
                            onSelectDate = { d -> monthSelectedDate = d }
                        )
                    }

                    val visibleGroups = if (monthSelectedDate != null) {
                        listOfNotNull(dayMap[monthSelectedDate])
                    } else {
                        dayGroups.filter { g ->
                            val d = g.date
                            d != null && YearMonth.from(d) == activeYearMonth
                        }
                    }

                    if (visibleGroups.isEmpty()) {
                        item(key = "month_empty") {
                            EmptyPeriodCard(
                                title = if (monthSelectedDate != null) "当天暂无录音" else "本月暂无录音",
                                subtitle = if (monthSelectedDate != null) {
                                    "点击日历上有标记的日期查看当天内容，或切回查看整月。"
                                } else {
                                    "可点击左右箭头浏览其他月份的语音日记。"
                                },
                                actionLabel = if (monthSelectedDate != null) "查看本月全部" else null,
                                onAction = if (monthSelectedDate != null) ({ monthSelectedDate = null }) else null
                            )
                        }
                    } else {
                        visibleGroups.forEachIndexed { idx, group ->
                            val scopeKey = "month_${group.key}"
                            val defaultExp = monthSelectedDate != null || idx == 0
                            val expanded = isDayExpanded(scopeKey, defaultExpanded = defaultExp)
                            item(key = "month_header_${group.key}") {
                                CollapsibleDayHeader(
                                    group = group,
                                    expanded = expanded,
                                    onToggle = { toggleDayExpanded(scopeKey, defaultExpanded = defaultExp) }
                                )
                            }
                            if (expanded) {
                                items(items = group.entries, key = { "m_${it.clientId}" }) { entry ->
                                    RecordingHistoryCard(
                                        entry = entry,
                                        playbackState = playbackState,
                                        uploadProgress = uploadProgress[entry.clientId],
                                        onClick = { onSelectRecording(entry) },
                                        onTogglePlay = { onTogglePlay(entry) }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun LiveRecorderHeroCard(
    hasMicPermission: Boolean,
    health: HealthStatus?,
    isServerConfigured: Boolean,
    onToggleRecording: (Boolean) -> Unit,
    onSplitNow: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onOpenSettings: () -> Unit
) {
    // Scoped collection: only this hero card observes live 1Hz recording state.
    val liveState by RecordingStateHolder.state.collectAsStateWithLifecycle()
    val containerColor = if (liveState.isRecording) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = if (liveState.isRecording) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Surface(
                        color = if (liveState.isRecording) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        },
                        contentColor = if (liveState.isRecording) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Box(
                            modifier = Modifier.size(44.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (liveState.isRecording) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                                contentDescription = null,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (liveState.isRecording) "正在加密录音" else "录音已暂停",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = liveState.statusHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = contentColor.copy(alpha = 0.8f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (hasMicPermission) {
                    Switch(
                        checked = liveState.isRecording,
                        onCheckedChange = onToggleRecording
                    )
                }
            }

            LiveWaveformBars(
                isRecording = liveState.isRecording,
                barColor = if (liveState.isRecording) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = formatTimer(liveState.segmentElapsedSec),
                        style = MaterialTheme.typography.headlineMedium.copy(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium
                        )
                    )
                    Text(
                        text = "本次已保存 ${liveState.sessionSegmentsSaved} 段",
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor.copy(alpha = 0.78f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (!hasMicPermission) {
                    FilledTonalButton(onClick = onRequestMicPermission) {
                        Text("授权麦克风", maxLines = 1, softWrap = false)
                    }
                } else if (liveState.isRecording) {
                    FilledTonalButton(onClick = onSplitNow) {
                        Icon(
                            imageVector = Icons.Rounded.BookmarkAdd,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("保存此段", maxLines = 1, softWrap = false)
                    }
                }
            }

            // Server connection & encryption status strip
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenSettings),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                contentColor = MaterialTheme.colorScheme.onSurface
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (health?.ok == true && isServerConfigured) {
                            MaterialTheme.colorScheme.tertiary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    val connLabel = when {
                        !isServerConfigured -> "未配对 · 点击配置服务器"
                        health?.ok == true && health.captionerConfigured ->
                            "已连接后端 · 转写就绪"
                        health?.ok == true ->
                            "已连接后端 · 待配置识别 Key"
                        else ->
                            "离线模式 · 本地加密暂存"
                    }
                    Text(
                        text = connLabel,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun RecordingHistoryCard(
    entry: RecordingEntry,
    playbackState: PlaybackUiState,
    uploadProgress: Float? = null,
    onClick: () -> Unit,
    onTogglePlay: () -> Unit
) {
    val hasAudio = entry.fileSizeBytes > 0L || !entry.localEncPath.isNullOrBlank()
    val isThisPlaying = hasAudio && playbackState.playingClientId == entry.clientId && playbackState.isPlaying
    val isThisLoading = hasAudio && playbackState.playingClientId == entry.clientId && playbackState.isLoading

    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest
        )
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = formatTimeRange(entry.startedAt, entry.endedAt),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (hasAudio) {
                            formatDurationMs(entry.durationMs)
                        } else if (entry.segments.size > 1) {
                            "${entry.segments.size} 条文字"
                        } else {
                            "语音输入"
                        },
                        style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.outline
                    )
                    StatusPill(entry)
                }

                if (hasAudio) {
                    FilledTonalIconButton(
                        onClick = onTogglePlay,
                        modifier = Modifier.size(36.dp)
                    ) {
                        when {
                            isThisLoading -> CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                            isThisPlaying -> Icon(
                                Icons.Rounded.Pause,
                                contentDescription = "暂停",
                                modifier = Modifier.size(20.dp)
                            )
                            else -> Icon(
                                Icons.Rounded.PlayArrow,
                                contentDescription = "播放",
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }

            Text(
                text = entry.displayTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            val isCardUploading = entry.status == RecordingEntry.STATUS_UPLOADING || uploadProgress != null
            val isCardTranscribing = entry.status == RecordingEntry.STATUS_QUEUED || entry.status == RecordingEntry.STATUS_TRANSCRIBING
            if (isCardUploading || isCardTranscribing) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (isCardUploading) "上传中…" else "转写中…",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isCardUploading) StageYellow else StageGreen
                        )
                        if (isCardUploading && uploadProgress != null) {
                            Text(
                                text = "${(uploadProgress * 100).toInt().coerceIn(1, 100)}%",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = StageYellow
                            )
                        }
                    }
                    if (isCardUploading && uploadProgress != null) {
                        LinearProgressIndicator(
                            progress = { uploadProgress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                            color = StageYellow
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = if (isCardUploading) StageYellow else StageGreen
                        )
                    }
                }
            }

            if (entry.transcript.isNotBlank()) {
                Text(
                    text = entry.transcript,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (hasAudio) 3 else 5,
                    overflow = TextOverflow.Ellipsis
                )
            } else if (!entry.errorMessage.isNullOrBlank()) {
                Text(
                    text = ErrorTranslator.toFriendlyMessage(entry.errorMessage),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (entry.mood.isNotBlank() || entry.scene.isNotBlank() || entry.speakers.isNotEmpty()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (entry.mood.isNotBlank()) {
                        MetaTag("情绪 · ${entry.mood}")
                    }
                    if (entry.scene.isNotBlank()) {
                        MetaTag(entry.scene)
                    }
                    if (entry.speakers.isNotEmpty()) {
                        MetaTag("${entry.speakers.size} 位说话人")
                    }
                }
            }
        }
    }
}

@Composable
private fun MetaTag(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shape = RoundedCornerShape(8.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun FourStatusTableCard(
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    pendingEntries: List<RecordingEntry>,
    uploadingEntries: List<RecordingEntry>,
    transcribingEntries: List<RecordingEntry>,
    failedEntries: List<RecordingEntry>,
    uploadProgress: Map<String, Float>,
    onSelectEntry: (RecordingEntry) -> Unit,
    onRetryEntry: (RecordingEntry) -> Unit,
    onRetryAll: (List<RecordingEntry>) -> Unit
) {
    val tabs = listOf(
        Triple("待上传", StageGray, pendingEntries),
        Triple("上传中", StageYellow, uploadingEntries),
        Triple("转写中", StageGreen, transcribingEntries),
        Triple("失败", StageRed, failedEntries)
    )
    val currentEntries = tabs.getOrNull(selectedTab)?.third ?: emptyList()

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 4-status tab selector row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                tabs.forEachIndexed { idx, (label, dotColor, list) ->
                    val isSelected = selectedTab == idx
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { onSelectTab(idx) },
                        shape = RoundedCornerShape(14.dp),
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        border = if (isSelected) {
                            BorderStroke(1.dp, dotColor.copy(alpha = 0.7f))
                        } else null
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(dotColor)
                                )
                                Text(
                                    text = list.size.toString(),
                                    style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
                                    color = if (list.isNotEmpty()) dotColor else MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isSelected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            if (selectedTab == 3 && failedEntries.isNotEmpty()) {
                Text(
                    text = "音频已在服务器，无需重复上传；后端每 30 分钟自动排队重转，也可立即入队等待结果。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (currentEntries.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 22.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = when (selectedTab) {
                            0 -> "当前没有待上传的本地录音"
                            1 -> "当前没有正在上传的记录"
                            2 -> "当前没有正在转写的记录"
                            else -> "当前没有转写失败的记录"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    currentEntries.forEachIndexed { idx, item ->
                        val prog = uploadProgress[item.clientId]
                        val isUploadingItem = item.status == RecordingEntry.STATUS_UPLOADING || prog != null
                        val isTranscribingItem = item.status == RecordingEntry.STATUS_QUEUED || item.status == RecordingEntry.STATUS_TRANSCRIBING
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectEntry(item) }
                                .padding(vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    val dateLabel = if (item.startedAt.length >= 10) item.startedAt.substring(5, 10) else formatDateKey(item.startedAt)
                                    val timeRange = formatTimeRange(item.startedAt, item.endedAt)
                                    val dur = formatDurationMs(item.durationMs)
                                    Text(
                                        text = "$dateLabel  $timeRange  ($dur)",
                                        style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val subText = when {
                                        isUploadingItem -> if (prog != null) "正在加密上传 ${(prog * 100).toInt().coerceIn(1, 100)}%…" else "正在加密上传…"
                                        isTranscribingItem -> "已上传到电脑 · 正在排队/转写…"
                                        selectedTab == 0 -> "已硬件加密存本地 · 等待上传"
                                        else -> item.errorMessage
                                            ?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                                            ?.let { ErrorTranslator.toFriendlyMessage(it) }
                                            ?: "等待下一次自动重提"
                                    }
                                    Text(
                                        text = subText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (isUploadingItem) StageYellow else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (selectedTab == 0 || selectedTab == 3) {
                                    TextButton(
                                        onClick = { onRetryEntry(item) },
                                        enabled = !isUploadingItem,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = if (selectedTab == 0) "上传" else "重新转写",
                                            style = MaterialTheme.typography.labelMedium
                                        )
                                    }
                                }
                            }
                            if (isUploadingItem) {
                                if (prog != null) {
                                    LinearProgressIndicator(
                                        progress = { prog.coerceIn(0f, 1f) },
                                        modifier = Modifier.fillMaxWidth(),
                                        color = StageYellow
                                    )
                                } else {
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth(),
                                        color = StageYellow
                                    )
                                }
                            } else if (isTranscribingItem) {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = StageGreen
                                )
                            }
                        }
                        if (idx < currentEntries.lastIndex) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
                        }
                    }

                    if ((selectedTab == 0 || selectedTab == 3) && currentEntries.size >= 1) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            FilledTonalButton(
                                onClick = { onRetryAll(currentEntries) },
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (selectedTab == 0) "全部立即上传 (${currentEntries.size})" else "全部排队重转 (${currentEntries.size})",
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyHistoryCard(isSyncing: Boolean = false) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 36.dp, horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (isSyncing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(34.dp),
                    strokeWidth = 3.dp
                )
                Text(
                    text = "正在同步云端记录…",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = "正在从加密后端拉取你的语音日记，马上就好。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.GraphicEq,
                    contentDescription = null,
                    modifier = Modifier.size(40.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "还没有录音历史",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = "点开应用即自动开始本地加密录音；说完停顿或点「保存此段」后，会自动通过 Captioner 转写并同步到你的 Obsidian 日记。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
