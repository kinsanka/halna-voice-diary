package com.halna.voicediary.recording

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Context
import com.halna.voicediary.data.AppDebugLog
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

data class FootprintTracking(
    val enabled: Boolean = false,
    val detail: String = "",
    val paused: Boolean = false
) {
    fun needsRestart(optedIn: Boolean) = optedIn && (!enabled || paused)

    companion object {
        fun interrupted(optedIn: Boolean, reason: String) =
            if (optedIn) FootprintTracking(true, "暂停 · $reason", paused = true) else FootprintTracking()
    }
}

/** Only restore an explicit opt-in. No boot receiver, alarm or wake lock. */
class FootprintService : Service(), LocationListenerCompat {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val locations by lazy { getSystemService(LocationManager::class.java)!! }
    private val sensors by lazy { getSystemService(SensorManager::class.java) }
    private val motion by lazy { sensors?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java)!! }
    private val cadence = FootprintCadence()
    private var anchor: Location? = null
    private val prefs get() = (application as VoiceDiaryApp).repository.prefs
    private var active = false
    private var paused = false
    private val providerChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (active && (paused || !LocationManagerCompat.isLocationEnabled(locations))) subscribe()
        }
    }
    private var lastResult = "等待首次定位"
    private val trigger = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent) {
            scope.launch {
                if (!active || paused || cadence.mode == FootprintCadence.Mode.MOVING) return@launch
                cadence.movement()
                subscribe()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            prefs.setAutomaticFootprints(false)
            RootWatchdogManager.setFootprintsFlag(this, false)
        }
        if (!prefs.automaticFootprints.value) {
            stopTracking("")
        } else if (!prefs.isServerConfigured() || !LocationCollector.hasLocationPermission(this)) {
            stopTracking("请检查配对和位置权限")
        } else if (!active) {
            try {
                notifications.createNotificationChannel(
                    NotificationChannel(CHANNEL, "自动采集足迹", NotificationManager.IMPORTANCE_LOW)
                )
                ServiceCompat.startForeground(this, ID, notification(),
                    if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
                active = true
                ContextCompat.registerReceiver(this, providerChanges, IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION),
                    ContextCompat.RECEIVER_NOT_EXPORTED)
                AppDebugLog.i("FOOTPRINT", if (intent == null) "系统恢复足迹服务" else "启动足迹服务")
                scope.launch {
                    prefs.automaticFootprints.collect { if (!it && active) stopTracking("") }
                }
                subscribe()
            } catch (e: Exception) {
                AppDebugLog.w("FOOTPRINT", "启动失败 · ${e.javaClass.simpleName}")
                stopTracking("请检查定位权限并重新进入应用")
            }
        } else if (paused) subscribe()
        return if (active) START_STICKY else START_NOT_STICKY
    }

    private fun notification() = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_footprint_location)
        .setContentTitle(if (paused) "足迹采集已暂停" else "声记正在自动采集足迹")
        .setContentText(if (paused) lastResult else "每 ${cadence.mode.minutes} 分钟定位一次并同步到已配对服务器")
        .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
        .addAction(0, "停止采集", PendingIntent.getService(this, ID,
            Intent(this, FootprintService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        .build()

    private fun showStatus() {
        if (!active) return
        val mode = cadence.mode
        _state.value = if (paused) pendingState(lastResult)
            else FootprintTracking(true, "${mode.label} · 每 ${mode.minutes} 分钟 · $lastResult")
    }

    @SuppressLint("MissingPermission")
    private fun subscribe() {
        val provider = if (!LocationManagerCompat.isLocationEnabled(locations)) null else listOf("fused", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .firstOrNull { runCatching { locations.isProviderEnabled(it) }.getOrDefault(false) }
        if (!LocationCollector.hasLocationPermission(this)) {
            stopTracking("请允许声记使用位置")
            return
        }
        if (provider == null) {
            pauseTracking("等待系统定位恢复")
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
            if (paused) {
                AppDebugLog.i("FOOTPRINT", "定位恢复")
                paused = false
                lastResult = "等待定位"
            }
            motion?.let {
                sensors?.cancelTriggerSensor(trigger, it)
                if (cadence.mode != FootprintCadence.Mode.MOVING) {
                    runCatching { sensors?.requestTriggerSensor(trigger, it) }
                }
            }
            notifications.notify(ID, notification())
            showStatus()
        } catch (e: Exception) {
            AppDebugLog.w("FOOTPRINT", "定位订阅失败 · ${e.javaClass.simpleName}")
            pauseTracking("检查系统定位或重新进入应用")
        }
    }

    private fun pauseTracking(reason: String) {
        if (!paused) AppDebugLog.w("FOOTPRINT", reason)
        paused = true
        lastResult = reason
        runCatching { LocationManagerCompat.removeUpdates(locations, this) }
        runCatching { motion?.let { sensors?.cancelTriggerSensor(trigger, it) } }
        showStatus()
        runCatching { notifications.notify(ID, notification()) }
    }

    override fun onProviderDisabled(provider: String) {
        if (active) subscribe()
    }

    override fun onLocationChanged(location: Location) {
        if (!active || paused || !prefs.automaticFootprints.value || !LocationCollector.recentFix(location.time, System.currentTimeMillis())) return
        val now = SystemClock.elapsedRealtime()
        if (!cadence.due(now)) return
        val old = cadence.mode
        val base = anchor
        if (cadence.sample(now, base?.distanceTo(location) ?: 0f,
                (base?.accuracy ?: 0f) + location.accuracy, location.speed)) {
            anchor = Location(location)
        }
        if (old != cadence.mode) subscribe()
        if (!active || paused) return
        val repo = (application as VoiceDiaryApp).repository
        scope.launch {
            val result = try {
                val ping = repo.saveAutomaticFootprint(location)
                "已同步 ${ping.recordedAt.substring(11, 16)}"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "本次同步失败"
            }
            if (!paused) lastResult = result
            showStatus()
        }
    }

    private fun stopTracking(message: String) {
        active = false
        AppDebugLog.i("FOOTPRINT", message.ifEmpty { "停止足迹采集" })
        _state.value = pendingState(message)
        stopSelf()
    }

    private fun pendingState(reason: String) =
        FootprintTracking.interrupted(prefs.automaticFootprints.value, reason)

    override fun onDestroy() {
        runCatching { unregisterReceiver(providerChanges) }
        if (active) {
            AppDebugLog.w("FOOTPRINT", "服务已销毁")
            _state.value = pendingState("等待重新进入应用")
        }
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

        fun restoreIfNeeded(context: Context) {
            val prefs = (context.applicationContext as VoiceDiaryApp).repository.prefs
            if (_state.value.needsRestart(prefs.automaticFootprints.value)) {
                start(context)
            }
        }

        fun setEnabled(context: Context, enabled: Boolean) {
            val prefs = (context.applicationContext as VoiceDiaryApp).repository.prefs
            if (enabled && !prefs.isServerConfigured()) {
                _state.value = FootprintTracking(detail = "请先配对服务器")
                return
            }
            prefs.setAutomaticFootprints(enabled)
            RootWatchdogManager.setFootprintsFlag(context, enabled)
            if (enabled) start(context) else {
                context.stopService(Intent(context, FootprintService::class.java))
                _state.value = FootprintTracking()
            }
        }

        private fun start(context: Context) {
            if (!LocationCollector.hasLocationPermission(context)) {
                _state.value = FootprintTracking.interrupted(true, "请恢复位置权限")
                return
            }
            _state.value = FootprintTracking(true, "正在启动")
            val intent = Intent(context, FootprintService::class.java).setAction(START)
            runCatching { ContextCompat.startForegroundService(context, intent) }.onFailure {
                AppDebugLog.w("FOOTPRINT", "无法启动 · ${it.javaClass.simpleName}")
                _state.value = FootprintTracking.interrupted(true, "请重新进入应用")
            }
        }
    }
}
