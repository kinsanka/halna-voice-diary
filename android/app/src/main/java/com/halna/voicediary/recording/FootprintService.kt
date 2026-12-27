package com.halna.voicediary.recording

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import com.halna.voicediary.R
import com.halna.voicediary.VoiceDiaryApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class FootprintTracking(val enabled: Boolean = false, val detail: String = "")

/** Started from the visible footprint card only. No boot receiver, alarm or wake lock. */
class FootprintService : Service(), LocationListenerCompat {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val locations by lazy { getSystemService(LocationManager::class.java)!! }
    private val sensors by lazy { getSystemService(SensorManager::class.java) }
    private val motion by lazy { sensors?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java)!! }
    private val cadence = FootprintCadence()
    private var anchor: Location? = null
    private var active = false
    private var lastResult = "等待首次定位"
    private val trigger = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent) {
            scope.launch {
                if (!active || cadence.mode == FootprintCadence.Mode.MOVING) return@launch
                cadence.movement()
                subscribe()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != START) {
            stopTracking("")
        } else if (!active) {
            try {
                notifications.createNotificationChannel(
                    NotificationChannel(CHANNEL, "自动采集足迹", NotificationManager.IMPORTANCE_LOW)
                )
                ServiceCompat.startForeground(this, ID, notification(),
                    if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
                active = true
                subscribe()
            } catch (_: Exception) {
                stopTracking("无法启动，请检查定位权限和系统定位开关")
            }
        }
        return START_NOT_STICKY
    }

    private fun notification() = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_footprint_location)
        .setContentTitle("声记正在自动采集足迹")
        .setContentText("每 ${cadence.mode.minutes} 分钟定位一次并同步到已配对服务器")
        .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
        .addAction(0, "停止采集", PendingIntent.getService(this, ID,
            Intent(this, FootprintService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        .build()

    private fun showStatus() {
        if (!active) return
        val mode = cadence.mode
        _state.value = FootprintTracking(true, "${mode.label} · 每 ${mode.minutes} 分钟 · $lastResult")
    }

    @SuppressLint("MissingPermission")
    private fun subscribe() {
        val provider = listOf("fused", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .firstOrNull { runCatching { locations.isProviderEnabled(it) }.getOrDefault(false) }
        if (provider == null || !LocationCollector.hasLocationPermission(this)) {
            stopTracking("请开启系统定位并允许声记使用位置")
            return
        }
        try {
            val interval = cadence.mode.minutes * 60_000L
            val request = LocationRequestCompat.Builder(interval)
                .setMinUpdateIntervalMillis(interval)
                .setQuality(LocationRequestCompat.QUALITY_BALANCED_POWER_ACCURACY).build()
            LocationManagerCompat.removeUpdates(locations, this)
            LocationManagerCompat.requestLocationUpdates(locations, provider, request,
                ContextCompat.getMainExecutor(this), this)
            motion?.let {
                sensors?.cancelTriggerSensor(trigger, it)
                if (cadence.mode != FootprintCadence.Mode.MOVING) {
                    runCatching { sensors?.requestTriggerSensor(trigger, it) }
                }
            }
            notifications.notify(ID, notification())
            showStatus()
        } catch (_: Exception) {
            stopTracking("定位暂不可用，请检查权限后重新开启")
        }
    }

    override fun onProviderDisabled(provider: String) {
        if (active) subscribe()
    }

    override fun onLocationChanged(location: Location) {
        if (!active || !LocationCollector.recentFix(location.time, System.currentTimeMillis())) return
        val now = SystemClock.elapsedRealtime()
        if (!cadence.due(now)) return
        val old = cadence.mode
        val base = anchor
        if (cadence.sample(now, base?.distanceTo(location) ?: 0f,
                (base?.accuracy ?: 0f) + location.accuracy, location.speed)) {
            anchor = Location(location)
        }
        if (old != cadence.mode) subscribe()
        if (!active) return
        val repo = (application as VoiceDiaryApp).repository
        scope.launch {
            lastResult = try {
                val ping = repo.saveAutomaticFootprint(location)
                "已同步 ${ping.recordedAt.substring(11, 16)}"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "本次同步失败"
            }
            showStatus()
        }
    }

    private fun stopTracking(message: String) {
        active = false
        _state.value = FootprintTracking(detail = message)
        stopSelf()
    }

    override fun onDestroy() {
        if (active) _state.value = FootprintTracking()
        active = false
        scope.cancel()
        runCatching { LocationManagerCompat.removeUpdates(locations, this) }
        runCatching { motion?.let { sensors?.cancelTriggerSensor(trigger, it) } }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "voice_diary_footprints"
        private const val ID = 8771
        private const val START = "footprints.start"
        private const val STOP = "footprints.stop"
        private val _state = MutableStateFlow(FootprintTracking())
        val state = _state.asStateFlow()

        fun setEnabled(context: Context, enabled: Boolean) {
            val intent = Intent(context, FootprintService::class.java)
            if (!enabled) {
                context.stopService(intent)
                _state.value = FootprintTracking()
                return
            }
            if (!(context.applicationContext as VoiceDiaryApp).repository.prefs.isServerConfigured()) {
                _state.value = FootprintTracking(detail = "请先配对服务器")
                return
            }
            runCatching { ContextCompat.startForegroundService(context, intent.setAction(START)) }
                .onFailure { _state.value = FootprintTracking(detail = "启动失败，请在应用内重试") }
        }
    }
}
