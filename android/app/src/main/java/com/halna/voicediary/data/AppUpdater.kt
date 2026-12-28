package com.halna.voicediary.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.halna.voicediary.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class ReleaseInfo(
    val tagName: String,
    val versionName: String,
    val title: String,
    val notes: String,
    val publishedAt: String,
    val htmlUrl: String,
    val apkName: String?,
    val apkDownloadUrl: String?,
    val apkSizeBytes: Long,
    val isUpdateAvailable: Boolean
)

/**
 * Checks GitHub Releases (`kinsanka/halna-voice-diary`), streams APK downloads with progress,
 * and launches Android's package installer via FileProvider.
 */
object AppUpdater {

    const val GITHUB_OWNER = "kinsanka"
    const val GITHUB_REPO = "halna-voice-diary"
    const val REPO_WEB_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO"
    const val RELEASES_WEB_URL = "$REPO_WEB_URL/releases"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val noRedirectClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    suspend fun checkLatestRelease(currentVersion: String = BuildConfig.VERSION_NAME, manual: Boolean = false): ReleaseInfo =
        withContext(Dispatchers.IO) {
            val suffix = if (manual) "?check=${System.currentTimeMillis()}" else ""
            val req = Request.Builder()
                .url(LATEST_RELEASE_API + suffix)
                .header("Cache-Control", "no-cache")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "HalnaVoiceDiary/${currentVersion}")
                .get()
                .build()

            val apiResult = runCatching {
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        parseGitHubRelease(body, currentVersion)
                    } else {
                        null
                    }
                }
            }.getOrNull()
            if (apiResult != null && (!manual || apiResult.isUpdateAvailable)) return@withContext apiResult

            // Zero-rate-limit fallback: resolve `github.com/<owner>/<repo>/releases/latest` 302 redirect
            val redirect = try {
                checkLatestViaRedirect(currentVersion, suffix)
            } catch (e: java.io.IOException) {
                apiResult ?: throw e
            } catch (e: IllegalStateException) {
                apiResult ?: throw e
            }
            val best = if (apiResult != null && !isNewerVersion(redirect.versionName, apiResult.versionName)) apiResult else redirect
            check(!isNewerVersion(currentVersion, best.versionName)) { "GitHub 返回的版本低于已安装版本，请稍后重试" }
            best
        }

    private fun checkLatestViaRedirect(currentVersion: String, suffix: String): ReleaseInfo {
        val req = Request.Builder()
            .url("$RELEASES_WEB_URL/latest$suffix")
            .header("Cache-Control", "no-cache")
            .header("User-Agent", "HalnaVoiceDiary/${currentVersion}")
            .head()
            .build()
        noRedirectClient.newCall(req).execute().use { resp ->
            val location = resp.header("Location").orEmpty().trim()
            val marker = "/releases/tag/"
            val idx = location.indexOf(marker)
            if (idx < 0) {
                throw IllegalStateException("检查更新失败，请稍后重试或前往 GitHub 发布页查看")
            }
            val tag = location.substring(idx + marker.length).substringBefore("?").substringBefore("#").trim()
            val version = checkedVersion(tag)
            val apkName = "ShengJi-$tag-release.apk"
            val apkUrl = "$RELEASES_WEB_URL/download/$tag/$apkName"
            return ReleaseInfo(
                tagName = tag,
                versionName = version,
                title = "声记 $tag",
                notes = "已通过 GitHub 发布页检测到版本 $tag（点击「GitHub 发布页」可查看完整更新日志）。",
                publishedAt = "",
                htmlUrl = location,
                apkName = apkName,
                apkDownloadUrl = apkUrl,
                apkSizeBytes = 0L,
                isUpdateAvailable = isNewerVersion(version, currentVersion)
            )
        }
    }

    fun parseGitHubRelease(jsonStr: String, currentVersion: String): ReleaseInfo {
        val root = JSONObject(jsonStr)
        val tag = root.optString("tag_name", "").trim()
        val version = checkedVersion(tag)
        val title = root.optString("name", "").trim().ifBlank { tag }
        val notes = root.optString("body", "").trim()
        val publishedAt = root.optString("published_at", "").trim()
        val htmlUrl = root.optString("html_url", RELEASES_WEB_URL).trim().ifBlank { RELEASES_WEB_URL }

        var apkName: String? = null
        var apkUrl: String? = null
        var apkSize = 0L
        val assets = root.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name", "")
                val url = a.optString("browser_download_url", "")
                if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank()) {
                    apkName = name
                    apkUrl = url
                    apkSize = a.optLong("size", 0L)
                    break
                }
            }
        }

        return ReleaseInfo(
            tagName = tag.ifBlank { "v$version" },
            versionName = version,
            title = title,
            notes = notes,
            publishedAt = publishedAt,
            htmlUrl = htmlUrl,
            apkName = apkName,
            apkDownloadUrl = apkUrl,
            apkSizeBytes = apkSize,
            isUpdateAvailable = isNewerVersion(version, currentVersion)
        )
    }

    suspend fun downloadApk(
        context: Context,
        url: String,
        fileName: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val updateDir = File(context.cacheDir, "updates").apply { mkdirs() }
        // Clean previous cached APKs
        updateDir.listFiles()?.forEach { runCatching { it.delete() } }

        val safeName = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "ShengJi-update.apk" }
        val tmpFile = File(updateDir, "$safeName.part")
        val finalFile = File(updateDir, safeName)

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "HalnaVoiceDiary/${BuildConfig.VERSION_NAME}")
            .get()
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("下载安装包失败 (HTTP ${resp.code})")
            }
            val body = resp.body ?: throw IllegalStateException("下载响应为空")
            val total = body.contentLength()
            var downloaded = 0L
            var lastEmitMs = 0L
            body.byteStream().use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 100L || (total > 0 && downloaded >= total)) {
                            lastEmitMs = now
                            onProgress(downloaded, total)
                        }
                    }
                    output.flush()
                }
            }
        }
        if (finalFile.exists()) finalFile.delete()
        if (!tmpFile.renameTo(finalFile)) {
            throw IllegalStateException("写入安装包失败")
        }
        finalFile
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
        }
    }

    fun installApk(context: Context, apkFile: File): Boolean {
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun openInBrowser(context: Context, url: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    internal fun checkedVersion(tag: String): String {
        val version = normalizeVersion(tag)
        check(version.split(".").all { it.toIntOrNull() != null }) { "GitHub 版本信息无效" }
        return version
    }

    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").substringBefore("-").substringBefore("+")

    fun isNewerVersion(remoteRaw: String, currentRaw: String): Boolean {
        val rParts = normalizeVersion(remoteRaw).split(".").mapNotNull { it.toIntOrNull() }
        val cParts = normalizeVersion(currentRaw).split(".").mapNotNull { it.toIntOrNull() }
        if (rParts.isEmpty() || cParts.isEmpty()) return false
        val len = maxOf(rParts.size, cParts.size)
        for (i in 0 until len) {
            val r = rParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }
}
