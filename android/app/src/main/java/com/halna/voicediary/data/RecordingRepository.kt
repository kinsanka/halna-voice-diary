package com.halna.voicediary.data

import android.content.Context
import com.halna.voicediary.recording.LocationCollector
import com.halna.voicediary.recording.PcmToM4aEncoder
import com.halna.voicediary.recording.RecordingStateHolder
import com.halna.voicediary.recording.RootWatchdogManager
import com.halna.voicediary.security.SecurePrefs
import com.halna.voicediary.security.VaultCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingRepository(context: Context) {
    private val appContext = context.applicationContext
    val prefs = SecurePrefs(appContext)
    private val db = RecordingDatabase(appContext)
    val api = ApiClient(prefs)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val encodeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val uploadMutex = Mutex()
    private val telemetryMutex = Mutex()
    private val inFlightTempFiles = Collections.synchronizedSet(mutableSetOf<String>())
    private val isoFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneId.of("Asia/Shanghai"))

    private val _recordings = MutableStateFlow<List<RecordingEntry>>(emptyList())
    val recordings: StateFlow<List<RecordingEntry>> = _recordings.asStateFlow()

    private val _health = MutableStateFlow<HealthStatus?>(null)
    val health: StateFlow<HealthStatus?> = _health.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _coachOverview = MutableStateFlow(CoachOverview())
    val coachOverview: StateFlow<CoachOverview> = _coachOverview.asStateFlow()

    private val _lifeOverview = MutableStateFlow(LifeOverview())
    val lifeOverview: StateFlow<LifeOverview> = _lifeOverview.asStateFlow()

    /** Live upload progress (0f..1f) keyed by clientId while uploading audio or resubmitting. */
    private val _uploadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val uploadProgress: StateFlow<Map<String, Float>> = _uploadProgress.asStateFlow()

    private fun setUploadProgress(clientId: String, progress: Float?) {
        val next = _uploadProgress.value.toMutableMap()
        if (progress == null) next.remove(clientId) else next[clientId] = progress.coerceIn(0f, 1f)
        _uploadProgress.value = next
    }

    init {
        scope.launch {
            reloadFromDbFast()
            syncPendingAndRefresh()
        }
    }

    fun vaultAudioDir(): File = File(appContext.noBackupFilesDir, "vault_audio").apply { mkdirs() }

    fun playbackCacheDir(): File = File(appContext.cacheDir, "play_tmp").apply { mkdirs() }

    fun wipePlaybackCache() {
        playbackCacheDir().listFiles()?.forEach { VaultCrypto.shredFile(it) }
    }

    fun wipePlaybackCacheAsync() {
        scope.launch { wipePlaybackCache() }
    }

    suspend fun reloadFromDb() = withContext(Dispatchers.IO) {
        _recordings.value = db.listAll()
    }

    private suspend fun reloadFromDbFast() = withContext(Dispatchers.IO) {
        val recent = db.listAll(limit = 40)
        if (recent.isNotEmpty()) {
            _recordings.value = recent
        }
        if (recent.size >= 40) {
            _recordings.value = db.listAll(limit = 1000)
        }
    }

    suspend fun refreshHealth(): HealthStatus {
        val status = api.checkHealth()
        _health.value = status
        if (status.ok) {
            AppDebugLog.i("SYNC", "健康检查通过 · 模型 ${status.model}", "server=${prefs.serverUrl}, captioner=${status.captionerConfigured}, vault=${status.obsidianVaultExists}")
        } else {
            AppDebugLog.w("SYNC", "健康检查失败：${status.message}", "server=${prefs.serverUrl}")
        }
        return status
    }

    fun markTempFileActive(fileName: String) {
        inFlightTempFiles.add(fileName)
    }

    fun unmarkTempFileActive(fileName: String) {
        inFlightTempFiles.remove(fileName)
    }

    /**
     * Encodes, encrypts, and persists a finished PCM segment on an application-scoped dispatcher
     * so stopping or destroying RecordingForegroundService NEVER cancels saving audio already recorded.
     */
    fun enqueueFinalizePcm(
        clientId: String,
        pcmFile: File,
        startedMs: Long,
        endedMs: Long,
        pcmBytes: Long,
        hadSpeech: Boolean,
        forceSave: Boolean,
        sampleRate: Int = 16000
    ): Job {
        markTempFileActive(pcmFile.name)
        return encodeScope.launch {
            try {
                finalizePcmInternal(
                    clientId = clientId,
                    pcmFile = pcmFile,
                    startedMs = startedMs,
                    endedMs = endedMs,
                    pcmBytes = pcmBytes,
                    hadSpeech = hadSpeech,
                    forceSave = forceSave,
                    sampleRate = sampleRate
                )
            } finally {
                unmarkTempFileActive(pcmFile.name)
            }
        }
    }

    /**
     * Recovers any leftover .pcm.tmp files from an unexpected crash or OS process kill
     * instead of discarding them. Tiny (<0.8s) or stale .m4a.tmp files are shredded.
     */
    fun recoverOrphanedPcmFilesAsync() {
        encodeScope.launch {
            val dir = vaultAudioDir()
            val files = dir.listFiles() ?: return@launch
            for (f in files) {
                if (inFlightTempFiles.contains(f.name)) continue
                when {
                    f.name.endsWith(".m4a.tmp") -> VaultCrypto.shredFile(f)
                    f.name.endsWith(".pcm.tmp") -> {
                        val size = f.length()
                        val minBytes = 16000L * 2L * 8L / 10L // 0.8s
                        if (size < minBytes) {
                            VaultCrypto.shredFile(f)
                        } else {
                            val cid = f.name.removeSuffix(".pcm.tmp").ifBlank {
                                "vd_${UUID.randomUUID().toString().replace("-", "").take(16)}"
                            }
                            val durationMs = (size * 1000L) / (16000L * 2L)
                            val endedMs = f.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
                            val startedMs = (endedMs - durationMs).coerceAtLeast(0L)
                            finalizePcmInternal(
                                clientId = cid,
                                pcmFile = f,
                                startedMs = startedMs,
                                endedMs = endedMs,
                                pcmBytes = size,
                                hadSpeech = true,
                                forceSave = true,
                                sampleRate = 16000
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun finalizePcmInternal(
        clientId: String,
        pcmFile: File,
        startedMs: Long,
        endedMs: Long,
        pcmBytes: Long,
        hadSpeech: Boolean,
        forceSave: Boolean,
        sampleRate: Int
    ) {
        if (!pcmFile.exists()) return
        val actualBytes = pcmBytes.coerceAtLeast(pcmFile.length())
        val durationMs = ((actualBytes * 1000L) / (sampleRate * 2L)).coerceAtLeast((endedMs - startedMs).coerceAtLeast(0L))
        val skipSilence = prefs.skipSilenceSegments
        val minDurationMs = if (forceSave) 800L else 1200L
        val minBytes = (sampleRate * 2L * minDurationMs) / 1000L
        val tooShort = durationMs < minDurationMs || actualBytes < minBytes

        if (tooShort || (!forceSave && skipSilence && !hadSpeech)) {
            VaultCrypto.shredFile(pcmFile)
            return
        }

        val dir = vaultAudioDir()
        val m4aTemp = File(dir, "$clientId.m4a.tmp")
        val encFile = File(dir, "$clientId.vdenc")
        markTempFileActive(m4aTemp.name)
        markTempFileActive(encFile.name)
        try {
            PcmToM4aEncoder.encode(
                pcmFile = pcmFile,
                outM4aFile = m4aTemp,
                sampleRate = sampleRate,
                channelCount = 1,
                bitRate = 32000
            )
            VaultCrypto.shredFile(pcmFile)

            val m4aLen = m4aTemp.length()
            if (!m4aTemp.exists() || m4aLen < 512L) {
                VaultCrypto.shredFile(m4aTemp)
                return
            }

            VaultCrypto.encryptFileAndShredSource(m4aTemp, encFile)
            val entry = RecordingEntry(
                clientId = clientId,
                localEncPath = encFile.absolutePath,
                startedAt = isoFormatter.format(Instant.ofEpochMilli(startedMs)),
                endedAt = isoFormatter.format(Instant.ofEpochMilli(endedMs)),
                durationMs = durationMs,
                fileSizeBytes = m4aLen,
                status = RecordingEntry.STATUS_LOCAL_PENDING,
                createdAtMs = startedMs
            )
            db.upsert(entry)
            reloadFromDb()
            RecordingStateHolder.update {
                it.copy(sessionSegmentsSaved = it.sessionSegmentsSaved + 1)
            }
            scope.launch { uploadSingle(entry.clientId) }
        } catch (e: Exception) {
            AppDebugLog.e("REC", "本地录音封装/加密失败：$clientId", e)
            VaultCrypto.shredFile(pcmFile)
            VaultCrypto.shredFile(m4aTemp)
        } finally {
            unmarkTempFileActive(m4aTemp.name)
            unmarkTempFileActive(encFile.name)
        }
    }

    fun saveNewLocalRecording(entry: RecordingEntry) {
        scope.launch {
            db.upsert(entry)
            reloadFromDb()
            uploadSingle(entry.clientId)
        }
    }

    fun enqueueDictationText(
        text: String,
        sourceApp: String,
        sourcePackage: String,
        startedMs: Long,
        endedMs: Long
    ) {
        val cleaned = text.trim()
        if (cleaned.length < 2) return
        val clientId = "dict_${java.util.UUID.randomUUID().toString().replace("-", "").take(16)}"
        val startSafe = startedMs.coerceAtMost(endedMs)
        val endSafe = endedMs.coerceAtLeast(startSafe + 1000L)
        val sceneLabel = if (sourceApp.isNotBlank()) "语音输入 · $sourceApp" else "语音输入"
        val entry = RecordingEntry(
            clientId = clientId,
            localEncPath = null,
            startedAt = isoFormatter.format(Instant.ofEpochMilli(startSafe)),
            endedAt = isoFormatter.format(Instant.ofEpochMilli(endSafe)),
            durationMs = (endSafe - startSafe).coerceAtLeast(1000L),
            fileSizeBytes = 0L,
            status = RecordingEntry.STATUS_LOCAL_PENDING,
            transcript = cleaned,
            summary = cleaned.take(48) + if (cleaned.length > 48) "…" else "",
            mood = "日常",
            scene = sceneLabel,
            speakers = listOf("自己"),
            createdAtMs = startSafe
        )
        scope.launch {
            db.upsert(entry)
            reloadFromDb()
            uploadDictationSingle(entry.clientId, sourceApp, sourcePackage)
        }
    }

    private suspend fun uploadDictationSingle(
        clientId: String,
        sourceApp: String = "",
        sourcePackage: String = ""
    ) = uploadMutex.withLock {
        val item = db.findByClientId(clientId) ?: return@withLock
        if (item.serverId != null || item.transcript.isBlank() || !prefs.isServerConfigured()) return@withLock
        try {
            setUploadProgress(item.clientId, 0.25f)
            db.upsert(item.copy(status = RecordingEntry.STATUS_UPLOADING, errorMessage = null))
            reloadFromDb()
            val derivedApp = sourceApp.ifBlank {
                item.scene.removePrefix("语音输入 · ").takeIf { it != item.scene }.orEmpty()
            }
            val remote = api.uploadDictationText(
                clientId = item.clientId,
                startedAt = item.startedAt,
                endedAt = item.endedAt,
                text = item.transcript,
                sourceApp = derivedApp,
                sourcePackage = sourcePackage
            )
            setUploadProgress(item.clientId, 1.0f)
            // If server merged this dictation into an earlier text-only window, drop the temporary local row
            if (remote.clientId != item.clientId) {
                db.deleteByClientId(item.clientId)
            }
            val existingTarget = db.findByClientId(remote.clientId)
            db.upsert(
                remote.copy(
                    localEncPath = null,
                    createdAtMs = existingTarget?.createdAtMs ?: remote.createdAtMs
                )
            )
            reloadFromDb()
            AppDebugLog.i(
                "DICTATION",
                if (remote.clientId != item.clientId) "语音输入已并入同窗口 (${remote.segments.size} 条)"
                else "语音输入文字已同步 (${derivedApp.ifBlank { "输入法" }})",
                "len=${item.transcript.length}, serverId=${remote.serverId}"
            )
        } catch (e: Exception) {
            AppDebugLog.e("DICTATION", "语音输入文字上传失败（已保留本地待重试）", e, "clientId=$clientId")
            db.upsert(
                item.copy(
                    status = RecordingEntry.STATUS_LOCAL_PENDING,
                    errorMessage = "${e.javaClass.simpleName}: ${e.message ?: "上传失败，稍后自动重试"}"
                )
            )
            reloadFromDb()
        } finally {
            setUploadProgress(item.clientId, null)
            delay(400L) // gentle spacing between sequential uploads
        }
    }

    fun triggerSync(manual: Boolean = false) {
        if (manual) triggerTelemetrySync(forceFreshGps = true, wakeHealth = true)
        scope.launch {
            syncPendingAndRefresh(manual = manual)
        }
    }

    private suspend fun syncPendingAndRefresh(manual: Boolean = false) {
        if (_isSyncing.value) return
        _isSyncing.value = true
        try {
            val nowMs = System.currentTimeMillis()
            if (manual || (nowMs - lastHealthCheckMs) >= 2 * 60 * 1000L) {
                lastHealthCheckMs = nowMs
                scope.launch {
                    delay(200L)
                    refreshHealth()
                }
            }
            if (!prefs.isServerConfigured()) {
                reloadFromDb()
                return
            }

            // 1) Fast-path: fetch the newest 50 items first and render IMMEDIATELY in RAM
            val metaList = db.listMeta()
            val metaByClient = metaList.associateBy { it.clientId }
            val metaByServer = metaList.mapNotNull { m -> m.serverId?.let { it to m } }.toMap()

            val firstPage = runCatching { api.listRecordings(limit = 50, offset = 0) }
                .onFailure { e -> AppDebugLog.w("SYNC", "拉取最新记录失败：${e.message}") }
                .getOrNull()

            if (!firstPage.isNullOrEmpty()) {
                val staleClientIds = mutableListOf<String>()
                val mergedFirst = firstPage.map { remote ->
                    val byClient = metaByClient[remote.clientId]
                    val byServer = remote.serverId?.let { metaByServer[it] }
                    if (byClient == null && byServer != null && byServer.clientId != remote.clientId) {
                        staleClientIds.add(byServer.clientId)
                    }
                    val meta = byClient ?: byServer
                    remote.copy(
                        localEncPath = meta?.localEncPath,
                        createdAtMs = meta?.createdAtMs ?: remote.createdAtMs
                    )
                }

                // Emit immediately in memory before SQLite write so fresh installs show data in <300ms
                val firstClientIds = mergedFirst.mapTo(HashSet()) { it.clientId }
                val firstServerIds = mergedFirst.mapNotNullTo(HashSet()) { it.serverId }
                val staleSet = staleClientIds.toHashSet()
                val keptExisting = _recordings.value.filter { existing ->
                    existing.clientId !in firstClientIds &&
                        existing.clientId !in staleSet &&
                        (existing.serverId == null || existing.serverId !in firstServerIds)
                }
                _recordings.value = (mergedFirst + keptExisting)
                    .sortedWith(compareByDescending<RecordingEntry> { it.startedAt }.thenByDescending { it.createdAtMs })

                db.upsertBatch(mergedFirst, staleClientIds)
            }

            // 2) Voice/dictation uploads ALWAYS run FIRST with zero background telemetry contention!
            val localItems = db.listAll()
            for (item in localItems) {
                val needsUpload = item.status == RecordingEntry.STATUS_LOCAL_PENDING ||
                    (item.status == RecordingEntry.STATUS_FAILED && item.serverId == null)
                if (!needsUpload) continue
                if (!item.localEncPath.isNullOrBlank() && File(item.localEncPath).exists()) {
                    uploadSingle(item.clientId)
                } else if (item.localEncPath.isNullOrBlank() && item.transcript.isNotBlank()) {
                    uploadDictationSingle(item.clientId)
                }
            }

            // 3) Pull remaining history pages in background (up to 650 items for week/month views)
            if (firstPage != null && firstPage.size >= 50) {
                val refreshedMeta = db.listMeta()
                val byClient = refreshedMeta.associateBy { it.clientId }
                val byServer = refreshedMeta.mapNotNull { m -> m.serverId?.let { it to m } }.toMap()
                val olderBatch = mutableListOf<RecordingEntry>()
                val olderStale = mutableListOf<String>()
                var offset = 50
                val pageSize = 200
                repeat(3) {
                    val page = runCatching { api.listRecordings(limit = pageSize, offset = offset) }.getOrNull()
                        ?: return@repeat
                    if (page.isEmpty()) return@repeat
                    for (remote in page) {
                        val mc = byClient[remote.clientId]
                        val ms = remote.serverId?.let { byServer[it] }
                        if (mc == null && ms != null && ms.clientId != remote.clientId) {
                            olderStale.add(ms.clientId)
                        }
                        val meta = mc ?: ms
                        olderBatch.add(
                            remote.copy(
                                localEncPath = meta?.localEncPath,
                                createdAtMs = meta?.createdAtMs ?: remote.createdAtMs
                            )
                        )
                    }
                    if (page.size < pageSize) return@repeat
                    offset += pageSize
                }
                if (olderBatch.isNotEmpty() || olderStale.isNotEmpty()) {
                    db.upsertBatch(olderBatch, olderStale)
                    reloadFromDb()
                }
            }

            // 4) Free phone storage by deleting local .vdenc files already confirmed on server
            pruneUploadedLocalAudio()

        } finally {
            _isSyncing.value = false
        }
    }

    private suspend fun pruneUploadedLocalAudio() {
        val metas = db.listMeta()
        val activeLocalPaths = HashSet<String>()
        val clearedClientIds = mutableListOf<String>()
        var freedFiles = 0

        for (m in metas) {
            val path = m.localEncPath ?: continue
            if (m.serverId != null) {
                // Already safely uploaded to server/NAS -> shred local copy to save phone storage
                val f = File(path)
                if (f.exists()) {
                    VaultCrypto.shredFile(f)
                    freedFiles += 1
                }
                clearedClientIds.add(m.clientId)
            } else {
                activeLocalPaths.add(path)
            }
        }
        if (clearedClientIds.isNotEmpty()) {
            db.clearLocalEncPaths(clearedClientIds)
        }

        // Self-heal missing localEncPath from vault_audio or auto-clean unrecoverable ghost rows
        val nowMs = System.currentTimeMillis()
        var dbChanged = false
        for (item in db.listAll()) {
            if (item.serverId != null) continue
            if (item.status != RecordingEntry.STATUS_LOCAL_PENDING && item.status != RecordingEntry.STATUS_FAILED) {
                continue
            }
            val curPath = item.localEncPath
            if (curPath.isNullOrBlank() || !File(curPath).exists()) {
                val fallbackFile = File(vaultAudioDir(), "${item.clientId}.vdenc")
                if (fallbackFile.exists() && fallbackFile.length() > 0L) {
                    db.upsert(item.copy(localEncPath = fallbackFile.absolutePath))
                    activeLocalPaths.add(fallbackFile.absolutePath)
                    dbChanged = true
                    AppDebugLog.i("SYNC", "已找回本地加密音频路径：${item.clientId}")
                } else if (
                    item.transcript.isBlank() &&
                    !inFlightTempFiles.contains("${item.clientId}.vdenc") &&
                    !inFlightTempFiles.contains("${item.clientId}.pcm.tmp") &&
                    (nowMs - item.createdAtMs) > 2 * 60 * 1000L
                ) {
                    db.deleteByClientId(item.clientId)
                    dbChanged = true
                    AppDebugLog.w(
                        "SYNC",
                        "自动清理本地文件已丢失的僵尸待上传记录：${item.clientId}",
                        "path=${item.localEncPath}"
                    )
                }
            }
        }

        // Remove orphaned .vdenc files only after 2-minute grace window and re-checking DB state
        vaultAudioDir().listFiles()?.forEach { f ->
            if (f.name.endsWith(".vdenc") &&
                !inFlightTempFiles.contains(f.name) &&
                f.absolutePath !in activeLocalPaths &&
                (nowMs - f.lastModified()) > 2 * 60 * 1000L
            ) {
                val cid = f.name.removeSuffix(".vdenc")
                val dbRow = db.findByClientId(cid)
                if (dbRow == null || dbRow.serverId != null) {
                    VaultCrypto.shredFile(f)
                    freedFiles += 1
                }
            }
        }
        if (dbChanged) {
            reloadFromDb()
        }
        if (freedFiles > 0) {
            AppDebugLog.i("STORAGE", "已自动清理手机端已上传音频 ($freedFiles 个文件)")
        }
    }

    @Volatile
    private var lastHealthCheckMs: Long = 0L

    private val _footprintRefresh = MutableStateFlow(FootprintRefresh())
    val footprintRefresh = _footprintRefresh.asStateFlow()

    private val _healthRefresh = MutableStateFlow(FootprintRefresh())
    val healthRefresh = _healthRefresh.asStateFlow()

    internal suspend fun saveAutomaticFootprint(location: android.location.Location) = withContext(Dispatchers.IO) {
        telemetryMutex.withLock {
            check(prefs.isServerConfigured() && LocationCollector.hasLocationPermission(appContext))
            val ping = LocationCollector.describe(appContext, location)
            currentCoroutineContext().ensureActive()
            val remote = api.uploadLifeTelemetry(location = ping, health = null)
            _lifeOverview.update { it.withFootprints(remote) }
            ping
        }
    }

    fun refreshFootprints() {
        val current = _footprintRefresh.value
        if (current.busy || !_footprintRefresh.compareAndSet(current, FootprintRefresh(busy = true))) return
        scope.launch {
            val message = try {
                telemetryMutex.withLock {
                    if (!LocationCollector.hasLocationPermission(appContext)) return@withLock "请先允许定位权限"
                    if (!prefs.isServerConfigured()) return@withLock "请先配对服务器，再采集足迹"
                    val ping = LocationCollector.collectCurrentLocation(
                        appContext, forceFresh = true, requireRecentFix = true
                    ) ?: return@withLock "未获取到近期位置，请检查系统定位后重试"
                    val remote = api.uploadLifeTelemetry(location = ping, health = null)
                    _lifeOverview.update { it.withFootprints(remote) }
                    "已采集足迹 · ${ping.recordedAt.substring(11, 19)}"
                }
            } catch (e: Exception) {
                AppDebugLog.e("LIFE", "单独采集足迹失败", e)
                "未能确认足迹更新，请检查网络后重试"
            }
            _footprintRefresh.value = FootprintRefresh(message = message)
        }
    }

    fun refreshHealthOnly() {
        val current = _healthRefresh.value
        if (current.busy || !_healthRefresh.compareAndSet(current, FootprintRefresh(busy = true))) return
        scope.launch {
            val message = try {
                telemetryMutex.withLock {
                    var wokeHint = ""
                    if (prefs.rootKeepAliveEnabled && prefs.rootWakeHealthSource) {
                        val wake = RootWatchdogManager.wakeHealthSourceSilently(
                            context = appContext,
                            cooldownMs = 60_000L
                        )
                        if (wake.woke) {
                            wokeHint = "（已静默唤醒健康源）"
                            kotlinx.coroutines.delay(3_500L)
                        }
                    }
                    val health = com.halna.voicediary.recording.HealthDataCollector.collectToday(appContext)
                        ?: return@withLock "未读取到今日健康数据，请检查 Health Connect 权限"
                    AppDebugLog.i(
                        "LIFE",
                        "单独刷新健康：步数=${health.steps ?: "-"} · 心率=${health.heartRate?.latestBpm ?: "-"}@${health.heartRate?.measuredAt.orEmpty()} · 睡眠=${health.sleep?.totalMinutes ?: "-"}m · 源=${health.originPackage.ifBlank { health.source }} · 写于=${health.lastSyncedAt.ifBlank { "-" }}"
                    )
                    applyLocalHealthToOverview(health)
                    if (prefs.isServerConfigured()) {
                        val remote = api.uploadLifeTelemetry(location = null, health = health)
                        _lifeOverview.value = remote
                        "健康数据已同步$wokeHint"
                    } else {
                        "已刷新本地健康数据$wokeHint"
                    }
                }
            } catch (e: Exception) {
                AppDebugLog.e("LIFE", "单独刷新健康失败", e)
                "刷新健康失败，请稍后重试"
            }
            _healthRefresh.value = FootprintRefresh(message = message)
        }
    }

    private fun toLifeHealth(health: com.halna.voicediary.recording.LocalHealthSnapshot): LifeHealth =
        LifeHealth(
            date = health.date,
            steps = health.steps,
            distanceKm = health.distanceKm,
            activeCaloriesKcal = health.activeCaloriesKcal,
            activeMinutes = health.activeMinutes,
            workouts = health.workouts.map { LifeWorkout(it.type, it.durationMinutes, it.caloriesKcal, it.startedAt) },
            heartRate = health.heartRate?.let { hr ->
                LifeHeartRate(
                    latestBpm = hr.latestBpm,
                    avgBpm = hr.avgBpm,
                    minBpm = hr.minBpm,
                    maxBpm = hr.maxBpm,
                    restingBpm = hr.restingBpm,
                    measuredAt = hr.measuredAt,
                    samples = hr.samples.map { HeartRateSample(it.time, it.bpm) }
                )
            },
            sleep = health.sleep?.let { sl ->
                LifeSleep(
                    totalMinutes = sl.totalMinutes,
                    deepMinutes = sl.deepMinutes,
                    lightMinutes = sl.lightMinutes,
                    remMinutes = sl.remMinutes,
                    awakeMinutes = sl.awakeMinutes,
                    bedtime = sl.bedtime,
                    wakeTime = sl.wakeTime,
                    sessions = sl.sessions.map { seg ->
                        SleepSessionItem(
                            bedtime = seg.bedtime,
                            wakeTime = seg.wakeTime,
                            totalMinutes = seg.totalMinutes,
                            deepMinutes = seg.deepMinutes,
                            lightMinutes = seg.lightMinutes,
                            remMinutes = seg.remMinutes,
                            awakeMinutes = seg.awakeMinutes
                        )
                    }
                )
            },
            source = health.source
        )

    private fun mergeHealthHistory(existing: List<LifeHealth>, today: LifeHealth): List<LifeHealth> {
        val rest = existing.filterNot { it.date == today.date }
        return (listOf(today) + rest).take(14)
    }

    private fun applyLocalHealthToOverview(health: com.halna.voicediary.recording.LocalHealthSnapshot) {
        val cur = _lifeOverview.value
        val localMergedHealth = toLifeHealth(health)
        _lifeOverview.value = cur.copy(
            health = localMergedHealth,
            healthHistory = mergeHealthHistory(cur.healthHistory, localMergedHealth)
        )
    }

    private val demand = RefreshPolicy()

    fun triggerTelemetrySync(
        forceFreshGps: Boolean = false,
        permissionGranted: Boolean = false,
        wakeHealth: Boolean = false
    ) {
        scope.launch {
            refreshOnDemand(forceFreshGps, permissionGranted, agent = false, wakeHealth = wakeHealth)
        }
    }

    suspend fun refreshForAgent(): String = withContext(Dispatchers.IO) {
        AppDebugLog.i("LIFE", "收到 Agent 按需刷新请求")
        withTimeoutOrNull(24_000L) {
            refreshOnDemand(forceFreshGps = false, permissionGranted = false, agent = true, wakeHealth = true)
        } ?: "unavailable"
    }

    private suspend fun refreshOnDemand(
        forceFreshGps: Boolean,
        permissionGranted: Boolean,
        agent: Boolean,
        wakeHealth: Boolean = false
    ): String = telemetryMutex.withLock {
        // Wait for the active audio upload rather than dropping a user's refresh request.
        uploadMutex.withLock { }
        currentCoroutineContext().ensureActive()
        if (agent && prefs.agentConnection.value == 0L) return@withLock "unavailable"
        if (!demand.shouldCollect(android.os.SystemClock.elapsedRealtime(), forceFreshGps || permissionGranted)) {
            return@withLock "recent_request"
        }
        // Silently wake upstream health app (e.g. OPPO Health) FIRST so it can sync to Health Connect
        // while we collect usage stats & location in parallel time!
        var healthWakeStartMs = 0L
        if ((agent || forceFreshGps || wakeHealth) && prefs.rootKeepAliveEnabled && prefs.rootWakeHealthSource) {
            val wake = RootWatchdogManager.wakeHealthSourceSilently(
                context = appContext,
                cooldownMs = 300_000L
            )
            if (wake.woke) {
                healthWakeStartMs = android.os.SystemClock.elapsedRealtime()
            }
        }
        val usage = collectUsageToday()
        currentCoroutineContext().ensureActive()
        val usageSent = usage != null && uploadUsage(usage)
        currentCoroutineContext().ensureActive()
        val life = syncLifeTelemetryInternal(forceFreshGps, healthWakeStartMs)
        val status = demand.complete(android.os.SystemClock.elapsedRealtime(), usageSent, life.first, life.second)
        if (!agent) refreshCoachOverview(usage)
        status
    }

    private suspend fun syncLifeTelemetryInternal(
        forceFreshGps: Boolean,
        healthWakeStartMs: Long = 0L
    ): Pair<Boolean, Boolean> {
        val loc = runCatching {
            com.halna.voicediary.recording.LocationCollector.collectCurrentLocation(appContext, forceFresh = forceFreshGps)
        }.onFailure { e ->
            AppDebugLog.e("LIFE", "定位采集异常", e)
        }.getOrNull()
        if (healthWakeStartMs > 0L) {
            val elapsed = android.os.SystemClock.elapsedRealtime() - healthWakeStartMs
            val waitMore = 3_500L - elapsed
            if (waitMore > 0L) {
                kotlinx.coroutines.delay(waitMore)
            }
        }
        val health = runCatching {
            com.halna.voicediary.recording.HealthDataCollector.collectToday(appContext)
        }.onFailure { e ->
            AppDebugLog.e("LIFE", "健康数据采集异常", e)
        }.getOrNull()
        if (loc != null || health != null) {
            val usageMin = _coachOverview.value.usageToday?.totalMinutes
            val originSuffix = health?.originPackage?.takeIf { it.isNotBlank() }?.let { " · 源=$it" }.orEmpty()
            val syncSuffix = health?.lastSyncedAt?.takeIf { it.isNotBlank() }?.let { " · 写于=$it" }.orEmpty()
            AppDebugLog.i(
                "LIFE",
                "按需采集：定位=${if (loc != null) "${loc.district.ifBlank { loc.city }.ifBlank { "OK" }}(${loc.provider})" else "无"} · 步数=${health?.steps ?: "-"} · 心率=${health?.heartRate?.latestBpm ?: "-"}@${health?.heartRate?.measuredAt.orEmpty()} · 睡眠=${health?.sleep?.totalMinutes ?: "-"}m@${health?.sleep?.bedtime.orEmpty()}~${health?.sleep?.wakeTime.orEmpty()} · 时长=${usageMin ?: "-"}m$originSuffix$syncSuffix"
            )
        }

        // Immediately reflect local location/health even before server responds
        val cur = _lifeOverview.value
        val localMergedLoc = if (loc != null) {
            LifeLocation(
                lat = loc.lat,
                lon = loc.lon,
                accuracyM = loc.accuracyM?.toDouble(),
                placeName = cur.currentLocation?.placeName?.ifBlank { null }
                    ?: loc.poi.ifBlank { loc.address.ifBlank { loc.district.ifBlank { loc.city } } },
                address = loc.address,
                city = loc.city,
                district = loc.district,
                poi = loc.poi,
                recordedAt = loc.recordedAt
            )
        } else cur.currentLocation

        val localMergedHealth = if (health != null) toLifeHealth(health) else cur.health
        val localMergedHistory = if (localMergedHealth != null) {
            mergeHealthHistory(cur.healthHistory, localMergedHealth)
        } else cur.healthHistory

        _lifeOverview.value = cur.copy(
            currentLocation = localMergedLoc,
            health = localMergedHealth,
            healthHistory = localMergedHistory
        )

        currentCoroutineContext().ensureActive()
        if (!prefs.isServerConfigured()) return false to false
        if (loc != null || health != null) {
            runCatching { api.uploadLifeTelemetry(loc, health) }
                .onSuccess { remote ->
                    AppDebugLog.i("LIFE", "位置与健康已加密上传", "place=${remote.currentLocation?.placeName}, weather=${remote.weather?.condition}")
                    _lifeOverview.value = remote
                    return (loc != null) to (health != null)
                }
                .onFailure { e ->
                    AppDebugLog.e("LIFE", "位置与健康上传失败", e)
                }
        }
        runCatching { api.fetchLifeOverview() }
            .onSuccess { remote -> _lifeOverview.value = remote }
            .onFailure { e -> AppDebugLog.e("LIFE", "拉取位置与健康总览失败", e) }
        return false to false
    }

    fun saveCurrentPlace(category: String, name: String) {
        scope.launch {
            if (!prefs.isServerConfigured()) return@launch
            val freshLoc = runCatching {
                com.halna.voicediary.recording.LocationCollector.collectCurrentLocation(appContext)
            }.getOrNull()
            val lat = freshLoc?.lat ?: _lifeOverview.value.currentLocation?.lat ?: return@launch
            val lon = freshLoc?.lon ?: _lifeOverview.value.currentLocation?.lon ?: return@launch
            val addr = freshLoc?.address?.ifBlank { null }
                ?: _lifeOverview.value.currentLocation?.address
                ?: ""
            runCatching {
                api.saveLifePlace(
                    category = category,
                    name = name,
                    lat = lat,
                    lon = lon,
                    address = addr
                )
            }.getOrNull()?.let { remote ->
                _lifeOverview.value = remote
            }
        }
    }

    fun deleteSavedPlace(placeId: String) {
        scope.launch {
            if (!prefs.isServerConfigured()) return@launch
            runCatching { api.deleteLifePlace(placeId) }.getOrNull()?.let { remote ->
                _lifeOverview.value = remote
            }
        }
    }

    private fun collectUsageToday(): UsageSnapshot? = runCatching {
        com.halna.voicediary.recording.UsageStatsCollector.collectToday(appContext)
    }.getOrNull()?.also { snapshot ->
        _coachOverview.value = _coachOverview.value.copy(usageToday = snapshot)
    }

    private suspend fun uploadUsage(snapshot: UsageSnapshot): Boolean =
        prefs.isServerConfigured() && runCatching { api.uploadUsageSnapshot(snapshot) }.isSuccess

    private suspend fun refreshCoachOverview(localSnap: UsageSnapshot? = _coachOverview.value.usageToday) {
        if (!prefs.isServerConfigured()) return
        runCatching { api.fetchCoachOverview() }.getOrNull()?.let { ov ->
            // Always prefer fresher local UsageStats over older server snapshot
            _coachOverview.value = if (localSnap != null) {
                ov.copy(usageToday = localSnap)
            } else {
                ov
            }
        }
    }

    fun toggleCoachTask(taskId: String) {
        scope.launch {
            if (!prefs.isServerConfigured()) return@launch
            runCatching { api.toggleCoachTask(taskId) }
            refreshCoachOverview()
        }
    }

    fun deleteCoachTask(taskId: String) {
        scope.launch {
            if (!prefs.isServerConfigured()) return@launch
            runCatching { api.deleteCoachTask(taskId) }
            refreshCoachOverview()
        }
    }

    suspend fun uploadDebugLogs(
        entries: List<DebugLogEntry> = AppDebugLog.entries.value,
        note: String = ""
    ): Result<String> {
        if (!prefs.isServerConfigured()) {
            return Result.failure(IllegalStateException("尚未连接后端服务器，无法上传日志"))
        }
        val text = AppDebugLog.exportText(entries)
        if (text.isBlank()) {
            return Result.failure(IllegalStateException("当前没有可上传的调试日志"))
        }
        return runCatching {
            val filename = api.uploadDebugLogs(
                logsText = text,
                entryCount = entries.size,
                appVersion = com.halna.voicediary.BuildConfig.VERSION_NAME,
                deviceModel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim(),
                androidVersion = android.os.Build.VERSION.RELEASE ?: android.os.Build.VERSION.SDK_INT.toString(),
                note = note
            )
            AppDebugLog.i("SYNC", "已加密上传 ${entries.size} 条调试日志到电脑端", "file=$filename")
            filename
        }.onFailure { err ->
            AppDebugLog.e("SYNC", "上传调试日志失败", err)
        }
    }

    suspend fun uploadSingle(clientId: String) = uploadMutex.withLock {
        if (!prefs.isServerConfigured()) {
            AppDebugLog.w("SYNC", "跳过上传：后端未配置 ($clientId)")
            return@withLock
        }
        val current = db.findByClientId(clientId) ?: return@withLock
        if (current.serverId != null) return@withLock
        val existingPathFile = current.localEncPath?.let { File(it) }?.takeIf { it.exists() }
        val fallbackFile = File(vaultAudioDir(), "${current.clientId}.vdenc")
            .takeIf { it.exists() && it.length() > 0L }
        val encFile = existingPathFile ?: fallbackFile
        if (encFile == null) {
            AppDebugLog.w(
                "SYNC",
                "无法上传 ${current.clientId}：本地加密音频文件已丢失",
                "path=${current.localEncPath}, size=${current.fileSizeBytes}"
            )
            if (current.transcript.isBlank()) {
                db.deleteByClientId(current.clientId)
                reloadFromDb()
            } else if (!current.localEncPath.isNullOrBlank()) {
                db.upsert(current.copy(localEncPath = null))
                reloadFromDb()
            }
            return@withLock
        }
        val activeEntry = if (existingPathFile == null) {
            current.copy(localEncPath = encFile.absolutePath).also { repaired ->
                db.upsert(repaired)
                AppDebugLog.i("SYNC", "已找回本地加密音频路径：${current.clientId}")
            }
        } else {
            current
        }

        setUploadProgress(clientId, 0.05f)
        db.upsert(activeEntry.copy(status = RecordingEntry.STATUS_UPLOADING, errorMessage = null))
        reloadFromDb()

        try {
            val plainAudio = VaultCrypto.decryptBytes(encFile.readBytes())
            val uploaded = try {
                api.uploadRecording(activeEntry, plainAudio) { pct ->
                    setUploadProgress(clientId, pct)
                }
            } finally {
                plainAudio.fill(0)
            }
            setUploadProgress(clientId, 1.0f)
            // Upload confirmed on server/NAS -> immediately shred local phone copy to save storage!
            val serverConfirmed = uploaded.serverId != null
            if (serverConfirmed) {
                VaultCrypto.shredFile(encFile)
            }
            val merged = uploaded.copy(
                localEncPath = if (serverConfirmed) null else activeEntry.localEncPath,
                createdAtMs = activeEntry.createdAtMs
            )
            db.upsert(merged)
            reloadFromDb()
            if (merged.serverId != null &&
                (merged.status == RecordingEntry.STATUS_QUEUED || merged.status == RecordingEntry.STATUS_TRANSCRIBING)
            ) {
                pollUntilSettled(merged.clientId, merged.serverId)
            }
        } catch (e: Exception) {
            AppDebugLog.e("SYNC", "录音上传失败：${activeEntry.clientId}", e, "size=${activeEntry.fileSizeBytes}, url=${prefs.serverUrl}")
            db.upsert(
                activeEntry.copy(
                    status = RecordingEntry.STATUS_LOCAL_PENDING,
                    errorMessage = "${e.javaClass.simpleName}: ${e.message ?: "上传失败，将在有网时自动重试"}"
                )
            )
            reloadFromDb()
        } finally {
            setUploadProgress(clientId, null)
            delay(400L) // strictly one-by-one upload pacing to avoid proxy/server rate limits
        }
    }

    private fun pollUntilSettled(clientId: String, serverId: String) {
        scope.launch {
            // Adaptive backoff cuts background radio wakeups ~3x while keeping short clips snappy
            var elapsedMs = 0L
            var attempt = 0
            while (elapsedMs < 240_000L) {
                val waitMs = when {
                    attempt < 2 -> 3_000L
                    attempt < 5 -> 5_000L
                    attempt < 10 -> 8_000L
                    else -> 12_000L
                }
                delay(waitMs)
                elapsedMs += waitMs
                attempt += 1
                val latest = runCatching { api.getRecording(serverId) }.getOrNull() ?: continue
                val existing = db.findByClientId(clientId)
                val merged = latest.copy(
                    localEncPath = existing?.localEncPath,
                    createdAtMs = existing?.createdAtMs ?: latest.createdAtMs
                )
                db.upsert(merged)
                reloadFromDb()
                if (merged.status != RecordingEntry.STATUS_QUEUED &&
                    merged.status != RecordingEntry.STATUS_TRANSCRIBING
                ) {
                    refreshCoachOverview()
                    return@launch
                }
            }
        }
    }

    fun retryRecording(entry: RecordingEntry) {
        scope.launch {
            retryRecordingSequentialInternal(entry)
        }
    }

    fun retryRecordingsSequentially(entries: List<RecordingEntry>) {
        if (entries.isEmpty()) return
        scope.launch {
            for (entry in entries) {
                retryRecordingSequentialInternal(entry)
            }
        }
    }

    private suspend fun retryRecordingSequentialInternal(entry: RecordingEntry) {
        val localExists = entry.localEncPath?.let { File(it).exists() } ?: false
        AppDebugLog.i(
            "SYNC",
            "顺序重试记录：${entry.clientId}",
            "serverId=${entry.serverId}, status=${entry.status}, localPath=${entry.localEncPath}, exists=$localExists, textLen=${entry.transcript.length}"
        )
        if (entry.serverId == null) {
            if (entry.localEncPath.isNullOrBlank() && entry.transcript.isNotBlank()) {
                uploadDictationSingle(entry.clientId)
            } else {
                uploadSingle(entry.clientId)
            }
        } else if (prefs.isServerConfigured()) {
            uploadMutex.withLock {
                // Audio is already stored on server/NAS: NO re-upload, just re-queue for transcription!
                db.upsert(entry.copy(status = RecordingEntry.STATUS_QUEUED, errorMessage = null))
                reloadFromDb()
                try {
                    val updated = api.retryRecording(entry.serverId)
                    db.upsert(updated.copy(localEncPath = entry.localEncPath, createdAtMs = entry.createdAtMs))
                    reloadFromDb()
                    pollUntilSettled(entry.clientId, entry.serverId)
                } catch (err: Exception) {
                    AppDebugLog.e("SYNC", "服务端重排转写失败：${entry.serverId}", err)
                    db.upsert(
                        entry.copy(
                            status = RecordingEntry.STATUS_FAILED,
                            errorMessage = "${err.javaClass.simpleName}: ${err.message ?: "重排转写失败"}"
                        )
                    )
                    reloadFromDb()
                } finally {
                    delay(400L)
                }
            }
        }
    }

    fun deleteRecording(entry: RecordingEntry) {
        scope.launch {
            entry.localEncPath?.let { VaultCrypto.shredFile(File(it)) }
            if (entry.serverId != null && prefs.isServerConfigured()) {
                runCatching { api.deleteRecording(entry.serverId) }
            }
            db.deleteByClientId(entry.clientId)
            reloadFromDb()
        }
    }

    /**
     * Decrypt local encrypted audio (or download & decrypt from server) into a short-lived
     * temp file inside app-private cacheDir for MediaPlayer playback.
     */
    suspend fun preparePlayableTempFile(entry: RecordingEntry): File = withContext(Dispatchers.IO) {
        wipePlaybackCache()
        val outFile = File(playbackCacheDir(), "play_${System.currentTimeMillis()}.m4a")
        val localPath = entry.localEncPath
        val plainBytes = if (!localPath.isNullOrBlank() && File(localPath).exists()) {
            VaultCrypto.decryptBytes(File(localPath).readBytes())
        } else if (entry.serverId != null && prefs.isServerConfigured()) {
            api.downloadAudio(entry.serverId)
        } else {
            throw IllegalStateException("本地和服务器均未找到该录音文件")
        }
        try {
            outFile.writeBytes(plainBytes)
        } finally {
            plainBytes.fill(0)
        }
        outFile
    }
}
