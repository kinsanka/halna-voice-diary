package com.halna.voicediary.recording

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.halna.voicediary.MainActivity
import com.halna.voicediary.R
import com.halna.voicediary.VoiceDiaryApp
import com.halna.voicediary.data.AppDebugLog
import com.halna.voicediary.security.SecurePrefs
import kotlinx.coroutines.Job
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Zero-gap continuous microphone recording service:
 * - Single AudioRecord stream stays open across all segments (0ms microphone gap!)
 * - 400ms PCM ring-buffer pre-roll overlap on continuous/manual splits so NO syllable is ever lost
 * - Hardware DSP NoiseSuppressor + AutomaticGainControl + 85Hz voice high-pass filter
 * - Sustained-speech VAD ignores single door slams and gentle breathing
 * - Application-scoped MediaCodec AAC/M4A encoding + immediate Android Keystore AES-256-GCM encryption
 * - Guaranteed preserve-on-stop/cancel and crash recovery so prior audio is NEVER lost
 */
class RecordingForegroundService : Service() {

    private val isRecordingActive = AtomicBoolean(false)
    private val isStopping = AtomicBoolean(false)
    private val sessionToken = AtomicLong(0L)

    @Volatile
    private var manualSplitRequested = false

    @Volatile
    private var isMicSilenced = false

    @Volatile
    private var lastMicResumedAtMs = 0L

    @Volatile
    private var audioRecord: AudioRecord? = null
    @Volatile
    private var trackedSessionId: Int = -1
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var captureThread: Thread? = null

    @Volatile
    private var lastEncodeJob: Job? = null

    @Volatile
    private var micStateRequestReceiverRegistered = false

    private val micStateRequestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_REQUEST_MIC_STATE) return
            broadcastMicState(
                recording = isRecordingActive.get() && !isStopping.get(),
                silenced = isMicSilenced
            )
        }
    }

    private val repo get() = (application as VoiceDiaryApp).repository

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                if (!isRecordingActive.get()) {
                    stopSelf()
                } else {
                    stopAllAndShutdown(
                        vibrate = intent.getBooleanExtra(EXTRA_VIBRATE, false),
                        reason = "已停止录音 · 此前录音已自动保留"
                    )
                }
                return START_NOT_STICKY
            }
            ACTION_SPLIT_NOW -> {
                if (isRecordingActive.get() && !isStopping.get()) {
                    manualSplitRequested = true
                }
                return START_NOT_STICKY
            }
            ACTION_CAPTURE_DICTATION -> {
                val text = intent.getStringExtra(EXTRA_DICTATION_TEXT)?.trim().orEmpty()
                val sourcePkg = intent.getStringExtra(EXTRA_SOURCE_PACKAGE)?.trim().orEmpty()
                val startedMs = intent.getLongExtra(EXTRA_STARTED_MS, System.currentTimeMillis())
                val endedMs = intent.getLongExtra(EXTRA_ENDED_MS, System.currentTimeMillis())
                if (text.length >= 2) {
                    val appLabel = resolveAppLabel(sourcePkg)
                    AppDebugLog.i("DICTATION", "收到无障碍补录文字 (${appLabel.ifBlank { sourcePkg }})", "chars=${text.length}")
                    repo.enqueueDictationText(
                        text = text,
                        sourceApp = appLabel,
                        sourcePackage = sourcePkg,
                        startedMs = startedMs,
                        endedMs = endedMs
                    )
                }
                if (!isRecordingActive.get()) {
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_SYNC_CONFIG -> {
                broadcastMicState(
                    recording = isRecordingActive.get() && !isStopping.get(),
                    silenced = isMicSilenced
                )
                if (!isRecordingActive.get()) {
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_TOGGLE -> {
                val vibrate = intent.getBooleanExtra(EXTRA_VIBRATE, true)
                val source = intent.getStringExtra(EXTRA_TRIGGER_SOURCE) ?: "app"
                val nowElapsed = SystemClock.elapsedRealtime()
                val prevElapsed = lastToggleHandledElapsedMs.get()
                if (prevElapsed > 0L && nowElapsed - prevElapsed < TOGGLE_DEBOUNCE_MS) {
                    AppDebugLog.i("REC", "忽略重复按键切换 (source=$source, gap=${nowElapsed - prevElapsed}ms)")
                    if (!isRecordingActive.get()) {
                        safelyFinishDuplicateForegroundStart()
                    }
                    return START_NOT_STICKY
                }
                lastToggleHandledElapsedMs.set(nowElapsed)
                RootWatchdogManager.markShortcutHandled(this)
                AppDebugLog.i("REC", "快捷键触发录音切换 (source=$source, active=${isRecordingActive.get()})")
                if (isRecordingActive.get()) {
                    stopAllAndShutdown(vibrate = vibrate, reason = "已停止录音 · 此前录音已自动保留")
                } else {
                    startRecordingFlow(vibrate = vibrate)
                }
                return START_NOT_STICKY
            }
            ACTION_RESUME_AFTER_KILL -> {
                if (!isRecordingActive.get()) {
                    startRecordingFlow(vibrate = false, isRecovery = true)
                }
                return START_NOT_STICKY
            }
            else -> {
                startRecordingFlow(vibrate = intent?.getBooleanExtra(EXTRA_VIBRATE, false) == true)
                return START_NOT_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (isRecordingActive.get() && repo.prefs.stopRecordingOnSwipeAway) {
            stopAllAndShutdown(vibrate = false, reason = "后台已关闭 · 此前录音已自动保留")
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        unregisterMicStateRequestReceiver()
        isStopping.set(true)
        stopAudioRecordHardware()
        runCatching { captureThread?.join(1000) }
        captureThread = null
        isRecordingActive.set(false)
        RecordingStateHolder.resetStopped("已停止录音 · 此前录音已自动保留")
        repo.wipePlaybackCacheAsync()
        super.onDestroy()
    }

    @SuppressLint("MissingPermission")
    private fun startRecordingFlow(vibrate: Boolean, isRecovery: Boolean = false) {
        if (!isRecordingActive.compareAndSet(false, true)) return
        sessionToken.incrementAndGet()
        isStopping.set(false)
        manualSplitRequested = false
        // If a previous capture thread is still releasing the mic (usually <30ms), wait briefly
        runCatching { captureThread?.join(500) }
        captureThread = null

        try {
            val notification = buildNotification(
                if (isRecovery) "Root 守护已自动续录 · 停止时自动保留"
                else "正在本地加密录音 · 无缝衔接 · 停止时自动保留"
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }

            // Recover any leftover PCM files from a prior crash/kill instead of deleting them
            repo.recoverOrphanedPcmFilesAsync()

            val noiseMode = repo.prefs.noiseSuppressionMode
            val ar = try {
                openAudioRecord(noiseMode)
            } catch (e: Exception) {
                if (!isRecovery) throw e
                // Audio HAL may need a brief moment to release the killed session
                runCatching { Thread.sleep(450L) }
                openAudioRecord(noiseMode)
            }
            audioRecord = ar
            trackedSessionId = ar.audioSessionId
            isMicSilenced = false
            lastMicResumedAtMs = System.currentTimeMillis()
            attachAudioEffects(ar, noiseMode)
            registerMicSilenceCallback()
            registerMicStateRequestReceiver()
            acquireRecordingWakeLock()
            ar.startRecording()
            RootWatchdogManager.markRecordingActive(this)
            broadcastMicState(recording = true, silenced = false)
            if (isRecovery) {
                AppDebugLog.w("REC", "检测到进程被系统查杀，Root 守护已自动恢复加密录音 (sessionId=${ar.audioSessionId})")
            } else {
                AppDebugLog.i("REC", "开始加密录音 (sessionId=${ar.audioSessionId}, noiseMode=$noiseMode)")
            }

            val startHint = when (noiseMode) {
                SecurePrefs.NOISE_MODE_STRONG -> "强降噪 · 无缝加密录音中"
                SecurePrefs.NOISE_MODE_STANDARD -> "标准降噪 · 无缝录音中"
                else -> "本地硬件加密录音中"
            }
            RecordingStateHolder.update {
                it.copy(
                    isRecording = true,
                    segmentElapsedSec = 0,
                    isSpeechDetected = false,
                    statusHint = startHint
                )
            }
            QuickRecordTileService.requestSync(this)
            if (vibrate) pulseVibrate(1)

            captureThread = Thread({ runCaptureLoop(ar, noiseMode) }, "vd-audio-capture").apply {
                start()
            }
            if (!isRecovery) repo.triggerTelemetrySync()
        } catch (e: Exception) {
            AppDebugLog.e("REC", "启动录音失败", e)
            RootWatchdogManager.clearRecordingActive(this)
            isRecordingActive.set(false)
            stopAudioRecordHardware()
            RecordingStateHolder.resetStopped("无法启动录音：${e.message ?: "请检查麦克风权限"}")
            stopSelf()
        }
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecord(noiseMode: Int): AudioRecord {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(SAMPLE_RATE)
        val bufferSize = maxOf(minBuf * 2, SAMPLE_RATE * 4) // >= 2 second OS DMA ring buffer for low-power batching

        val candidateSources = when (noiseMode) {
            SecurePrefs.NOISE_MODE_STRONG -> intArrayOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
            )
            SecurePrefs.NOISE_MODE_STANDARD -> intArrayOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
            )
            else -> intArrayOf(MediaRecorder.AudioSource.MIC)
        }

        var lastErr: Exception? = null
        for (source in candidateSources) {
            try {
                val ar = AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
                if (ar.state == AudioRecord.STATE_INITIALIZED) {
                    return ar
                }
                ar.release()
            } catch (e: Exception) {
                lastErr = e
            }
        }
        throw (lastErr ?: IllegalStateException("无法初始化麦克风"))
    }

    private fun attachAudioEffects(ar: AudioRecord, noiseMode: Int) {
        releaseAudioEffects()
        if (noiseMode == SecurePrefs.NOISE_MODE_RAW) return
        val sessionId = ar.audioSessionId
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        }
        if (noiseMode == SecurePrefs.NOISE_MODE_STRONG) {
            runCatching {
                if (AutomaticGainControl.isAvailable()) {
                    agc = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
                }
            }
        }
    }

    private fun releaseAudioEffects() {
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching { agc?.release() }
        agc = null
    }

    private fun acquireRecordingWakeLock() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HalnaVoiceDiary:RecordingLock").apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.acquire(3 * 60 * 60 * 1000L) // 3h safety cap, refreshed per segment
        }
    }

    private fun releaseRecordingWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
    }

    private fun registerMicSilenceCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        unregisterMicSilenceCallback()
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val cb = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                    val sid = trackedSessionId
                    if (sid < 0 || configs == null) return
                    val match = configs.firstOrNull { it.clientAudioSessionId == sid }
                    val silencedNow = match?.isClientSilenced == true
                    val prev = isMicSilenced
                    if (silencedNow != prev) {
                        isMicSilenced = silencedNow
                        AppDebugLog.i(
                            "REC",
                            if (silencedNow) "麦克风被其他应用占麦静音 (isClientSilenced=true)" else "麦克风已恢复收音 (isClientSilenced=false)"
                        )
                        if (!silencedNow) {
                            lastMicResumedAtMs = System.currentTimeMillis()
                        }
                        broadcastMicState(
                            recording = isRecordingActive.get() && !isStopping.get(),
                            silenced = silencedNow
                        )
                        val nm = getSystemService(NotificationManager::class.java)
                        val subtitle = if (silencedNow) {
                            if (repo.prefs.captureVoiceInputText) {
                                "语音输入占麦中 · 自动补录文字 · 结束后续录"
                            } else {
                                "麦克风被其他应用占用 · 结束后自动续录"
                            }
                        } else {
                            "正在本地加密录音 · 无缝衔接 · 停止时自动保留"
                        }
                        runCatching { nm?.notify(NOTIFICATION_ID, buildNotification(subtitle)) }
                    }
                }
            }
            recordingCallback = cb
            am.registerAudioRecordingCallback(cb, null)
        }
    }

    private fun unregisterMicSilenceCallback() {
        val cb = recordingCallback ?: return
        recordingCallback = null
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.unregisterAudioRecordingCallback(cb)
        }
    }

    private fun broadcastMicState(recording: Boolean, silenced: Boolean) {
        runCatching {
            val intent = Intent(ACTION_MIC_SILENCE_STATE).apply {
                setPackage(packageName)
                putExtra(EXTRA_RECORDING, recording)
                putExtra(EXTRA_SILENCED, silenced)
                putExtra(EXTRA_CAPTURE_DICTATION, repo.prefs.captureVoiceInputText)
                putExtra(EXTRA_TIMESTAMP_MS, System.currentTimeMillis())
            }
            sendBroadcast(intent)
        }
    }

    private fun resolveAppLabel(pkg: String): String {
        if (pkg.isBlank()) return ""
        return runCatching {
            val pm = packageManager
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info)?.toString()?.trim().orEmpty()
        }.getOrDefault("")
    }

    private fun registerMicStateRequestReceiver() {
        if (micStateRequestReceiverRegistered) return
        val filter = IntentFilter(ACTION_REQUEST_MIC_STATE)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(micStateRequestReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(micStateRequestReceiver, filter)
            }
            micStateRequestReceiverRegistered = true
        }
    }

    private fun unregisterMicStateRequestReceiver() {
        if (!micStateRequestReceiverRegistered) return
        micStateRequestReceiverRegistered = false
        runCatching { unregisterReceiver(micStateRequestReceiver) }
    }

    private fun stopAudioRecordHardware(releaseWakeLock: Boolean = true) {
        unregisterMicSilenceCallback()
        unregisterMicStateRequestReceiver()
        trackedSessionId = -1
        isMicSilenced = false
        broadcastMicState(recording = false, silenced = false)
        val ar = audioRecord
        audioRecord = null
        if (ar != null) {
            runCatching { ar.stop() }
            runCatching { ar.release() }
        }
        releaseAudioEffects()
        if (releaseWakeLock) {
            releaseRecordingWakeLock()
        }
    }

    private fun acquireShutdownWakeLock() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HalnaVoiceDiary:RecordingLock").apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.acquire(25_000L)
        }
    }

    private fun safelyFinishDuplicateForegroundStart() {
        runCatching {
            val notif = buildNotification("快捷键已响应")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        stopSelf()
    }

    private fun runCaptureLoop(ar: AudioRecord, initialNoiseMode: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)

        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val dir = repo.vaultAudioDir()
        val shortBuf = ShortArray(BG_FRAME_SAMPLES) // up to 200ms @ 16kHz = 3200 samples (zero alloc)
        val byteBuf = ByteArray(BG_FRAME_SAMPLES * 2)
        val overlapRing = PcmRingBuffer(OVERLAP_BYTES)
        val highPass = VoiceHighPassFilter()

        var segClientId = newClientId()
        var segPcmFile = File(dir, "$segClientId.pcm.tmp")
        repo.markTempFileActive(segPcmFile.name)
        var segOut = BufferedOutputStream(FileOutputStream(segPcmFile), PCM_WRITE_BUFFER_BYTES)
        var segStartedMs = System.currentTimeMillis()
        var segPcmBytes = 0L

        var speechTicks = 0
        var consecutiveSpeechTicks = 0
        var confirmedSpeechBursts = 0
        var trailingSilenceTicks = 0

        var waveMsAccum = 0L
        var vadMsAccum = 0L
        var rmsAccum = 0.0
        var rmsAccumCount = 0

        fun closeAndDispatchSegment(forceSave: Boolean, startNext: Boolean, prependOverlap: Boolean) {
            val endedMs = System.currentTimeMillis()
            val finishedCid = segClientId
            val finishedFile = segPcmFile
            val finishedStartMs = segStartedMs
            val finishedBytes = segPcmBytes
            val hadSpeech = confirmedSpeechBursts >= 1 || speechTicks >= MIN_SPEECH_TICKS * 2

            runCatching { segOut.flush() }
            runCatching { segOut.close() }

            if (startNext && !isStopping.get()) {
                val overlapBytes = if (prependOverlap) overlapRing.snapshot() else ByteArray(0)
                val overlapMs = (overlapBytes.size.toLong() * 1000L) / (SAMPLE_RATE * 2L)
                segClientId = newClientId()
                segPcmFile = File(dir, "$segClientId.pcm.tmp")
                repo.markTempFileActive(segPcmFile.name)
                segOut = BufferedOutputStream(FileOutputStream(segPcmFile), PCM_WRITE_BUFFER_BYTES)
                segStartedMs = endedMs - overlapMs
                segPcmBytes = 0L
                if (overlapBytes.isNotEmpty()) {
                    segOut.write(overlapBytes)
                    segPcmBytes += overlapBytes.size
                }
                speechTicks = 0
                consecutiveSpeechTicks = 0
                confirmedSpeechBursts = 0
                trailingSilenceTicks = 0
                if (!prependOverlap) {
                    overlapRing.clear()
                }
                acquireRecordingWakeLock()
                RecordingStateHolder.update {
                    it.copy(
                        isRecording = true,
                        segmentElapsedSec = 0,
                        isSpeechDetected = false
                    )
                }
            }

            // Encode + encrypt + save on Application-scoped dispatcher so stopping/cancelling NEVER loses audio!
            lastEncodeJob = repo.enqueueFinalizePcm(
                clientId = finishedCid,
                pcmFile = finishedFile,
                startedMs = finishedStartMs,
                endedMs = endedMs,
                pcmBytes = finishedBytes,
                hadSpeech = hadSpeech,
                forceSave = forceSave,
                sampleRate = SAMPLE_RATE
            )
        }

        var activeAr = ar
        var consecutiveReadErrors = 0
        var zeroResumeMs = 0L
        var lastReopenAtMs = 0L

        fun tryReopenAudioRecord(): Boolean {
            val nowMs = System.currentTimeMillis()
            if (isStopping.get() || nowMs - lastReopenAtMs < 4000L) return false
            lastReopenAtMs = nowMs
            return try {
                runCatching { activeAr.stop() }
                runCatching { activeAr.release() }
                val mode = repo.prefs.noiseSuppressionMode
                val fresh = openAudioRecord(mode)
                activeAr = fresh
                audioRecord = fresh
                trackedSessionId = fresh.audioSessionId
                attachAudioEffects(fresh, mode)
                fresh.startRecording()
                consecutiveReadErrors = 0
                zeroResumeMs = 0L
                AppDebugLog.w("REC", "检测到占麦后音频流异常，已自动重建 AudioRecord (sessionId=${fresh.audioSessionId})")
                true
            } catch (e: Exception) {
                AppDebugLog.e("REC", "自动重建 AudioRecord 失败", e)
                false
            }
        }

        try {
            while (!isStopping.get()) {
                val uiVisible = RecordingStateHolder.isUiForeground && (powerManager?.isInteractive != false)
                val lowPowerBatch = repo.prefs.backgroundPowerSaver && !uiVisible
                val targetSamples = if (lowPowerBatch) BG_FRAME_SAMPLES else FG_FRAME_SAMPLES

                val read = activeAr.read(shortBuf, 0, targetSamples)
                if (read < 0) {
                    if (isStopping.get()) break
                    consecutiveReadErrors += 1
                    if (consecutiveReadErrors >= 15) {
                        tryReopenAudioRecord()
                    }
                    Thread.sleep(50)
                    continue
                }
                consecutiveReadErrors = 0
                if (read == 0) {
                    Thread.sleep(20)
                    continue
                }

                // When Android silences our background mic (e.g., user is using a voice IME),
                // skip writing all-zero frames & pause trailing-silence timeout so segments don't break.
                if (isMicSilenced) {
                    zeroResumeMs = 0L
                    if (uiVisible) {
                        RecordingStateHolder.update { cur ->
                            val hint = if (repo.prefs.captureVoiceInputText) {
                                "语音输入占麦中 · 自动补录文字"
                            } else {
                                "麦克风被其他应用占用 · 结束后自动续录"
                            }
                            if (cur.statusHint == hint && !cur.isSpeechDetected) cur
                            else cur.copy(isRecording = true, isSpeechDetected = false, statusHint = hint)
                        }
                    }
                    continue
                }

                val noiseMode = repo.prefs.noiseSuppressionMode
                if (noiseMode == SecurePrefs.NOISE_MODE_STRONG) {
                    highPass.processInPlace(shortBuf, read)
                }

                // Compute RMS energy & pack little-endian PCM bytes without allocations
                var sumSq = 0.0
                var bi = 0
                for (i in 0 until read) {
                    val s = shortBuf[i].toInt()
                    sumSq += s.toDouble() * s.toDouble()
                    byteBuf[bi++] = (s and 0xFF).toByte()
                    byteBuf[bi++] = ((s ushr 8) and 0xFF).toByte()
                }
                val frameMs = (read * 1000L) / SAMPLE_RATE

                // Self-heal if an OEM ROM left AudioRecord emitting pure digital zeros right after mic release
                if (sumSq == 0.0 && lastMicResumedAtMs > 0L && (System.currentTimeMillis() - lastMicResumedAtMs) in 500L..12_000L) {
                    zeroResumeMs += frameMs
                    if (zeroResumeMs >= 3500L) {
                        tryReopenAudioRecord()
                    }
                    continue
                } else if (sumSq > 0.0) {
                    zeroResumeMs = 0L
                }

                val bytesWritten = read * 2
                segOut.write(byteBuf, 0, bytesWritten)
                segPcmBytes += bytesWritten
                overlapRing.write(byteBuf, 0, bytesWritten)

                val frameRms = sqrt(sumSq / read)
                rmsAccum += frameRms
                rmsAccumCount += 1
                waveMsAccum += frameMs
                vadMsAccum += frameMs

                // Push live waveform ONLY when UI is visible (zero wake/lock churn in background!)
                if (uiVisible && waveMsAccum >= 60L) {
                    waveMsAccum = 0L
                    val norm = sqrt((frameRms.toFloat() / 9000f).coerceIn(0f, 1f)).coerceIn(0.06f, 1f)
                    RecordingStateHolder.pushAmplitude(norm)
                }

                // Evaluate VAD + timer every >=100ms (1 tick = 100ms; 200ms bg batch = 2 ticks)
                if (vadMsAccum >= 100L) {
                    val ticks = (vadMsAccum / 100L).toInt().coerceAtLeast(1)
                    vadMsAccum %= 100L
                    val avgRms = if (rmsAccumCount > 0) rmsAccum / rmsAccumCount else 0.0
                    rmsAccum = 0.0
                    rmsAccumCount = 0

                    val rmsThreshold = when (noiseMode) {
                        SecurePrefs.NOISE_MODE_STRONG -> VAD_RMS_STRONG
                        SecurePrefs.NOISE_MODE_STANDARD -> VAD_RMS_STANDARD
                        else -> VAD_RMS_RAW
                    }
                    val burstMinTicks = when (noiseMode) {
                        SecurePrefs.NOISE_MODE_STRONG -> 5  // 0.5s sustained speech (ignores door slams)
                        SecurePrefs.NOISE_MODE_STANDARD -> 4
                        else -> 2
                    }

                    if (avgRms >= rmsThreshold) {
                        val prevConsec = consecutiveSpeechTicks
                        consecutiveSpeechTicks += ticks
                        trailingSilenceTicks = 0
                        if (consecutiveSpeechTicks >= burstMinTicks) {
                            speechTicks += ticks
                            if (prevConsec < burstMinTicks) {
                                confirmedSpeechBursts += 1
                            }
                        }
                    } else {
                        consecutiveSpeechTicks = 0
                        trailingSilenceTicks += ticks
                    }

                    val talkingNow = consecutiveSpeechTicks >= burstMinTicks
                    val elapsedSec = ((System.currentTimeMillis() - segStartedMs) / 1000L).toInt().coerceAtLeast(0)
                    val maxSegmentSec = repo.prefs.segmentDurationSec

                    if (uiVisible) {
                        RecordingStateHolder.update { cur ->
                            val hint = when {
                                talkingNow -> "检测到人声 · 降噪无缝录音中"
                                noiseMode == SecurePrefs.NOISE_MODE_STRONG -> "强降噪监听中 · 停止自动保留"
                                else -> "省电录音中 · 停止自动保留"
                            }
                            if (cur.isRecording && cur.segmentElapsedSec == elapsedSec && cur.isSpeechDetected == talkingNow) {
                                cur
                            } else {
                                cur.copy(
                                    isRecording = true,
                                    segmentElapsedSec = elapsedSec,
                                    isSpeechDetected = talkingNow,
                                    statusHint = hint
                                )
                            }
                        }
                    }

                    // Check segment rotation triggers (0ms gap!)
                    if (manualSplitRequested) {
                        manualSplitRequested = false
                        closeAndDispatchSegment(forceSave = true, startNext = true, prependOverlap = true)
                    } else if (elapsedSec >= maxSegmentSec) {
                        // Continuous max-length split: prepend 400ms overlap so NO character is lost!
                        closeAndDispatchSegment(forceSave = false, startNext = true, prependOverlap = true)
                    } else if (
                        repo.prefs.autoSplitOnPause &&
                        confirmedSpeechBursts >= 1 &&
                        speechTicks >= PAUSE_SPLIT_MIN_SPEECH_TICKS &&
                        trailingSilenceTicks >= PAUSE_SPLIT_SILENCE_TICKS &&
                        elapsedSec >= 8
                    ) {
                        // Optional natural pause split after speech
                        closeAndDispatchSegment(forceSave = false, startNext = true, prependOverlap = false)
                    }
                }
            }
        } catch (_: Exception) {
            // AudioRecord stopped or interrupted during shutdown
        } finally {
            // ALWAYS preserve audio captured before stopping/cancelling (forceSave = true)!
            closeAndDispatchSegment(forceSave = true, startNext = false, prependOverlap = false)
            overlapRing.clear()
        }
    }

    private fun stopAllAndShutdown(vibrate: Boolean, reason: String) {
        if (!isStopping.compareAndSet(false, true)) return
        RootWatchdogManager.clearRecordingActive(this)
        val stoppingToken = sessionToken.get()
        manualSplitRequested = false
        acquireShutdownWakeLock()
        stopAudioRecordHardware(releaseWakeLock = false)
        val threadToJoin = captureThread

        if (vibrate) pulseVibrate(2)
        RecordingStateHolder.resetStopped(reason)
        QuickRecordTileService.requestSync(this)

        // Release mic & allow immediate restart right after PCM handoff (~30ms), while still
        // keeping the process alive until background M4A encode finishes if no new session started.
        Thread({
            try {
                runCatching { threadToJoin?.join(1500) }
                if (sessionToken.get() == stoppingToken) {
                    captureThread = null
                    isRecordingActive.set(false)
                    isStopping.set(false)
                }
                val pendingJob = lastEncodeJob
                if (pendingJob != null) {
                    val deadline = System.currentTimeMillis() + 20_000L
                    while (pendingJob.isActive && System.currentTimeMillis() < deadline) {
                        if (sessionToken.get() != stoppingToken) return@Thread
                        runCatching { Thread.sleep(40) }
                    }
                }
                if (sessionToken.get() == stoppingToken && !isRecordingActive.get()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    } else {
                        @Suppress("DEPRECATION")
                        runCatching { stopForeground(true) }
                    }
                    stopSelf()
                }
            } finally {
                if (sessionToken.get() == stoppingToken && !isRecordingActive.get()) {
                    releaseRecordingWakeLock()
                }
            }
        }, "vd-shutdown").start()
    }

    private fun newClientId(): String =
        "vd_${UUID.randomUUID().toString().replace("-", "").take(16)}"

    private fun pulseVibrate(count: Int) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            val pattern = if (count <= 1) longArrayOf(0, 80) else longArrayOf(0, 65, 85, 65)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_ALARM)
                    .build()
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1), attrs)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(pattern, -1)
            }
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.deleteNotificationChannel("halna_vd_recording") }
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "声记录音状态（静音）",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "静音显示录音状态，划掉后台即自动停止"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(subtitle: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RecordingForegroundService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_VIBRATE, true)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val splitIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, RecordingForegroundService::class.java).apply {
                action = ACTION_SPLIT_NOW
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_mic)
            .setContentTitle("声记正在加密录音")
            .setContentText(subtitle)
            .setSilent(true)
            .setShowWhen(false)
            .setLocalOnly(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .setContentIntent(openIntent)
            .addAction(0, "分段保存", splitIntent)
            .addAction(0, "停止录音", stopIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "com.halna.voicediary.action.START"
        const val ACTION_STOP = "com.halna.voicediary.action.STOP"
        const val ACTION_TOGGLE = "com.halna.voicediary.action.TOGGLE"
        const val ACTION_RESUME_AFTER_KILL = "com.halna.voicediary.action.RESUME_AFTER_KILL"
        const val ACTION_SPLIT_NOW = "com.halna.voicediary.action.SPLIT_NOW"
        const val ACTION_CAPTURE_DICTATION = "com.halna.voicediary.action.CAPTURE_DICTATION"
        const val ACTION_SYNC_CONFIG = "com.halna.voicediary.action.SYNC_CONFIG"
        const val ACTION_MIC_SILENCE_STATE = "com.halna.voicediary.action.MIC_SILENCE_STATE"
        const val ACTION_REQUEST_MIC_STATE = "com.halna.voicediary.action.REQUEST_MIC_STATE"

        const val EXTRA_VIBRATE = "extra_vibrate"
        const val EXTRA_TRIGGER_SOURCE = "extra_trigger_source"
        const val EXTRA_RECORDING = "extra_recording"
        const val EXTRA_SILENCED = "extra_silenced"
        const val EXTRA_CAPTURE_DICTATION = "extra_capture_dictation"
        const val EXTRA_TIMESTAMP_MS = "extra_timestamp_ms"
        const val EXTRA_DICTATION_TEXT = "extra_dictation_text"
        const val EXTRA_SOURCE_PACKAGE = "extra_source_package"
        const val EXTRA_STARTED_MS = "extra_started_ms"
        const val EXTRA_ENDED_MS = "extra_ended_ms"

        private const val CHANNEL_ID = "halna_vd_recording_min"
        private const val NOTIFICATION_ID = 8765

        private const val SAMPLE_RATE = 16000
        private const val FG_FRAME_SAMPLES = 320                  // 20ms @ 16kHz (foreground waveform)
        private const val BG_FRAME_SAMPLES = 3200                 // 200ms @ 16kHz (10x fewer CPU wakeups in background)
        private const val PCM_WRITE_BUFFER_BYTES = 131072         // 128KB (~4s PCM per flash flush, 8x fewer disk writes)
        private const val OVERLAP_MS = 400                        // 0.4s seamless pre-roll overlap
        private const val OVERLAP_BYTES = SAMPLE_RATE * 2 * OVERLAP_MS / 1000 // 12,800 bytes

        private const val MIN_DURATION_MS = 1200L
        private const val VAD_RMS_RAW = 260.0
        private const val VAD_RMS_STANDARD = 420.0
        private const val VAD_RMS_STRONG = 620.0
        private const val MIN_SPEECH_TICKS = 6                    // 100ms ticks
        private const val PAUSE_SPLIT_MIN_SPEECH_TICKS = 25       // ~2.5s of confirmed speech
        private const val PAUSE_SPLIT_SILENCE_TICKS = 110         // ~11.0s of trailing silence

        fun start(context: Context, vibrate: Boolean = false) {
            val intent = Intent(context, RecordingForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_VIBRATE, vibrate)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context, vibrate: Boolean = false) {
            val intent = Intent(context, RecordingForegroundService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_VIBRATE, vibrate)
            }
            runCatching { context.startService(intent) }
        }

        private const val TOGGLE_DEBOUNCE_MS = 1_200L
        private val lastToggleHandledElapsedMs = AtomicLong(0L)

        fun toggle(context: Context, vibrate: Boolean = true, source: String = "app") {
            val intent = Intent(context, RecordingForegroundService::class.java).apply {
                action = ACTION_TOGGLE
                putExtra(EXTRA_VIBRATE, vibrate)
                putExtra(EXTRA_TRIGGER_SOURCE, source)
            }
            if (RecordingStateHolder.state.value.isRecording) {
                runCatching { context.startService(intent) }
            } else {
                runCatching { ContextCompat.startForegroundService(context, intent) }
            }
        }

        fun splitNow(context: Context) {
            val intent = Intent(context, RecordingForegroundService::class.java).apply {
                action = ACTION_SPLIT_NOW
            }
            runCatching { context.startService(intent) }
        }

        fun submitDictation(
            context: Context,
            text: String,
            sourcePackage: String,
            startedMs: Long,
            endedMs: Long
        ) {
            val intent = Intent(context, RecordingForegroundService::class.java).apply {
                action = ACTION_CAPTURE_DICTATION
                putExtra(EXTRA_DICTATION_TEXT, text)
                putExtra(EXTRA_SOURCE_PACKAGE, sourcePackage)
                putExtra(EXTRA_STARTED_MS, startedMs)
                putExtra(EXTRA_ENDED_MS, endedMs)
            }
            runCatching { context.startService(intent) }
        }

        fun syncConfig(context: Context) {
            val intent = Intent(context, RecordingForegroundService::class.java).apply {
                action = ACTION_SYNC_CONFIG
            }
            runCatching { context.startService(intent) }
        }
    }
}
