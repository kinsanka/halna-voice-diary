package com.halna.voicediary.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.halna.voicediary.BuildConfig
import com.halna.voicediary.data.RecordingRepository
import com.halna.voicediary.data.ReleaseInfo

private enum class SettingsPage(val title: String, val icon: ImageVector) {
    Recording("录音与分段", Icons.Rounded.Mic),
    Background("后台与省电", Icons.Rounded.BatteryChargingFull),
    Shortcuts("快捷键与通知", Icons.Rounded.AccessibilityNew),
    Privacy("隐私与权限", Icons.Rounded.Shield),
    Sync("配对与同步", Icons.Rounded.CloudSync)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    repository: RecordingRepository,
    latestRelease: ReleaseInfo? = null,
    onOpenUpdater: () -> Unit = {},
    onOpenDebugLog: () -> Unit = {},
    onDismiss: () -> Unit,
    onScreenSecurityChanged: (Boolean) -> Unit,
    onExcludeFromRecentsChanged: (Boolean) -> Unit = {}
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val prefs = repository.prefs
    var page by rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    val connection = remember(prefs) { lazy { ConnectionDraft(prefs) } }

    fun leavePage() {
        if (page == SettingsPage.Sync) connection.value.save()
        page = null
    }

    ModalBottomSheet(
        onDismissRequest = { leavePage(); onDismiss() },
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (page != null) {
                IconButton(onClick = ::leavePage) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回设置")
                }
            }
            Text(
                page?.title ?: "设置", Modifier.weight(1f).padding(start = 8.dp),
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold
            )
            TextButton(onClick = { leavePage(); onDismiss() }) { Text("完成") }
        }
        key(page) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(if (page == null) 2.dp else 10.dp)
            ) {
                when (page) {
                    SettingsPage.Recording -> RecordingSettings(prefs)
                    SettingsPage.Background -> BackgroundSettings(prefs)
                    SettingsPage.Shortcuts -> ShortcutSettings()
                    SettingsPage.Privacy -> PrivacySettings(prefs, onScreenSecurityChanged, onExcludeFromRecentsChanged)
                    SettingsPage.Sync -> SyncSettings(repository, connection.value, onOpenDebugLog, onDismiss)
                    null -> {
                        val configured by prefs.isServerConfiguredFlow.collectAsStateWithLifecycle()
                        SettingsPage.entries.forEach { section ->
                            val summary = when (section) {
                                SettingsPage.Recording -> "${prefs.segmentDurationSec / 60} 分钟 / 段 · 降噪与静音处理"
                                SettingsPage.Background -> if (prefs.backgroundPowerSaver) "录音省电已开启 · 后台保活与 Root" else "录音省电已关闭 · 后台保活与 Root"
                                SettingsPage.Shortcuts -> "音量键、下拉快捷开关、系统通知"
                                SettingsPage.Privacy -> "防截屏、最近任务、文字补录与使用时长"
                                SettingsPage.Sync -> if (configured) "已配置 · 连接测试与传输加密" else "连接服务器并设置传输加密"
                            }
                            SettingsLink(section.title, summary, section.icon) { page = section }
                        }
                        HorizontalDivider(Modifier.padding(vertical = 6.dp))
                        SettingsLink("应用更新", if (latestRelease?.isUpdateAvailable == true)
                            "发现新版本 ${latestRelease.tagName}" else "当前版本 v${BuildConfig.VERSION_NAME}",
                            Icons.Rounded.SystemUpdate, onOpenUpdater)
                        SettingsLink("调试日志", "查看、复制或回传诊断信息", Icons.Rounded.BugReport, onOpenDebugLog)
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun SettingsLink(title: String, summary: String, icon: ImageVector, action: () -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp)) {
        ListItem(
            modifier = Modifier.clickable(onClick = action),
            leadingContent = { Icon(icon, null, tint = MaterialTheme.colorScheme.primary) },
            headlineContent = { Text(title, fontWeight = FontWeight.Medium) },
            supportingContent = { Text(summary, style = MaterialTheme.typography.bodySmall) },
            trailingContent = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) }
        )
    }
}

@Composable
internal fun PreferenceSwitch(title: String, summary: String, initial: Boolean, change: (Boolean) -> Unit) {
    var checked by remember(initial) { mutableStateOf(initial) }
    ListItem(
        modifier = Modifier.toggleable(checked, role = Role.Switch) {
            checked = it
            change(it)
        },
        headlineContent = { Text(title) },
        supportingContent = { Text(summary) },
        trailingContent = { Switch(checked, onCheckedChange = null) },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    )
}
