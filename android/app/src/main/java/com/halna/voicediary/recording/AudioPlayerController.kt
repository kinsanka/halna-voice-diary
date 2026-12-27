package com.halna.voicediary.recording

import android.media.MediaDataSource
import android.media.MediaPlayer
import com.halna.voicediary.data.ApiClient
import com.halna.voicediary.data.AppDebugLog
import com.halna.voicediary.data.RecordingEntry
import com.halna.voicediary.data.RecordingRepository
import com.halna.voicediary.security.VaultCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

data class PlaybackUiState(
    val playingClientId: String? = null,
    val playingTitle: String = "",
    val isPlaying: Boolean = false,
    val isLoading: Boolean = false,
    val positionMs: Int = 0,
    val durationMs: Int = 0,
    val error: String? = null,
    val errorDetail: String? = null
)

/**
 * Zero-disk real-time encrypted streaming MediaDataSource:
 * - Fetches 256 KB AES-256-GCM encrypted chunks on demand via HTTP Range directly from Debian/NAS
 * - Keeps at most 6 chunks (~1.5 MB) in RAM LRU cache (0 bytes written to phone flash storage!)
 * - Supports instant start & random seeking across 30-minute recordings, and zeroes RAM on close()
 */
private class RemoteEncryptedAudioDataSource(
    private val api: ApiClient,
    private val serverId: String
) : MediaDataSource() {
    companion object {
        private const val CHUNK_SIZE = 256 * 1024
        private const val MAX_CACHED_CHUNKS = 6
    }

    private val cacheLock = Any()
    private val lruCache = LinkedHashMap<Long, ByteArray>(MAX_CACHED_CHUNKS + 1, 0.75f, true)

    @Volatile
    private var totalSize: Long = -1L

    @Volatile
    private var fullBlobFallback: ByteArray? = null

    @Volatile
    private var closed = false

    fun prime() {
        val first = api.downloadAudioChunkBlocking(serverId, 0L, (CHUNK_SIZE - 1).toLong())
        synchronized(cacheLock) {
            totalSize = first.totalSize
            if (first.rangeStart == 0L && first.bytes.size.toLong() == first.totalSize && first.totalSize > CHUNK_SIZE) {
                // Backward-compatible fallback if talking to an older server without Range support
                fullBlobFallback = first.bytes
            } else {
                putChunkLocked(0L, first.bytes)
            }
        }
    }

    private fun putChunkLocked(index: Long, data: ByteArray) {
        lruCache[index] = data
        while (lruCache.size > MAX_CACHED_CHUNKS) {
            val eldestKey = lruCache.keys.firstOrNull() ?: break
            lruCache.remove(eldestKey)?.fill(0)
        }
    }

    override fun getSize(): Long = totalSize

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed || size <= 0) return 0
        val total = totalSize
        if (total >= 0 && position >= total) return -1

        fullBlobFallback?.let { full ->
            if (position >= full.size) return -1
            val avail = minOf(size, full.size - position.toInt())
            System.arraycopy(full, position.toInt(), buffer, offset, avail)
            return avail
        }

        val chunkIndex = position / CHUNK_SIZE
        val chunkOffset = (position % CHUNK_SIZE).toInt()
        var chunk = synchronized(cacheLock) { lruCache[chunkIndex] }

        if (chunk == null) {
            val start = chunkIndex * CHUNK_SIZE
            val end = if (total > 0) {
                minOf(total - 1, start + CHUNK_SIZE - 1)
            } else {
                start + CHUNK_SIZE - 1
            }
            val fetched = try {
                api.downloadAudioChunkBlocking(serverId, start, end)
            } catch (e: Exception) {
                throw IOException(e.message ?: "串流读取失败", e)
            }
            synchronized(cacheLock) {
                if (closed) return -1
                if (fetched.totalSize > 0) totalSize = fetched.totalSize
                chunk = fetched.bytes
                putChunkLocked(chunkIndex, fetched.bytes)
            }
        }

        val bytes = chunk ?: return -1
        if (chunkOffset >= bytes.size) return -1
        val toCopy = minOf(size, bytes.size - chunkOffset)
        System.arraycopy(bytes, chunkOffset, buffer, offset, toCopy)
        return toCopy
    }

    override fun close() {
        closed = true
        synchronized(cacheLock) {
            for (b in lruCache.values) b.fill(0)
            lruCache.clear()
            fullBlobFallback?.fill(0)
            fullBlobFallback = null
        }
    }
}

private class InMemoryAudioDataSource(private var data: ByteArray?) : MediaDataSource() {
    override fun getSize(): Long = data?.size?.toLong() ?: 0L

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        val bytes = data ?: return -1
        if (position >= bytes.size) return -1
        val avail = minOf(size, bytes.size - position.toInt())
        System.arraycopy(bytes, position.toInt(), buffer, offset, avail)
        return avail
    }

    override fun close() {
        data?.fill(0)
        data = null
    }
}

class AudioPlayerController(private val repository: RecordingRepository) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var mediaPlayer: MediaPlayer? = null
    private var activeDataSource: MediaDataSource? = null
    private var tickerJob: Job? = null
    private var loadJob: Job? = null

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    fun togglePauseResume() {
        val cur = _state.value
        val mp = mediaPlayer ?: return
        runCatching {
            if (mp.isPlaying) {
                mp.pause()
                tickerJob?.cancel()
                AppDebugLog.i("PLAY", "已暂停播放：${cur.playingTitle}")
                _state.value = cur.copy(
                    isPlaying = false,
                    positionMs = mp.currentPosition.coerceIn(0, cur.durationMs.coerceAtLeast(1))
                )
            } else {
                val dur = mp.duration.coerceAtLeast(1)
                if (cur.positionMs >= dur - 150 || mp.currentPosition >= dur - 150) {
                    mp.seekTo(0)
                }
                mp.start()
                AppDebugLog.i("PLAY", "继续播放：${cur.playingTitle}")
                _state.value = cur.copy(
                    isPlaying = true,
                    positionMs = mp.currentPosition.coerceIn(0, dur),
                    durationMs = dur
                )
                startTicker()
            }
        }.onFailure { e ->
            AppDebugLog.e("PLAY", "暂停/恢复播放异常", e)
            stop()
            _state.value = PlaybackUiState(
                error = "播放器状态异常，请重新点击播放",
                errorDetail = "${e.javaClass.simpleName}: ${e.message ?: "unknown"}"
            )
        }
    }

    fun clearError() {
        val cur = _state.value
        if (cur.error != null || cur.errorDetail != null) {
            _state.value = cur.copy(error = null, errorDetail = null)
        }
    }

    fun togglePlay(entry: RecordingEntry) {
        val cur = _state.value
        if (cur.playingClientId == entry.clientId && mediaPlayer != null) {
            val mp = mediaPlayer!!
            runCatching {
                if (mp.isPlaying) {
                    mp.pause()
                    tickerJob?.cancel()
                    _state.value = cur.copy(
                        isPlaying = false,
                        positionMs = mp.currentPosition.coerceIn(0, cur.durationMs.coerceAtLeast(1))
                    )
                } else {
                    val dur = mp.duration.coerceAtLeast(1)
                    if (cur.positionMs >= dur - 150 || mp.currentPosition >= dur - 150) {
                        mp.seekTo(0)
                    }
                    mp.start()
                    _state.value = cur.copy(
                        isPlaying = true,
                        positionMs = mp.currentPosition.coerceIn(0, dur),
                        durationMs = dur
                    )
                    startTicker()
                }
            }.onFailure {
                startFreshPlayback(entry, initialSeekMs = 0)
            }
            return
        }

        startFreshPlayback(entry, initialSeekMs = 0)
    }

    private fun startFreshPlayback(entry: RecordingEntry, initialSeekMs: Int) {
        stop()
        val title = entry.displayTitle
        AppDebugLog.i("PLAY", "开始实时串流播放：$title", "clientId=${entry.clientId}, serverId=${entry.serverId}, size=${entry.fileSizeBytes}")
        _state.value = PlaybackUiState(playingClientId = entry.clientId, playingTitle = title, isLoading = true)
        loadJob = scope.launch {
            try {
                val (mp, ds) = withContext(Dispatchers.IO) {
                    val localPath = entry.localEncPath
                    val source: MediaDataSource = if (!localPath.isNullOrBlank() && File(localPath).exists()) {
                        InMemoryAudioDataSource(VaultCrypto.decryptBytes(File(localPath).readBytes()))
                    } else if (entry.serverId != null && repository.prefs.isServerConfigured()) {
                        RemoteEncryptedAudioDataSource(repository.api, entry.serverId).apply { prime() }
                    } else {
                        throw IllegalStateException("本地和服务器均未找到该录音文件")
                    }
                    val player = MediaPlayer().apply {
                        setDataSource(source)
                        prepare()
                    }
                    player to source
                }
                val dur = mp.duration.coerceAtLeast(1)
                val safeSeek = clampSeekMs(initialSeekMs, dur)
                mp.setOnCompletionListener { player ->
                    tickerJob?.cancel()
                    val finalDur = runCatching { player.duration }.getOrDefault(dur).coerceAtLeast(1)
                    _state.value = _state.value.copy(
                        isPlaying = false,
                        positionMs = finalDur,
                        durationMs = finalDur
                    )
                }
                mp.setOnErrorListener { _, what, extra ->
                    AppDebugLog.e("PLAY", "MediaPlayer 底层报错", detail = "what=$what, extra=$extra, clientId=${entry.clientId}")
                    stop()
                    _state.value = PlaybackUiState(
                        error = "播放出错 (what=$what, extra=$extra)",
                        errorDetail = "MediaPlayer onError: what=$what, extra=$extra\nclientId=${entry.clientId}\nserverId=${entry.serverId}"
                    )
                    true
                }
                if (safeSeek > 0) {
                    mp.seekTo(safeSeek)
                }
                mp.start()
                activeDataSource = ds
                mediaPlayer = mp
                AppDebugLog.i("PLAY", "串流播放中：$title (${dur / 1000}s，零落盘)")
                _state.value = PlaybackUiState(
                    playingClientId = entry.clientId,
                    playingTitle = title,
                    isPlaying = true,
                    isLoading = false,
                    positionMs = safeSeek,
                    durationMs = dur
                )
                startTicker()
            } catch (e: Exception) {
                AppDebugLog.e("PLAY", "音频串流/播放失败：$title", e, "clientId=${entry.clientId}, serverId=${entry.serverId}")
                stop()
                _state.value = PlaybackUiState(
                    error = e.message ?: "播放失败",
                    errorDetail = "${e.javaClass.simpleName}: ${e.message ?: "unknown"}\nclientId=${entry.clientId}\nserverId=${entry.serverId}"
                )
            }
        }
    }

    fun seekTo(ms: Int) {
        val mp = mediaPlayer ?: return
        val cur = _state.value
        val dur = runCatching { mp.duration }.getOrDefault(cur.durationMs).coerceAtLeast(1)
        val safeTarget = clampSeekMs(ms, dur)
        runCatching {
            mp.seekTo(safeTarget)
            _state.value = cur.copy(
                positionMs = safeTarget,
                durationMs = dur
            )
        }.onFailure {
            // Ignore transient native MediaPlayer seek errors instead of crashing
        }
    }

    fun stop() {
        loadJob?.cancel()
        loadJob = null
        tickerJob?.cancel()
        tickerJob = null
        val oldMp = mediaPlayer
        val oldDs = activeDataSource
        mediaPlayer = null
        activeDataSource = null
        _state.value = PlaybackUiState()

        if (oldMp != null || oldDs != null) {
            scope.launch(Dispatchers.IO) {
                oldMp?.let { mp ->
                    runCatching { if (mp.isPlaying) mp.stop() }
                    runCatching { mp.release() }
                }
                runCatching { oldDs?.close() }
            }
        }
    }

    private var uiVisible = false

    fun setUiVisible(visible: Boolean) {
        uiVisible = visible
        if (!visible) tickerJob?.cancel()
        else if (_state.value.isPlaying) startTicker()
    }

    private fun startTicker() {
        if (!uiVisible) return
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                val mp = mediaPlayer ?: break
                val playing = runCatching { mp.isPlaying }.getOrDefault(false)
                if (playing) {
                    val dur = runCatching { mp.duration }.getOrDefault(_state.value.durationMs).coerceAtLeast(1)
                    val pos = runCatching { mp.currentPosition }.getOrDefault(_state.value.positionMs).coerceIn(0, dur)
                    _state.value = _state.value.copy(
                        positionMs = pos,
                        durationMs = dur
                    )
                } else {
                    break
                }
                delay(120)
            }
        }
    }

    private fun clampSeekMs(requestedMs: Int, durationMs: Int): Int {
        val maxSeek = (durationMs - 150).coerceAtLeast(0)
        return requestedMs.coerceIn(0, maxSeek)
    }
}
