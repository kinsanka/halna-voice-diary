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
import androidx.compose.ui.unit.sp
import com.halna.voicediary.BuildConfig
import com.halna.voicediary.data.AppDebugLog
import com.halna.voicediary.data.AppUpdater
import com.halna.voicediary.data.ErrorTranslator
import com.halna.voicediary.data.ReleaseInfo
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateSheet(
    onReleaseChecked: (ReleaseInfo) -> Unit = {},
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var release by remember { mutableStateOf<ReleaseInfo?>(null) }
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
        if (checking || downloading) return
        checking = true
        release = null
        downloadError = null
        needInstallPermission = false
        checkError = null
        scope.launch {
            runCatching { AppUpdater.checkLatestRelease(manual = true) }
                .onSuccess { info ->
                    AppDebugLog.i("UPDATE", "检查更新成功：最新 ${info.tagName} (当前 v${BuildConfig.VERSION_NAME})")
                    if (downloadedApk?.name != info.apkName) downloadedApk = null
                    release = info
                    onReleaseChecked(info)
                }
                .onFailure { err ->
                    AppDebugLog.e("UPDATE", "检查更新失败", err)
                    checkError = ErrorTranslator.toFriendlyMessage(err.message, err)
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
            AppDebugLog.e("UPDATE", "唤起系统 APK 安装器失败", detail = "file=${apkFile.absolutePath}")
            downloadError = "无法自动打开系统安装器，请点击下方「发布页」用浏览器下载安装。"
        }
    }

    LaunchedEffect(Unit) {
        runCheck()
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
                    contentColor = MaterialTheme.colorScheme.onSurface,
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
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = if (info.isUpdateAvailable) Icons.Rounded.CloudDownload else Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = if (info.isUpdateAvailable) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.tertiary
                                }
                            )
                            Text(
                                text = if (info.isUpdateAvailable) {
                                    "发现新版本 ${info.tagName}"
                                } else {
                                    "当前已是最新版本 (${info.tagName})"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        val meta = listOfNotNull(
                            info.publishedAt.takeIf { it.length >= 10 }?.substring(0, 10)?.let { "发布日期：$it" },
                            info.apkSizeBytes.takeIf { it > 0L }?.let { "安装包：${formatBytesMb(it)}" }
                        ).joinToString(" · ")
                        if (meta.isNotBlank()) {
                            Text(
                                text = meta,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (info.notes.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                contentColor = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                FormattedChangelog(
                                    rawMarkdown = info.notes,
                                    modifier = Modifier.padding(14.dp)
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
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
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
                                    AppDebugLog.i("UPDATE", "APK 下载完成：${file.name}", "bytes=${file.length()}")
                                    downloadedApk = file
                                    triggerInstall(file)
                                }.onFailure { err ->
                                    AppDebugLog.e("UPDATE", "APK 下载失败", err, "url=$apkUrl")
                                    downloadError = ErrorTranslator.toFriendlyMessage(err.message, err)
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
                            text = when {
                                downloading -> "下载中…"
                                downloadedApk?.exists() == true -> "立即安装 ${info.tagName}"
                                info.isUpdateAvailable -> "下载并安装 ${info.tagName}"
                                else -> "重新下载并覆盖安装 ${info.tagName}"
                            },
                            maxLines = 1,
                            softWrap = false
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
                    Text("重新检查", maxLines = 1, softWrap = false)
                }
                OutlinedButton(
                    onClick = {
                        AppUpdater.openInBrowser(context, "${AppUpdater.RELEASES_WEB_URL}/latest")
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.OpenInBrowser, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("发布页", maxLines = 1, softWrap = false)
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

@Composable
private fun FormattedChangelog(
    rawMarkdown: String,
    modifier: Modifier = Modifier
) {
    val lines = remember(rawMarkdown) {
        rawMarkdown.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        lines.forEach { line ->
            when {
                line.startsWith("#") -> {
                    val heading = line.trimStart('#').trim()
                    if (heading.isNotEmpty()) {
                        Text(
                            text = heading,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                line.startsWith("- ") || line.startsWith("* ") -> {
                    val body = line.drop(2).replace("`", "").trim()
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Text(
                            text = "•",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = body,
                            style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 21.sp),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
                else -> {
                    Text(
                        text = line.replace("`", ""),
                        style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 21.sp),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

private fun formatBytesMb(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.2f MB", mb)
}
