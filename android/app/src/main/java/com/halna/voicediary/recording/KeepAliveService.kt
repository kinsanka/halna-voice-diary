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
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.halna.voicediary.MainActivity
import com.halna.voicediary.R
import com.halna.voicediary.VoiceDiaryApp
import com.halna.voicediary.data.AppDebugLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Keeps the shortcut available. Remote refresh is separately opt-in. */
class KeepAliveService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var agentJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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

        val notif = buildNotification((application as VoiceDiaryApp).repository.prefs.agentConnection.value != 0L)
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
        observeAgentRequests()
        FootprintService.restoreIfNeeded(this)
        return START_STICKY
    }

    private fun observeAgentRequests() {
        if (agentJob?.isActive == true) return
        val app = application as VoiceDiaryApp
        if (!app.hasRepository()) return
        val prefs = app.repository.prefs
        agentJob = scope.launch {
            prefs.agentConnection.collectLatest { generation ->
                val active = generation != 0L
                val nm = getSystemService(NotificationManager::class.java)
                runCatching { nm?.notify(NOTIFICATION_ID, buildNotification(active)) }
                if (!active) return@collectLatest
                var retryMs = 15_000L
                while (isActive && prefs.agentConnection.value == generation) {
                    try {
                        val ticket = app.repository.api.waitForAgentRefresh()
                        retryMs = 15_000L
                        if (ticket.isEmpty()) {
                            delay(1_000L)
                            continue
                        }
                        if (prefs.agentConnection.value != generation) break
                        AppDebugLog.i("LIFE", "收到已配对 Agent 的刷新请求")
                        val result = app.repository.refreshForAgent()
                        if (prefs.agentConnection.value == generation) {
                            app.repository.api.finishAgentRefresh(ticket, result)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppDebugLog.w("LIFE", "Agent 刷新连接暂不可用，稍后重试")
                        delay(retryMs)
                        retryMs = (retryMs * 2).coerceAtMost(300_000L)
                    }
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

    private fun buildNotification(agent: Boolean = false): Notification {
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
            .setContentText(if (agent) "音量键待命 · 已允许 Agent 请求状态刷新" else "音量键快捷录音已就绪")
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
            context.stopService(Intent(context, KeepAliveService::class.java))
        }
    }
}
