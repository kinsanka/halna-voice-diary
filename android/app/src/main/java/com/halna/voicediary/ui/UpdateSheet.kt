package com.halna.voicediary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.halna.voicediary.BuildConfig
import com.halna.voicediary.data.AppUpdater
import com.halna.voicediary.data.ReleaseInfo
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateSheet(
    initialRelease: ReleaseInfo? = null,
    onReleaseChecked: (ReleaseInfo) -> Unit = {},
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var release by remember { mutableStateOf(initialRelease) }
    var checking by remember { mutableStateOf(false) }
    var checkError by remember { mutableStateOf<String?>(null) }

    var downloading by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableFloatStateOf(0f) }
    var downloadedBytes by remember { mutableLongStateOf(0L) }
    var totalBytes by remember { mutableLongStateOf(0L) }
    var downloadedApk by remember { mutableStateOf<File?>(null) }
    var downloadError by remember { mutableStateOf<String?>(null) }
    var needInstallPermission by remember { mutableStateOf(false) }

    fun runCheck() {
        checking = true
        checkError = null
        scope.launch {
            runCatching { AppUpdater.checkLatestRelease(BuildConfig.VERSION_NAME) }
                .onSuccess { info ->
                    release = info
                    onReleaseChecked(info)
                }
                .onFailure { err ->
                    checkError = err.message ?: "无法连接 GitHub 检查更新"
                }
            checking = false
        }
    }

    fun triggerInstall(apkFile: File) {
        if (!AppUpdater.canRequestPackageInstalls(context)) {
            needInstallPermission = true
            AppUpdater.openInstallPermissionSettings(context)
            return
        }
        needInstallPermission = false
        val ok = AppUpdater.installApk(context, apkFile)
        if (!ok) {
            downloadError = "无法唤起系统安装器，请尝试用浏览器下载安装"
        }
    }

    LaunchedEffect(Unit) {
        if (release == null) {
            runCheck()
        }
    }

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
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.SystemUpdate,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                )
                Column {
                    Text(
                        text = "应用升级",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "当前版本：v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE}) · GitHub Releases",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (checking) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
                        Text("正在从 GitHub 检查最新版本…", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }

            checkError?.let { err ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Rounded.ErrorOutline, contentDescription = null)
                        Text(err, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            release?.let { info ->
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = if (info.isUpdateAvailable) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.tertiaryContainer
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = if (info.isUpdateAvailable) Icons.Rounded.CloudDownload else Icons.Rounded.CheckCircle,
                                contentDescription = null
                            )
                            Text(
                                text = if (info.isUpdateAvailable) {
                                    "发现新版本 ${info.tagName}"
                                } else {
                                    "当前已是最新版本 (${info.tagName})"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        val meta = listOfNotNull(
                            info.publishedAt.takeIf { it.length >= 10 }?.substring(0, 10)?.let { "发布日期：$it" },
                            info.apkSizeBytes.takeIf { it > 0L }?.let { "安装包：${formatBytesMb(it)}" }
                        ).joinToString(" · ")
                        if (meta.isNotBlank()) {
                            Text(text = meta, style = MaterialTheme.typography.labelMedium)
                        }
                        if (info.notes.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = info.notes,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                        }
                    }
                }

                if (downloading) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (totalBytes > 0L) {
                            LinearProgressIndicator(
                                progress = { downloadProgress.coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = "正在下载：${formatBytesMb(downloadedBytes)} / ${formatBytesMb(totalBytes)} (${(downloadProgress * 100).toInt()}%)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(
                                text = "正在下载：${formatBytesMb(downloadedBytes)}…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                downloadError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                if (needInstallPermission && downloadedApk != null) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "请先在系统设置中允许「声记」安装未知应用，授权后回来点下方按钮即可安装。",
                                style = MaterialTheme.typography.bodySmall
                            )
                            FilledTonalButton(
                                onClick = { downloadedApk?.let { triggerInstall(it) } }
                            ) {
                                Text("已授权 · 立即安装")
                            }
                        }
                    }
                }

                val apkUrl = info.apkDownloadUrl
                if (!apkUrl.isNullOrBlank()) {
                    Button(
                        onClick = {
                            val cached = downloadedApk
                            if (cached != null && cached.exists()) {
                                triggerInstall(cached)
                                return@Button
                            }
                            downloading = true
                            downloadError = null
                            downloadProgress = 0f
                            downloadedBytes = 0L
                            totalBytes = info.apkSizeBytes
                            scope.launch {
                                runCatching {
                                    AppUpdater.downloadApk(
                                        context = context,
                                        url = apkUrl,
                                        fileName = info.apkName ?: "ShengJi-${info.tagName}.apk"
                                    ) { done, total ->
                                        downloadedBytes = done
                                        totalBytes = total
                                        if (total > 0L) {
                                            downloadProgress = done.toFloat() / total.toFloat()
                                        }
                                    }
                                }.onSuccess { file ->
                                    downloadedApk = file
                                    triggerInstall(file)
                                }.onFailure { err ->
                                    downloadError = err.message ?: "下载失败，请尝试浏览器下载"
                                }
                                downloading = false
                            }
                        },
                        enabled = !downloading,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            when {
                                downloading -> "下载中…"
                                downloadedApk?.exists() == true -> "立即安装 ${info.tagName}"
                                info.isUpdateAvailable -> "下载并安装 ${info.tagName}"
                                else -> "重新下载并覆盖安装 ${info.tagName}"
                            }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    onClick = { runCheck() },
                    enabled = !checking && !downloading,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("重新检查")
                }
                OutlinedButton(
                    onClick = {
                        AppUpdater.openInBrowser(context, release?.htmlUrl ?: AppUpdater.RELEASES_WEB_URL)
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.OpenInBrowser, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("GitHub 发布页")
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

private fun formatBytesMb(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.2f MB", mb)
}
