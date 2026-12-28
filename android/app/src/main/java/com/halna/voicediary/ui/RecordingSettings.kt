package com.halna.voicediary.ui

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon as AndroidIcon
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.halna.voicediary.R
import com.halna.voicediary.recording.QuickRecordTileService
import com.halna.voicediary.recording.RecordingForegroundService
import com.halna.voicediary.recording.UsageStatsCollector
import com.halna.voicediary.security.SecurePrefs

@Composable
internal fun RecordingSettings(prefs: SecurePrefs) {
    var segmentSec by remember { mutableIntStateOf(prefs.segmentDurationSec) }
    var noiseMode by remember { mutableIntStateOf(prefs.noiseSuppressionMode) }
    // Segment length selector
    Text(
        text = "单段最长录音时长",
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary
    )
    val options = listOf(300 to "5分", 900 to "15分", 1800 to "30分", 3600 to "60分")
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        options.forEachIndexed { idx, (sec, label) ->
            SegmentedButton(
                selected = segmentSec == sec,
                onClick = { segmentSec = sec; prefs.segmentDurationSec = sec },
                shape = SegmentedButtonDefaults.itemShape(index = idx, count = options.size)
            ) {
                Text(label, maxLines = 1, softWrap = false)
            }
        }
    }
    Text(
        text = "达到时长后自动开始下一段。手动停止时保留已录内容。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    // Hardware noise suppression selector
    Text(
        text = "硬件降噪与人声过滤",
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary
    )
    val noiseOptions = listOf(
        2 to "强降噪",
        1 to "标准人声",
        0 to "原始收音"
    )
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        noiseOptions.forEachIndexed { idx, (mode, label) ->
            SegmentedButton(
                selected = noiseMode == mode,
                onClick = { noiseMode = mode; prefs.noiseSuppressionMode = mode },
                shape = SegmentedButtonDefaults.itemShape(index = idx, count = noiseOptions.size)
            ) {
                Text(label)
            }
        }
    }
    Text(
        text = when (noiseMode) {
            2 -> "适合嘈杂环境，耗电可能较高。下次录音生效。"
            1 -> "适合日常人声录制，兼顾清晰度和耗电。"
            else -> "保留环境声，不启用额外降噪。"
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    PreferenceSwitch("打开应用自动录音", "从桌面图标启动时开始录音。", prefs.autoRecordOnOpen) {
        prefs.autoRecordOnOpen = it
    }
    PreferenceSwitch("划掉任务时停止录音", "关闭后，划掉最近任务卡片仍会继续录音。", prefs.stopRecordingOnSwipeAway) {
        prefs.stopRecordingOnSwipeAway = it
    }
    PreferenceSwitch("跳过纯静音片段", "自动分段时跳过无人声的片段，手动停止时保留。", prefs.skipSilenceSegments) {
        prefs.skipSilenceSegments = it
    }
    PreferenceSwitch("停顿时自动分段", "连续静音 11 秒后开始新的一段。", prefs.autoSplitOnPause) {
        prefs.autoSplitOnPause = it
    }
}

@Composable
internal fun PrivacySettings(prefs: SecurePrefs, screenSecurity: (Boolean) -> Unit, exclude: (Boolean) -> Unit) {
    val context = LocalContext.current
    var hasUsageAccess by remember { mutableStateOf(false) }
    LifecycleResumeEffect(context) {
        hasUsageAccess = UsageStatsCollector.hasPermission(context)
        onPauseOrDispose {}
    }
    PreferenceSwitch("防截屏", "同时保护最近任务中的画面预览。", prefs.screenSecurityEnabled) {
        prefs.screenSecurityEnabled = it
        screenSecurity(it)
    }
    PreferenceSwitch("隐藏最近任务卡片", "隐藏后无法通过划掉卡片停止录音。", prefs.excludeFromRecents) {
        prefs.excludeFromRecents = it
        exclude(it)
    }
    PreferenceSwitch("语音输入文字补录", "录音时若输入法占用麦克风，通过无障碍读取并同步上屏文字。", prefs.captureVoiceInputText) {
        prefs.captureVoiceInputText = it
        RecordingForegroundService.syncConfig(context)
    }
    ListItem(
        headlineContent = { Text("应用使用时长") },
        supportingContent = { Text(if (hasUsageAccess) "已授权读取并同步使用时长" else "未授权") },
        trailingContent = {
            TextButton(onClick = { UsageStatsCollector.openUsageAccessSettings(context) }) { Text("管理权限") }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ShortcutSettings() {
    val context = LocalContext.current
    Text("亮屏时通过无障碍服务，同时按音量加和音量减即可开始或停止录音。")
    Text(
        text = "息屏后 Android 系统会拦截无障碍按键事件；开启「后台与省电 → Root 守护」后，将通过零轮询内核监听支持息屏盲录与震动反馈。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilledTonalButton(
            onClick = {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
        ) {
            Text("去无障碍设置")
        }
        FilledTonalButton(
            onClick = {
                runCatching {
                    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    }
                    context.startActivity(intent)
                }
            }
        ) {
            Text("系统通知与流体云")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            OutlinedButton(
                onClick = {
                    runCatching {
                        val sbm = context.getSystemService(StatusBarManager::class.java)
                        sbm?.requestAddTileService(
                            ComponentName(context, QuickRecordTileService::class.java),
                            "声记",
                            AndroidIcon.createWithResource(context, R.drawable.ic_tile_mic),
                            context.mainExecutor
                        ) {}
                    }
                }
            ) {
                Text("添加到下拉快捷设置")
            }
        }
    }
}
