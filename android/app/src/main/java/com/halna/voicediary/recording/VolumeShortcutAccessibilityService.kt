package com.halna.voicediary.recording

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Lightweight AccessibilityService running in its own `:shortcut` process.
 *
 * Functions:
 * 1) Volume Up + Volume Down shortcut (system 3s hold or simultaneous press) to toggle recording.
 * 2) Privacy-safe voice-input dictation capture: ONLY while RecordingForegroundService is actively
 *    recording AND Android silences its background mic (isClientSilenced == true + brief commit window),
 *    captures newly inserted dictated text (strictly excluding password fields) and forwards it to
 *    RecordingForegroundService so voice-input speech is never lost from Voice Diary.
 */
class VolumeShortcutAccessibilityService : AccessibilityService() {

    private var volUpDownAt: Long = 0L
    private var volDownDownAt: Long = 0L
    private var lastTriggerAt: Long = 0L
    private var toggledOnByConnect: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var tracker: DictationCaptureTracker
    private var micStateReceiverRegistered = false

    private val idleFlushRunnable = Runnable {
        if (!::tracker.isInitialized) return@Runnable
        val captured = tracker.flushIfIdle(System.currentTimeMillis())
        if (captured != null) {
            forwardCapturedDictation(captured)
        } else if (tracker.hasPending()) {
            scheduleIdleFlush()
        }
    }

    private val micStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != RecordingForegroundService.ACTION_MIC_SILENCE_STATE) return
            if (!::tracker.isInitialized) return
            val recording = intent.getBooleanExtra(RecordingForegroundService.EXTRA_RECORDING, false)
            val silenced = intent.getBooleanExtra(RecordingForegroundService.EXTRA_SILENCED, false)
            val enabled = intent.getBooleanExtra(RecordingForegroundService.EXTRA_CAPTURE_DICTATION, true)
            val nowMs = intent.getLongExtra(RecordingForegroundService.EXTRA_TIMESTAMP_MS, System.currentTimeMillis())
            val flushed = tracker.updateMicState(recording, silenced, enabled, nowMs)
            if (flushed != null) {
                forwardCapturedDictation(flushed)
            }
            if (!silenced && tracker.hasPending()) {
                scheduleIdleFlush()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        tracker = DictationCaptureTracker(selfPackage = packageName)
        registerMicStateReceiver()
        KeepAliveService.start(applicationContext)
        RecordingForegroundService.syncConfig(applicationContext)

        val now = System.currentTimeMillis()
        if (now - lastTriggerAt > 1500L) {
            lastTriggerAt = now
            toggledOnByConnect = true
            RecordingForegroundService.start(applicationContext, vibrate = true)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        mainHandler.removeCallbacks(idleFlushRunnable)
        if (::tracker.isInitialized) {
            tracker.flushPending(System.currentTimeMillis())?.let { forwardCapturedDictation(it) }
        }
        unregisterMicStateReceiver()
        // When user toggles OFF via the system 3s Volume+ & Volume- shortcut, cleanly stop recording
        if (toggledOnByConnect) {
            toggledOnByConnect = false
            RecordingForegroundService.stop(applicationContext, vibrate = true)
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(idleFlushRunnable)
        unregisterMicStateReceiver()
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return false
        }
        val now = System.currentTimeMillis()
        if (event.action == KeyEvent.ACTION_DOWN) {
            // Ignore OS auto-repeat events while holding a volume key so timestamps stay accurate
            if (event.repeatCount > 0) return false
            if (code == KeyEvent.KEYCODE_VOLUME_UP) volUpDownAt = now
            if (code == KeyEvent.KEYCODE_VOLUME_DOWN) volDownDownAt = now
            if (volUpDownAt > 0 && volDownDownAt > 0 && kotlin.math.abs(volUpDownAt - volDownDownAt) <= 500L) {
                if (now - lastTriggerAt > 600L) {
                    lastTriggerAt = now
                    volUpDownAt = 0L
                    volDownDownAt = 0L
                    RecordingForegroundService.toggle(applicationContext, vibrate = true)
                    return true
                }
            }
        } else if (event.action == KeyEvent.ACTION_UP) {
            if (code == KeyEvent.KEYCODE_VOLUME_UP) volUpDownAt = 0L
            if (code == KeyEvent.KEYCODE_VOLUME_DOWN) volDownDownAt = 0L
        }
        return false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::tracker.isInitialized) return
        val nowMs = System.currentTimeMillis()
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                // Fast-path exit: do nothing when not in a mic-silence dictation window and no burst pending
                if (!tracker.hasPending() && !tracker.isCaptureWindowOpen(nowMs)) return

                val isPwd = event.isPassword || runCatching {
                    val src = event.source
                    val pwd = src?.isPassword == true
                    @Suppress("DEPRECATION")
                    src?.recycle()
                    pwd
                }.getOrDefault(false)

                val pkg = event.packageName?.toString().orEmpty()
                val before = event.beforeText?.toString().orEmpty()
                val after = event.text?.joinToString("")?.toString().orEmpty()
                val flushed = tracker.onTextChanged(
                    sourcePackage = pkg,
                    beforeText = before,
                    afterText = after,
                    isPassword = isPwd,
                    nowMs = nowMs
                )
                if (flushed != null) {
                    forwardCapturedDictation(flushed)
                }
                if (tracker.hasPending()) {
                    scheduleIdleFlush()
                }
            }
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                if (tracker.hasPending()) {
                    tracker.onFocusChanged(nowMs)?.let { forwardCapturedDictation(it) }
                }
            }
        }
    }

    override fun onInterrupt() = Unit

    private fun scheduleIdleFlush() {
        mainHandler.removeCallbacks(idleFlushRunnable)
        mainHandler.postDelayed(idleFlushRunnable, 1_900L)
    }

    private fun forwardCapturedDictation(captured: DictationCaptureTracker.CapturedDictation) {
        RecordingForegroundService.submitDictation(
            context = applicationContext,
            text = captured.text,
            sourcePackage = captured.sourcePackage,
            startedMs = captured.startedMs,
            endedMs = captured.endedMs
        )
    }

    private fun registerMicStateReceiver() {
        if (micStateReceiverRegistered) return
        val filter = IntentFilter(RecordingForegroundService.ACTION_MIC_SILENCE_STATE)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(micStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(micStateReceiver, filter)
            }
            micStateReceiverRegistered = true
        }
    }

    private fun unregisterMicStateReceiver() {
        if (!micStateReceiverRegistered) return
        micStateReceiverRegistered = false
        runCatching { unregisterReceiver(micStateReceiver) }
    }
}
