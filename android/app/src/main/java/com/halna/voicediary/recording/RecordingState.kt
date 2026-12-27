package com.halna.voicediary.recording

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LiveRecordingUiState(
    val isRecording: Boolean = false,
    val segmentElapsedSec: Int = 0,
    val sessionSegmentsSaved: Int = 0,
    val isSpeechDetected: Boolean = false,
    val statusHint: String = "已暂停 · 打开开关或用快捷键开始录音"
)

object RecordingStateHolder {
    private const val WAVE_BARS = 24
    private val waveLock = Any()
    private val _waveRevision = MutableStateFlow(0L)
    val waveRevision = _waveRevision.asStateFlow()
    private val waveRing = FloatArray(WAVE_BARS) { 0.08f }

    @Volatile
    var isUiForeground: Boolean = false

    private val _state = MutableStateFlow(LiveRecordingUiState())
    val state: StateFlow<LiveRecordingUiState> = _state.asStateFlow()

    fun pushAmplitude(norm: Float) {
        synchronized(waveLock) {
            System.arraycopy(waveRing, 1, waveRing, 0, WAVE_BARS - 1)
            waveRing[WAVE_BARS - 1] = norm.coerceIn(0.06f, 1f)
            _waveRevision.value++
        }
    }

    fun copyWaveformInto(dest: FloatArray) {
        synchronized(waveLock) {
            val n = minOf(dest.size, WAVE_BARS)
            System.arraycopy(waveRing, 0, dest, 0, n)
        }
    }

    fun update(transform: (LiveRecordingUiState) -> LiveRecordingUiState) {
        val next = transform(_state.value)
        if (next != _state.value) {
            _state.value = next
        }
    }

    fun resetStopped(hint: String = "已暂停 · 划掉后台也会自动停止") {
        synchronized(waveLock) {
            waveRing.fill(0.08f)
        }
        _state.value = LiveRecordingUiState(
            isRecording = false,
            sessionSegmentsSaved = _state.value.sessionSegmentsSaved,
            statusHint = hint
        )
    }
}
