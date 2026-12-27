package com.halna.voicediary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.halna.voicediary.data.HealthStatus
import com.halna.voicediary.data.RecordingRepository
import com.halna.voicediary.security.SecurePrefs
import kotlinx.coroutines.launch

internal class ConnectionDraft(private val prefs: SecurePrefs) {
    var serverUrl by mutableStateOf(prefs.serverUrl)
    var bearerToken by mutableStateOf(prefs.bearerToken)
    var encKey by mutableStateOf(prefs.transportEncKey)
    var transitEnc by mutableStateOf(prefs.transitEncryptionEnabled)

    fun save() {
        prefs.serverUrl = serverUrl
        prefs.bearerToken = bearerToken
        prefs.transportEncKey = encKey
        if (prefs.transitEncryptionEnabled != transitEnc) prefs.transitEncryptionEnabled = transitEnc
    }
}

@Composable
internal fun ColumnScope.SyncSettings(
    repository: RecordingRepository,
    draft: ConnectionDraft,
    onOpenDebugLog: () -> Unit,
    onDismiss: () -> Unit
) {
    val prefs = repository.prefs
    val scope = rememberCoroutineScope()
    var showToken by remember { mutableStateOf(false) }
    var showKey by remember { mutableStateOf(false) }
    var showManualCreds by remember { mutableStateOf(false) }
    var showRePair by remember { mutableStateOf(false) }
    var pairCode by remember { mutableStateOf("") }
    var pairing by remember { mutableStateOf(false) }
    var pairStatusOk by remember { mutableStateOf<Boolean?>(null) }
    var pairStatusMsg by remember { mutableStateOf("") }
    var testResult by remember { mutableStateOf<HealthStatus?>(null) }
    var testing by remember { mutableStateOf(false) }
    // Server URL + 4-digit pairing card (both collapse into one compact "已配对" bar once paired)
    val isPaired = draft.bearerToken.isNotBlank() && draft.encKey.isNotBlank()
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
                            text = draft.serverUrl,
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
            value = draft.serverUrl,
            onValueChange = { draft.serverUrl = it },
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
                            val cleanedUrl = draft.serverUrl.trim().trimEnd('/')
                            if (cleanedUrl.isNotBlank()) prefs.serverUrl = cleanedUrl
                            pairing = true
                            pairStatusOk = null
                            pairStatusMsg = ""
                            scope.launch {
                                runCatching {
                                    repository.api.claimPairingCode(cleanedUrl, pairCode)
                                }.onSuccess { creds ->
                                    draft.bearerToken = creds.token
                                    draft.encKey = creds.encryptionKey
                                    draft.transitEnc = creds.requireEncryption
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
        val configuredTag = if (draft.bearerToken.isNotBlank() && draft.encKey.isNotBlank()) "已自动配置" else "未配置"
        Text(
            if (showManualCreds) "收起手动密钥项（$configuredTag）"
            else "高级：手动查看 / 填写访问令牌与加密密钥（$configuredTag）"
        )
    }

    if (showManualCreds) {
        OutlinedTextField(
            value = draft.bearerToken,
            onValueChange = { draft.bearerToken = it },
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
            value = draft.encKey,
            onValueChange = { draft.encKey = it },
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
                draft.save()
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
                draft.save()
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
    PreferenceSwitch("传输加密", "使用 AES-256-GCM 加密音频和日记文本。", draft.transitEnc) {
        draft.transitEnc = it
    }
}
