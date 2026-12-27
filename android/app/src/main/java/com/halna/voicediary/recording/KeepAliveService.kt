package com.halna.voicediary.recording

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.halna.voicediary.MainActivity
import com.halna.voicediary.R
import com.halna.voicediary.VoiceDiaryApp
import com.halna.voicediary.data.AppDebugLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.ZoneId

/**
 * Ultra-lightweight resident foreground service running in the main process.
 * Displays a low-priority silent notification when enabled and triggers lightweight
 * daytime usage-stats sync pings without sharing a process with AccessibilityService.
 */
class KeepAliveService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var usagePingJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onDestroy() {
        usagePingJob?.cancel()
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
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            while (isActive) {
                delay(10 * 60 * 1000L) // every 10 min (daytime + screen-on only; diff-throttled & passive GPS)
                val now = LocalTime.now(ZoneId.of("Asia/Shanghai"))
                val inQuiet = now.hour in 1..6 || (now.hour == 0 && now.minute >= 30) || (now.hour == 7 && now.minute < 30)
                val screenOn = pm?.isInteractive == true
                // Only wake main process & network when screen is actually on during daytime
                if (!inQuiet && screenOn) {
                    val ping = Intent(UsageSyncReceiver.ACTION_SYNC_USAGE).apply {
                        setPackage(packageName)
                    }
                    runCatching { sendBroadcast(ping) }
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
