package com.halna.voicediary.recording

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.halna.voicediary.VoiceDiaryApp
import com.halna.voicediary.data.AppDebugLog

/**
 * Lightweight AccessibilityService running in the main process (same single-process
 * architecture as LiTiaoTiao so system_server keeps the main process alive and auto-revives it).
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

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var tracker: DictationCaptureTracker
    private var micStateReceiverRegistered = false
    private var textEventsSubscribed = true

    private val idleFlushRunnable = Runnable {
        try {
            if (!::tracker.isInitialized) return@Runnable
            val captured = tracker.flushIfIdle(System.currentTimeMillis())
            if (captured != null) {
                forwardCapturedDictation(captured)
            } else if (tracker.hasPending()) {
                scheduleIdleFlush()
            }
        } catch (t: Throwable) {
            AppDebugLog.recordProcessDiag("SHORTCUT", "idleFlushRunnable error", t)
        }
    }

    private val micStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            try {
                if (intent?.action != RecordingForegroundService.ACTION_MIC_SILENCE_STATE) return
                if (!::tracker.isInitialized) return
                val recording = intent.getBooleanExtra(RecordingForegroundService.EXTRA_RECORDING, false)
                val silenced = intent.getBooleanExtra(RecordingForegroundService.EXTRA_SILENCED, false)
                val enabled = intent.getBooleanExtra(RecordingForegroundService.EXTRA_CAPTURE_DICTATION, true)
                val nowMs = intent.getLongExtra(RecordingForegroundService.EXTRA_TIMESTAMP_MS, System.currentTimeMillis())
                updateTextEventSubscription(recording && enabled)
                val flushed = tracker.updateMicState(recording, silenced, enabled, nowMs)
                if (flushed != null) {
                    forwardCapturedDictation(flushed)
                }
                if (!silenced && tracker.hasPending()) {
                    scheduleIdleFlush()
                }
            } catch (t: Throwable) {
                AppDebugLog.recordProcessDiag("SHORTCUT", "micStateReceiver error", t)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        try {
            tracker = DictationCaptureTracker(selfPackage = packageName)
            isServiceBound = true
            RootWatchdogManager.markAccessibilityBound(this, bound = true, pid = Process.myPid())

            val recNow = RecordingStateHolder.state.value.isRecording
            val captureEnabled = (application as? VoiceDiaryApp)
                ?.takeIf { it.hasRepository() }
                ?.repository?.prefs?.captureVoiceInputText
                ?: true
            // Low-wakeup standby (LiTiaoTiao style): only listen to rare TYPE_ANNOUNCEMENT while idle
            // so normal typing never wakes the service, without using eventTypes=0 (which ColorOS dislikes).
            updateTextEventSubscription(recNow && captureEnabled)
            registerMicStateReceiver()
            runCatching {
                val req = Intent(RecordingForegroundService.ACTION_REQUEST_MIC_STATE).apply {
                    setPackage(packageName)
                }
                sendBroadcast(req)
            }
            AppDebugLog.recordProcessDiag("A11Y", "onServiceConnected (pid=${Process.myPid()}, recNow=$recNow)")
        } catch (t: Throwable) {
            AppDebugLog.recordProcessDiag("A11Y", "onServiceConnected error", t)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        try {
            isServiceBound = false
            RootWatchdogManager.markAccessibilityBound(this, bound = false)
            mainHandler.removeCallbacks(idleFlushRunnable)
            if (::tracker.isInitialized) {
                tracker.flushPending(System.currentTimeMillis())?.let { forwardCapturedDictation(it) }
            }
            unregisterMicStateReceiver()
            AppDebugLog.recordProcessDiag("A11Y", "onUnbind")
        } catch (t: Throwable) {
            AppDebugLog.recordProcessDiag("A11Y", "onUnbind error", t)
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        try {
            isServiceBound = false
            RootWatchdogManager.markAccessibilityBound(this, bound = false)
            mainHandler.removeCallbacks(idleFlushRunnable)
            unregisterMicStateReceiver()
            AppDebugLog.recordProcessDiag("A11Y", "onDestroy")
        } catch (t: Throwable) {
            AppDebugLog.recordProcessDiag("A11Y", "onDestroy error", t)
        }
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        return try {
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
                if (volUpDownAt > 0 && volDownDownAt > 0 && kotlin.math.abs(volUpDownAt - volDownDownAt) <= 600L) {
                    if (now - lastTriggerAt > 800L) {
                        lastTriggerAt = now
                        volUpDownAt = 0L
                        volDownDownAt = 0L
                        RootWatchdogManager.markShortcutHandled(applicationContext)
                        RecordingForegroundService.toggle(
                            applicationContext,
                            vibrate = true,
                            source = "a11y"
                        )
                        return true
                    }
                }
            } else if (event.action == KeyEvent.ACTION_UP) {
                if (code == KeyEvent.KEYCODE_VOLUME_UP) volUpDownAt = 0L
                if (code == KeyEvent.KEYCODE_VOLUME_DOWN) volDownDownAt = 0L
            }
            false
        } catch (t: Throwable) {
            AppDebugLog.recordProcessDiag("SHORTCUT", "onKeyEvent error", t)
            false
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            if (event == null || !::tracker.isInitialized) return
            val nowMs = System.currentTimeMillis()
            when (event.eventType) {
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                    // Fast-path exit: do nothing when not in a mic-silence dictation window and no burst pending
                    if (!tracker.hasPending() && !tracker.isCaptureWindowOpen(nowMs)) return

                    val isPwd = event.isPassword || runCatching {
                        val src = event.source
                        val pwd = src?.isPassword == true
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            @Suppress("DEPRECATION")
                            src?.recycle()
                        }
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
        } catch (t: Throwable) {
            AppDebugLog.recordProcessDiag("SHORTCUT", "onAccessibilityEvent error", t)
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

    private fun updateTextEventSubscription(subscribe: Boolean) {
        if (textEventsSubscribed == subscribe) return
        runCatching {
            val info = serviceInfo ?: return
            val desiredEvents = if (subscribe) {
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or AccessibilityEvent.TYPE_VIEW_FOCUSED
            } else {
                // Use ultra-rare TYPE_ANNOUNCEMENT instead of 0 so OEM ROMs never treat the
                // service as inactive while still avoiding typing wakeups during standby.
                AccessibilityEvent.TYPE_ANNOUNCEMENT
            }
            val keyFlag = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            info.eventTypes = desiredEvents
            info.flags = info.flags or keyFlag
            setServiceInfo(info)
            textEventsSubscribed = subscribe
        }.onFailure { t ->
            AppDebugLog.recordProcessDiag("A11Y", "updateTextEventSubscription($subscribe) failed", t)
        }
    }

    companion object {
        @Volatile
        var isServiceBound: Boolean = false
            private set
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
