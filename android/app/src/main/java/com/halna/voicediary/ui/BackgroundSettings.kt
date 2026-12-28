package com.halna.voicediary.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import com.halna.voicediary.recording.HealthDataCollector
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.halna.voicediary.recording.KeepAliveHelper
import com.halna.voicediary.recording.KeepAliveService
import com.halna.voicediary.recording.RootWatchdogManager
import com.halna.voicediary.recording.RootWatchdogStatus
import com.halna.voicediary.security.SecurePrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BackgroundSettings(prefs: SecurePrefs) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ignoringBattery by remember { mutableStateOf(false) }
    var rootStatus by remember { mutableStateOf(RootWatchdogStatus()) }
    var rootKeepAlive by remember { mutableStateOf(prefs.rootKeepAliveEnabled) }
    var rootBusy by remember { mutableStateOf(false) }
    var rootFeedback by remember { mutableStateOf("") }
    var rootFeedbackOk by remember { mutableStateOf<Boolean?>(null) }

    fun refreshStatus() {
        scope.launch {
            rootStatus = withContext(Dispatchers.IO) { RootWatchdogManager.readStatus(context) }
        }
    }
    LifecycleResumeEffect(context) {
        ignoringBattery = KeepAliveHelper.isIgnoringBatteryOptimizations(context)
        refreshStatus()
        onPauseOrDispose {}
    }
    PreferenceSwitch("后台录音省电", "息屏或切到后台时，每 200 毫秒批量读取音频。", prefs.backgroundPowerSaver) {
        prefs.backgroundPowerSaver = it
    }
    PreferenceSwitch("常驻后台", "保持音量键待命。打开应用、查看记录或开始录音时按需刷新，不定时采集。", prefs.keepAliveEnabled) {
        prefs.keepAliveEnabled = it
        RootWatchdogManager.setKeepAliveFlag(context, it)
        if (it) KeepAliveService.start(context) else KeepAliveService.stop(context)
    }
    val agentEnabled by prefs.agentRefresh.collectAsStateWithLifecycle()
    val connection by prefs.agentConnection.collectAsStateWithLifecycle()
    PreferenceSwitch(
        "允许 Agent 请求刷新",
        "允许已配对的服务端在后台请求更新已授权的位置、健康与使用时长。开启后会维持网络连接，可能增加耗电。",
        agentEnabled,
        prefs::setAgentRefresh
    )
    if (agentEnabled) {
        BackgroundHealthPermission()
        Text(
            if (connection == 0L) "需要开启常驻后台，并配置 HTTPS、配对密钥和传输加密。"
            else "仅响应状态刷新请求。手机离线或系统休眠时可能延迟。",
            style = MaterialTheme.typography.bodySmall
        )
    }
    // Battery optimization whitelist live status
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (ignoringBattery) {
            MaterialTheme.colorScheme.tertiaryContainer
        } else {
            MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)
        },
        contentColor = if (ignoringBattery) {
            MaterialTheme.colorScheme.onTertiaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = if (ignoringBattery) Icons.Rounded.Shield else Icons.Rounded.BatteryChargingFull,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = if (ignoringBattery) "已允许忽略电池优化" else "系统电池优化可能限制后台运行",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (!ignoringBattery) {
                FilledTonalButton(
                    onClick = { KeepAliveHelper.requestIgnoreBatteryOptimizations(context) }
                ) {
                    Text("一键允许")
                }
            }
        }
    }
    OutlinedButton(onClick = { KeepAliveHelper.openOemBackgroundSettings(context) }) {
        Text("ColorOS 后台与自启动设置")
    }

    // Root Watchdog control block
    val rootAlive = rootStatus.isFresh()
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (rootAlive) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
        } else {
            MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
        },
        contentColor = if (rootAlive) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Root 守护",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "需要 Root 授权。支持息屏物理音量键盲录（零轮询内核监听），并在后台自动防杀与恢复无障碍。关闭可减少待机巡检耗电，但会失去息屏按键与自动恢复。",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = rootKeepAlive,
                    enabled = !rootBusy,
                    onCheckedChange = { wantEnable ->
                        rootBusy = true
                        rootFeedback = if (wantEnable) "正在申请 Root 并启动独立守护…" else "正在停止 Root 守护…"
                        rootFeedbackOk = null
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                if (wantEnable) {
                                    RootWatchdogManager.enableAndStart(context, forceReplace = true)
                                } else {
                                    RootWatchdogManager.disableAndStop(context)
                                }
                            }
                            rootStatus = result.status
                            rootFeedback = result.message
                            rootFeedbackOk = result.success
                            if (result.success) {
                                rootKeepAlive = wantEnable
                                prefs.rootKeepAliveEnabled = wantEnable
                            } else if (wantEnable) {
                                rootKeepAlive = false
                                prefs.rootKeepAliveEnabled = false
                            }
                            rootBusy = false
                        }
                    }
                )
            }

            val modeLabel = when {
                !rootAlive -> "守护未运行"
                rootStatus.mode == "module" -> "守护运行中 · 开机模块模式 (PID ${rootStatus.watchdogPid ?: "-"})"
                else -> "守护运行中 · 独立进程 v${rootStatus.scriptVersion} (PID ${rootStatus.watchdogPid ?: "-"})"
            }
            Text(
                text = modeLabel,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold
            )
            if (rootAlive || rootStatus.mainPid != null) {
                val mainDesc = rootStatus.mainPid?.let { "主进程 $it (OOM ${rootStatus.mainOom.ifBlank { "?" }})" } ?: "主进程未运行"
                val a11yDesc = if (rootStatus.a11yBound) "无障碍已绑定" else "无障碍未绑定/重连中"
                val cgDesc = if (rootStatus.wdCgroup == "/") " · 已脱离App cgroup" else ""
                Text(
                    text = "$mainDesc · $a11yDesc$cgDesc",
                    style = MaterialTheme.typography.bodySmall
                )
                val keymonDesc = if (rootStatus.keymonAlive) {
                    val devPart = rootStatus.keymonDevs.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                    "息屏按键监听运行中$devPart · 已触发 ${rootStatus.keymonTriggerCount} 次"
                } else {
                    "息屏按键监听未运行"
                }
                Text(
                    text = keymonDesc,
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = "已拉活后台 ${rootStatus.healReviveCount} 次 · 修复无障碍 ${rootStatus.healA11yCount} 次 · 录音续录 ${rootStatus.healRecCount} 次" +
                        if (rootStatus.recordingGuard) " · 录音护盾激活" else "",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (rootFeedback.isNotBlank()) {
                Text(
                    text = rootFeedback,
                    style = MaterialTheme.typography.bodySmall,
                    color = when (rootFeedbackOk) {
                        true -> MaterialTheme.colorScheme.primary
                        false -> MaterialTheme.colorScheme.error
                        null -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    enabled = !rootBusy,
                    onClick = {
                        rootBusy = true
                        rootFeedback = "正在执行 Root 白名单/OOM/无障碍自检加固…"
                        rootFeedbackOk = null
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                RootWatchdogManager.runOneShotHeal(context)
                            }
                            rootStatus = result.status
                            rootFeedback = result.message
                            rootFeedbackOk = result.success
                            rootBusy = false
                        }
                    }
                ) {
                    Text("立即检查")
                }
                OutlinedButton(
                    enabled = !rootBusy,
                    onClick = {
                        refreshStatus()
                    }
                ) {
                    Text("刷新状态")
                }
            }
            if (rootKeepAlive) {
                PreferenceSwitch(
                    "刷新时静默唤醒健康源",
                    "打开声记、查看状态页或 Agent 调取数据时，通过 Root 静默解冻 OPPO 健康并触发后台同步任务（5 分钟冷却，不弹界面）。",
                    prefs.rootWakeHealthSource
                ) {
                    prefs.rootWakeHealthSource = it
                }
            }
        }
    }
}

@Composable
@OptIn(androidx.health.connect.client.feature.ExperimentalFeatureAvailabilityApi::class)
private fun BackgroundHealthPermission() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val permission = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
    var granted by remember { mutableStateOf<Boolean?>(null) }
    var hasDataAccess by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted = permission in it }
    LifecycleResumeEffect(context) {
        val job = scope.launch {
            granted = null
            if (!HealthDataCollector.isHealthConnectAvailable(context)) return@launch
            val permissions = runCatching {
                val client = HealthConnectClient.getOrCreate(context)
                if (client.features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND)
                    != HealthConnectFeatures.FEATURE_STATUS_AVAILABLE) return@launch
                client.permissionController.getGrantedPermissions()
            }.getOrNull() ?: return@launch
            hasDataAccess = permissions.any { it in HealthDataCollector.HEALTH_CONNECT_PERMISSIONS }
            granted = permission in permissions
        }
        onPauseOrDispose { job.cancel() }
    }
    if (granted == null) return
    Text(
        if (granted == true) "已允许后台读取。心率和睡眠以健康应用的同步时间为准。"
        else "后台刷新可能仅返回旧记录。可单独允许后台读取已授权的健康数据，不增加定时采集。",
        style = MaterialTheme.typography.bodySmall
    )
    OutlinedButton(onClick = {
        if (granted == true || !hasDataAccess) HealthDataCollector.openHealthConnectSettings(context)
        else runCatching { launcher.launch(setOf(permission)) }
            .onFailure { HealthDataCollector.openHealthConnectSettings(context) }
    }) {
        Text(if (granted == true || !hasDataAccess) "管理健康权限" else "允许后台读取健康数据")
    }
}
