package com.halna.voicediary.recording

import android.media.MediaPlayer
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

data class PlaybackUiState(
    val playingClientId: String? = null,
    val isPlaying: Boolean = false,
    val isLoading: Boolean = false,
    val positionMs: Int = 0,
    val durationMs: Int = 0,
    val error: String? = null
)

class AudioPlayerController(private val repository: RecordingRepository) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var mediaPlayer: MediaPlayer? = null
    private var activeTempFile: File? = null
    private var tickerJob: Job? = null
    private var loadJob: Job? = null

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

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
                    // If completed or sitting at the end, restart from 0 cleanly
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
                // Player entered a bad native state; reload cleanly
                startFreshPlayback(entry, initialSeekMs = 0)
            }
            return
        }

        startFreshPlayback(entry, initialSeekMs = 0)
    }

    private fun startFreshPlayback(entry: RecordingEntry, initialSeekMs: Int) {
        stop()
        _state.value = PlaybackUiState(playingClientId = entry.clientId, isLoading = true)
        loadJob = scope.launch {
            try {
                val tempFile = repository.preparePlayableTempFile(entry)
                val mp = withContext(Dispatchers.IO) {
                    MediaPlayer().apply {
                        setDataSource(tempFile.absolutePath)
                        prepare()
                    }
                }
                val dur = mp.duration.coerceAtLeast(1)
                val safeSeek = clampSeekMs(initialSeekMs, dur)
                mp.setOnCompletionListener { player ->
                    tickerJob?.cancel()
                    val finalDur = runCatching { player.duration }.getOrDefault(dur).coerceAtLeast(1)
                    // Keep MediaPlayer loaded & seekable after completion so the user can drag the slider back
                    _state.value = _state.value.copy(
                        isPlaying = false,
                        positionMs = finalDur,
                        durationMs = finalDur
                    )
                }
                mp.setOnErrorListener { _, _, _ ->
                    stop()
                    _state.value = PlaybackUiState(error = "播放出错，请重试")
                    true
                }
                if (safeSeek > 0) {
                    mp.seekTo(safeSeek)
                }
                mp.start()
                activeTempFile = tempFile
                mediaPlayer = mp
                _state.value = PlaybackUiState(
                    playingClientId = entry.clientId,
                    isPlaying = true,
                    isLoading = false,
                    positionMs = safeSeek,
                    durationMs = dur
                )
                startTicker()
            } catch (e: Exception) {
                stop()
                _state.value = PlaybackUiState(error = e.message ?: "播放失败")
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
        val oldFile = activeTempFile
        mediaPlayer = null
        activeTempFile = null
        _state.value = PlaybackUiState()

        if (oldMp != null || oldFile != null) {
            scope.launch(Dispatchers.IO) {
                oldMp?.let { mp ->
                    runCatching { if (mp.isPlaying) mp.stop() }
                    runCatching { mp.release() }
                }
                oldFile?.let { VaultCrypto.shredFile(it) }
            }
        }
    }

    private fun startTicker() {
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
        // Avoid seeking to exact EOF on M4A/AAC, which can lock up NuPlayer on some Android ROMs
        val maxSeek = (durationMs - 150).coerceAtLeast(0)
        return requestedMs.coerceIn(0, maxSeek)
    }
}
