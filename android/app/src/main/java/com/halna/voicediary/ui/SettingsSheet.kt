package com.halna.voicediary.ui

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon as AndroidIcon
import android.os.Build
import android.provider.Settings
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.halna.voicediary.BuildConfig
import com.halna.voicediary.R
import com.halna.voicediary.data.HealthStatus
import com.halna.voicediary.data.RecordingRepository
import com.halna.voicediary.data.ReleaseInfo
import com.halna.voicediary.recording.KeepAliveHelper
import com.halna.voicediary.recording.KeepAliveService
import com.halna.voicediary.recording.QuickRecordTileService
import com.halna.voicediary.recording.RecordingForegroundService
import com.halna.voicediary.recording.RootWatchdogManager
import com.halna.voicediary.recording.UsageStatsCollector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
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
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val prefs = repository.prefs

    var serverUrl by remember { mutableStateOf(prefs.serverUrl) }
    var bearerToken by remember { mutableStateOf(prefs.bearerToken) }
    var encKey by remember { mutableStateOf(prefs.transportEncKey) }
    var showToken by remember { mutableStateOf(false) }
    var showKey by remember { mutableStateOf(false) }
    var showManualCreds by remember { mutableStateOf(false) }
    var showRePair by remember { mutableStateOf(false) }
    var pairCode by remember { mutableStateOf("") }
    var pairing by remember { mutableStateOf(false) }
    var pairStatusOk by remember { mutableStateOf<Boolean?>(null) }
    var pairStatusMsg by remember { mutableStateOf("") }

    var autoRecord by remember { mutableStateOf(prefs.autoRecordOnOpen) }
    var skipSilence by remember { mutableStateOf(prefs.skipSilenceSegments) }
    var autoSplitOnPause by remember { mutableStateOf(prefs.autoSplitOnPause) }
    var screenSecure by remember { mutableStateOf(prefs.screenSecurityEnabled) }
    var transitEnc by remember { mutableStateOf(prefs.transitEncryptionEnabled) }
    var segmentSec by remember { mutableIntStateOf(prefs.segmentDurationSec) }
    var noiseMode by remember { mutableIntStateOf(prefs.noiseSuppressionMode) }
    var bgPowerSaver by remember { mutableStateOf(prefs.backgroundPowerSaver) }
    var keepAlive by remember { mutableStateOf(prefs.keepAliveEnabled) }
    var rootKeepAlive by remember { mutableStateOf(prefs.rootKeepAliveEnabled) }
    var excludeFromRecents by remember { mutableStateOf(prefs.excludeFromRecents) }
    var stopOnSwipe by remember { mutableStateOf(prefs.stopRecordingOnSwipeAway) }
    var captureVoiceInput by remember { mutableStateOf(prefs.captureVoiceInputText) }
    var ignoringBattery by remember { mutableStateOf(KeepAliveHelper.isIgnoringBatteryOptimizations(context)) }
    var hasUsageAccess by remember { mutableStateOf(UsageStatsCollector.hasPermission(context)) }
    var rootStatus by remember { mutableStateOf(RootWatchdogManager.readStatus(context)) }
    var rootBusy by remember { mutableStateOf(false) }
    var rootFeedback by remember { mutableStateOf("") }
    var rootFeedbackOk by remember { mutableStateOf<Boolean?>(null) }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                ignoringBattery = KeepAliveHelper.isIgnoringBatteryOptimizations(context)
                hasUsageAccess = UsageStatsCollector.hasPermission(context)
                rootStatus = RootWatchdogManager.readStatus(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    var testResult by remember { mutableStateOf<HealthStatus?>(null) }
    var testing by remember { mutableStateOf(false) }

    fun saveAll() {
        prefs.serverUrl = serverUrl
        prefs.bearerToken = bearerToken
        prefs.transportEncKey = encKey
        prefs.autoRecordOnOpen = autoRecord
        prefs.skipSilenceSegments = skipSilence
        prefs.autoSplitOnPause = autoSplitOnPause
        prefs.screenSecurityEnabled = screenSecure
        prefs.transitEncryptionEnabled = transitEnc
        prefs.segmentDurationSec = segmentSec
        prefs.noiseSuppressionMode = noiseMode
        prefs.backgroundPowerSaver = bgPowerSaver
        prefs.keepAliveEnabled = keepAlive
        prefs.rootKeepAliveEnabled = rootKeepAlive
        prefs.excludeFromRecents = excludeFromRecents
        prefs.stopRecordingOnSwipeAway = stopOnSwipe
        prefs.captureVoiceInputText = captureVoiceInput
        RootWatchdogManager.setKeepAliveFlag(context, keepAlive)
        RecordingForegroundService.syncConfig(context)
        if (keepAlive) {
            KeepAliveService.start(context)
        } else {
            KeepAliveService.stop(context)
        }
        onScreenSecurityChanged(screenSecure)
        onExcludeFromRecentsChanged(excludeFromRecents)
    }

    ModalBottomSheet(
        onDismissRequest = {
            saveAll()
            onDismiss()
        },
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "设置与加密同步",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold
            )

            // Server URL + 4-digit pairing card (both collapse into one compact "已配对" bar once paired)
            val isPaired = bearerToken.isNotBlank() && encKey.isNotBlank()
            if (isPaired && !showRePair) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Column {
                                Text(
                                    text = "已配对 · AES-256 加密已就绪",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = serverUrl,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.8f),
                                    maxLines = 1
                                )
                            }
                        }
                        TextButton(onClick = {
                            showRePair = true
                            pairStatusMsg = ""
                            pairStatusOk = null
                        }) {
                            Text("修改/重配")
                        }
                    }
                }
            } else {
                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = { serverUrl = it },
                    label = { Text("后端服务器地址") },
                    placeholder = { Text("http://192.168.6.99:8765 或 Tailscale/HTTPS 地址") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "4 位配对码一键认证",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            if (isPaired) {
                                TextButton(onClick = { showRePair = false }) {
                                    Text("收起")
                                }
                            }
                        }
                        Text(
                            text = "在主机终端运行 vd-pair 生成 4 位配对码（5 分钟单次有效），输入后自动填入访问令牌与加密密钥。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = pairCode,
                                onValueChange = { input ->
                                    pairCode = input.filter { it.isDigit() }.take(4)
                                },
                                label = { Text("4 位配对码") },
                                placeholder = { Text("例如 4829") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f)
                            )
                            Button(
                                onClick = {
                                    val cleanedUrl = serverUrl.trim().trimEnd('/')
                                    if (cleanedUrl.isNotBlank()) prefs.serverUrl = cleanedUrl
                                    pairing = true
                                    pairStatusOk = null
                                    pairStatusMsg = ""
                                    scope.launch {
                                        runCatching {
                                            repository.api.claimPairingCode(cleanedUrl, pairCode)
                                        }.onSuccess { creds ->
                                            bearerToken = creds.token
                                            encKey = creds.encryptionKey
                                            transitEnc = creds.requireEncryption
                                            prefs.bearerToken = creds.token
                                            prefs.transportEncKey = creds.encryptionKey
                                            prefs.transitEncryptionEnabled = creds.requireEncryption
                                            pairCode = ""
                                            pairStatusOk = true
                                            pairStatusMsg = ""
                                            showRePair = false
                                            testResult = repository.refreshHealth()
                                            repository.triggerSync()
                                        }.onFailure { err ->
                                            com.halna.voicediary.data.AppDebugLog.e("API", "配对码认证失败", err, "url=$cleanedUrl")
                                            pairStatusOk = false
                                            pairStatusMsg = com.halna.voicediary.data.ErrorTranslator.toFriendlyMessage(err.message, err)
                                        }
                                        pairing = false
                                    }
                                },
                                enabled = pairCode.length == 4 && !pairing
                            ) {
                                Text(if (pairing) "配对中…" else "一键配对")
                            }
                        }
                        if (pairStatusMsg.isNotBlank()) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = pairStatusMsg,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (pairStatusOk == true) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.error
                                    },
                                    fontWeight = FontWeight.Medium
                                )
                                if (pairStatusOk == false) {
                                    TextButton(onClick = onOpenDebugLog) {
                                        Text("查看调试日志详情")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Collapsible manual credentials (optional fallback)
            TextButton(
                onClick = { showManualCreds = !showManualCreds },
                modifier = Modifier.align(Alignment.Start)
            ) {
                val configuredTag = if (bearerToken.isNotBlank() && encKey.isNotBlank()) "已自动配置" else "未配置"
                Text(
                    if (showManualCreds) "收起手动密钥项（$configuredTag）"
                    else "高级：手动查看 / 填写访问令牌与加密密钥（$configuredTag）"
                )
            }

            if (showManualCreds) {
                OutlinedTextField(
                    value = bearerToken,
                    onValueChange = { bearerToken = it },
                    label = { Text("访问令牌 (VOICE_DIARY_TOKEN)") },
                    singleLine = true,
                    visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showToken = !showToken }) {
                            Icon(
                                if (showToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "显示/隐藏"
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = encKey,
                    onValueChange = { encKey = it },
                    label = { Text("传输加密密钥 (VOICE_DIARY_ENC_KEY, Base64)") },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showKey = !showKey }) {
                            Icon(
                                if (showKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "显示/隐藏"
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    onClick = {
                        saveAll()
                        testing = true
                        scope.launch {
                            testResult = repository.refreshHealth()
                            testing = false
                        }
                    },
                    enabled = !testing,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.NetworkCheck, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (testing) "测试中…" else "测试连接")
                }

                Button(
                    onClick = {
                        saveAll()
                        repository.triggerSync()
                        onDismiss()
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("保存并同步")
                }
            }

            testResult?.let { res ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (res.ok) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.errorContainer,
                    contentColor = if (res.ok) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onErrorContainer
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            if (res.ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = if (res.ok) {
                                "连接成功 · 模型 ${res.model.ifBlank { "Captioner" }} · 百炼Key=${if (res.captionerConfigured) "已配置" else "未配置"}"
                            } else {
                                com.halna.voicediary.data.ErrorTranslator.toFriendlyMessage(res.message)
                            },
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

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
                        onClick = { segmentSec = sec },
                        shape = SegmentedButtonDefaults.itemShape(index = idx, count = options.size)
                    ) {
                        Text(label, maxLines = 1, softWrap = false)
                    }
                }
            }
            Text(
                text = "最长可连续录 1 小时；超长录音上传后服务端会自动切分转写，并在列表与日记中合并为完整一条。停止/取消录音时，此前已录内容会自动保留。",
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
                        onClick = { noiseMode = mode },
                        shape = SegmentedButtonDefaults.itemShape(index = idx, count = noiseOptions.size)
                    ) {
                        Text(label)
                    }
                }
            }
            Text(
                text = when (noiseMode) {
                    2 -> "强降噪（VoIP 通话 DSP）：嘈杂环境人声最清晰，但通话链路功耗略高（切换后下次录音生效）。"
                    1 -> "标准人声（省电推荐）：低功耗语音识别通道，比强降噪省电约 40%，日常室内/随身录制首选。"
                    else -> "原始收音（最省电）：关闭硬件 DSP，功耗最低，完整保留环境原声。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // Switches
            val itemColors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)

            ListItem(
                headlineContent = { Text("后台省电优化（推荐开启）") },
                supportingContent = { Text("息屏或切后台时自动合并 200ms 批量采集并停绘波形，CPU 唤醒降 90%、写盘降 87%，回前台瞬间恢复流畅波形") },
                trailingContent = { Switch(checked = bgPowerSaver, onCheckedChange = { bgPowerSaver = it }) },
                colors = itemColors
            )
            ListItem(
                headlineContent = { Text("语音输入法文字自动补录") },
                supportingContent = { Text("录音时若麦克风被输入法占用，自动通过无障碍捕获上屏语音文字并同步进声记（严格排除密码框，平时手动打字不读）") },
                trailingContent = {
                    Switch(
                        checked = captureVoiceInput,
                        onCheckedChange = { enabled ->
                            captureVoiceInput = enabled
                            prefs.captureVoiceInputText = enabled
                            RecordingForegroundService.syncConfig(context)
                        }
                    )
                },
                colors = itemColors
            )
            ListItem(
                headlineContent = { Text("点开图标自动开始录音") },
                supportingContent = { Text("打开应用立即开始，从后台划掉自动停止") },
                trailingContent = { Switch(checked = autoRecord, onCheckedChange = { autoRecord = it }) },
                colors = itemColors
            )
            ListItem(
                headlineContent = { Text("自动跳过纯静音片段") },
                supportingContent = { Text("整段无人声的自动切片不上传，节省百炼费用（手动停止时始终保留）") },
                trailingContent = { Switch(checked = skipSilence, onCheckedChange = { skipSilence = it }) },
                colors = itemColors
            )
            ListItem(
                headlineContent = { Text("静默停顿自动切段") },
                supportingContent = { Text("开启后停顿 11 秒即切成新段；关闭则按上方时长连续录制一整段") },
                trailingContent = { Switch(checked = autoSplitOnPause, onCheckedChange = { autoSplitOnPause = it }) },
                colors = itemColors
            )
            ListItem(
                headlineContent = { Text("端到端传输加密 (AES-256-GCM)") },
                supportingContent = { Text("音频与日记文本在网络层外再加一层 AEAD 密文") },
                trailingContent = { Switch(checked = transitEnc, onCheckedChange = { transitEnc = it }) },
                colors = itemColors
            )
            ListItem(
                headlineContent = { Text("防截屏与多任务隐私保护") },
                supportingContent = { Text("开启 FLAG_SECURE，防止其他应用截屏或偷窥最近任务缩略图") },
                trailingContent = {
                    Switch(
                        checked = screenSecure,
                        onCheckedChange = {
                            screenSecure = it
                            onScreenSecurityChanged(it)
                        }
                    )
                },
                colors = itemColors
            )

            // Background keepalive & shortcut card
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.AccessibilityNew, contentDescription = null)
                        Text(
                            text = "快捷开关与后台保活",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    val cardItemColors = ListItemDefaults.colors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        headlineColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        supportingColor = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                    )

                    ListItem(
                        headlineContent = { Text("常驻后台保活（李跳跳同款单进程）") },
                        supportingContent = { Text("无障碍服务与主进程合并共享前台优先级，配合 Root 守护被杀后 8 秒内自动拉活并重连无障碍") },
                        trailingContent = {
                            Switch(
                                checked = keepAlive,
                                onCheckedChange = { enabled ->
                                    keepAlive = enabled
                                    prefs.keepAliveEnabled = enabled
                                    RootWatchdogManager.setKeepAliveFlag(context, enabled)
                                    if (enabled) KeepAliveService.start(context) else KeepAliveService.stop(context)
                                }
                            )
                        },
                        colors = cardItemColors
                    )

                    ListItem(
                        headlineContent = { Text("隐藏最近任务卡片（防一键清理）") },
                        supportingContent = { Text("像李跳跳一样从多任务列表隐藏卡片，一键清理全部后台时不会扫掉声记（同时待机时无障碍已切换为零事件唤醒）") },
                        trailingContent = {
                            Switch(
                                checked = excludeFromRecents,
                                onCheckedChange = { enabled ->
                                    excludeFromRecents = enabled
                                    prefs.excludeFromRecents = enabled
                                    onExcludeFromRecentsChanged(enabled)
                                }
                            )
                        },
                        colors = cardItemColors
                    )

                    ListItem(
                        headlineContent = { Text("划掉后台自动停止录音") },
                        supportingContent = { Text("开启后在多任务划掉卡片即停录；关闭则划掉后仍继续后台加密录音") },
                        trailingContent = {
                            Switch(
                                checked = stopOnSwipe,
                                onCheckedChange = {
                                    stopOnSwipe = it
                                    prefs.stopRecordingOnSwipeAway = it
                                }
                            )
                        },
                        colors = cardItemColors
                    )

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
                                        text = "Root 强力保活守护（独立进程）",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "锁定主进程与无障碍 OOM -900、解冻墓碑、录音被杀秒续录、无障碍掉线自动重连（绝不误伤李跳跳等其他无障碍）",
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
                                    Text("立即强力加固")
                                }
                                OutlinedButton(
                                    enabled = !rootBusy,
                                    onClick = {
                                        rootStatus = RootWatchdogManager.readStatus(context)
                                        if (rootStatus.isFresh() && !rootKeepAlive) {
                                            rootKeepAlive = true
                                            prefs.rootKeepAliveEnabled = true
                                        }
                                    }
                                ) {
                                    Text("刷新状态")
                                }
                            }
                        }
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
                                    text = if (ignoringBattery) "已加入电池白名单（锁屏防休眠）" else "未忽略电池优化（容易被系统杀后台）",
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

                    // Usage stats permission row (so Haruna sees per-app screen time)
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (hasUsageAccess) {
                            MaterialTheme.colorScheme.tertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)
                        },
                        contentColor = if (hasUsageAccess) {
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
                            Text(
                                text = if (hasUsageAccess) "已开启应用使用时长读取（每15分钟加密同步给哈尔娜）" else "未授权应用使用时长（开启后哈尔娜可监督你是否刷手机摸鱼）",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            if (!hasUsageAccess) {
                                FilledTonalButton(
                                    onClick = { UsageStatsCollector.openUsageAccessSettings(context) }
                                ) {
                                    Text("去授权")
                                }
                            }
                        }
                    }

                    Text(
                        text = "提示：保持系统「无障碍 → 声记」常开即可随时同时按「音量+ 与 音量-」开关录音并自动补录语音输入；建议在 ColorOS 后台管理开启「允许自启动 / 允许完全后台行为」。",
                        style = MaterialTheme.typography.bodySmall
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
                            onClick = { KeepAliveHelper.openOemBackgroundSettings(context) }
                        ) {
                            Text("ColorOS 后台/自启动")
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
                            Text("关闭顶部流体云/通知")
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
            }

            // App update card (GitHub Releases)
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = if (latestRelease?.isUpdateAvailable == true) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (latestRelease?.isUpdateAvailable == true) {
                                "发现新版本 ${latestRelease.tagName}"
                            } else {
                                "应用升级 · 当前 v${BuildConfig.VERSION_NAME}"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "从 GitHub Releases 检查更新并直接下载安装",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    FilledTonalButton(onClick = onOpenUpdater) {
                        Text(if (latestRelease?.isUpdateAvailable == true) "去升级" else "检查更新")
                    }
                }
            }

            // Ephemeral debug log viewer card
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "临时调试日志",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "查看录音/占麦/同步/位置健康及完整报错堆栈（一键复制）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(onClick = onOpenDebugLog) {
                        Text("打开日志")
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}
