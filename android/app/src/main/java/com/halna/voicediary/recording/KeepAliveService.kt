package com.halna.voicediary.recording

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
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.halna.voicediary.MainActivity
import com.halna.voicediary.R
import com.halna.voicediary.VoiceDiaryApp
import com.halna.voicediary.data.AppDebugLog
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Keeps the shortcut available. Periodic telemetry only runs while the screen is on. */
class KeepAliveService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var usagePingJob: Job? = null

    private val zone = ZoneId.of("Asia/Shanghai")
    private var nextDue = SystemClock.elapsedRealtime() + UsageSchedule.INTERVAL_MS
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) usagePingJob?.cancel()
            else startUsagePingLoop()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        ContextCompat.registerReceiver(this, screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onDestroy() {
        usagePingJob?.cancel()
        unregisterReceiver(screenReceiver)
        scope.cancel()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            usagePingJob?.cancel()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            } else {
                @Suppress("DEPRECATION")
                runCatching { stopForeground(true) }
            }
            stopSelf()
            return START_NOT_STICKY
        }

        // If Android auto-restarts this START_STICKY service (intent == null), verify user still wants it
        if (intent == null) {
            val stillEnabled = (application as? VoiceDiaryApp)
                ?.takeIf { it.hasRepository() }
                ?.repository?.prefs?.keepAliveEnabled
                ?: true
            if (!stillEnabled) {
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val notif = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        } catch (e: Exception) {
            AppDebugLog.w("KEEPALIVE", "后台保活前台服务启动受限，已安全退出：${e.message}")
            AppDebugLog.recordProcessDiag("MAIN", "KeepAliveService startForeground failed", e)
            stopSelf()
            return START_NOT_STICKY
        }
        startUsagePingLoop()
        return START_STICKY
    }

    private fun startUsagePingLoop() {
        if (usagePingJob?.isActive == true) return
        usagePingJob = scope.launch {
            val pm = getSystemService(PowerManager::class.java)
            while (isActive && pm?.isInteractive == true) {
                val wait = UsageSchedule.delayMs(LocalTime.now(zone), nextDue - SystemClock.elapsedRealtime())
                if (wait > 0) {
                    delay(wait)
                    continue
                }
                nextDue = SystemClock.elapsedRealtime() + UsageSchedule.INTERVAL_MS
                val app = application as VoiceDiaryApp
                if (app.hasRepository() && app.repository.prefs.isServerConfiguredFlow.value) {
                    app.repository.triggerUsageSync()
                }
            }
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.deleteNotificationChannel("halna_vd_keepalive") }
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "声记后台保活（静音折叠）",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "静默保持音量键快捷键待命，建议在系统通知中关闭流体云展示"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile_mic)
            .setContentTitle("声记待命中")
            .setContentText("音量键快捷录音已就绪")
            .setSilent(true)
            .setShowWhen(false)
            .setLocalOnly(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .setContentIntent(openIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "com.halna.voicediary.keepalive.START"
        const val ACTION_STOP = "com.halna.voicediary.keepalive.STOP"
        private const val CHANNEL_ID = "halna_vd_keepalive_min"
        private const val NOTIFICATION_ID = 8766

        fun start(context: Context) {
            val intent = Intent(context, KeepAliveService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { e ->
                AppDebugLog.w("KEEPALIVE", "启动常驻保活失败：${e.message}")
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, KeepAliveService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
