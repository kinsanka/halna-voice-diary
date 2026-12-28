package com.halna.voicediary.recording

import android.Manifest
import androidx.health.connect.client.records.Record
import com.halna.voicediary.data.AppDebugLog
import kotlinx.coroutines.CancellationException
import kotlin.reflect.KClass
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.coroutines.resume
import kotlin.math.roundToInt

data class LocalWorkout(
    val type: String,
    val durationMinutes: Int,
    val caloriesKcal: Int? = null,
    val startedAt: String = ""
)

data class LocalHeartRateSample(
    val time: String,
    val bpm: Int
)

data class LocalHeartRate(
    val latestBpm: Int? = null,
    val avgBpm: Int? = null,
    val minBpm: Int? = null,
    val maxBpm: Int? = null,
    val restingBpm: Int? = null,
    val measuredAt: String = "",
    val samples: List<LocalHeartRateSample> = emptyList()
)

data class LocalSleepSession(
    val bedtime: String,
    val wakeTime: String,
    val totalMinutes: Int,
    val deepMinutes: Int? = null,
    val lightMinutes: Int? = null,
    val remMinutes: Int? = null,
    val awakeMinutes: Int? = null
)

data class LocalSleep(
    val totalMinutes: Int,
    val deepMinutes: Int? = null,
    val lightMinutes: Int? = null,
    val remMinutes: Int? = null,
    val awakeMinutes: Int? = null,
    val bedtime: String = "",
    val wakeTime: String = "",
    val sessions: List<LocalSleepSession> = emptyList()
)

data class LocalHealthSnapshot(
    val date: String,
    val steps: Int? = null,
    val distanceKm: Double? = null,
    val activeCaloriesKcal: Int? = null,
    val activeMinutes: Int? = null,
    val workouts: List<LocalWorkout> = emptyList(),
    val heartRate: LocalHeartRate? = null,
    val sleep: LocalSleep? = null,
    val fromHealthConnect: Boolean = false,
    val source: String = "android",
    val originPackage: String = "",
    val lastSyncedAt: String = ""
)

/**
 * Dual-source Android health collector:
 * 1) Android Health Connect (Steps, Distance, ActiveCalories, ExerciseSessions, HeartRate, RestingHR, Sleep)
 * 2) Built-in hardware Sensor.TYPE_STEP_COUNTER fallback (counts daily steps even without Health Connect/watch)
 */
object HealthDataCollector {

    private val SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai")
    private val ISO_FMT: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(SHANGHAI)
    private const val STEP_PREFS = "vd_step_counter_v1"
    private const val ORIGIN_PREFS = "vd_health_origin_v1"
    const val DEFAULT_HEALTH_SOURCE_PACKAGE = "com.heytap.health"

    fun lastKnownOriginPackage(context: Context): String {
        val saved = context.applicationContext
            .getSharedPreferences(ORIGIN_PREFS, Context.MODE_PRIVATE)
            .getString("origin_pkg", "")
            ?.trim()
            .orEmpty()
        return saved.ifBlank { DEFAULT_HEALTH_SOURCE_PACKAGE }
    }

    private fun saveOriginPackage(context: Context, pkg: String) {
        if (pkg.isBlank()) return
        context.applicationContext
            .getSharedPreferences(ORIGIN_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("origin_pkg", pkg)
            .apply()
    }

    val HEALTH_CONNECT_PERMISSIONS: Set<String> = setOf(
        HealthPermission.getReadPermission(StepsRecord::class),
        HealthPermission.getReadPermission(DistanceRecord::class),
        HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class),
        HealthPermission.getReadPermission(ExerciseSessionRecord::class),
        HealthPermission.getReadPermission(HeartRateRecord::class),
        HealthPermission.getReadPermission(RestingHeartRateRecord::class),
        HealthPermission.getReadPermission(SleepSessionRecord::class)
    )

    fun isHealthConnectAvailable(context: Context): Boolean = runCatching {
        HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE
    }.getOrDefault(false)

    fun hasActivityRecognitionPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) ==
            PackageManager.PERMISSION_GRANTED
    }

    suspend fun hasAnyHealthConnectPermission(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (!isHealthConnectAvailable(context)) return@withContext false
        runCatching {
            val client = HealthConnectClient.getOrCreate(context)
            val granted = client.permissionController.getGrantedPermissions()
            granted.any { it in HEALTH_CONNECT_PERMISSIONS }
        }.getOrDefault(false)
    }

    fun openHealthConnectSettings(context: Context) {
        runCatching {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                Intent("android.health.connect.action.HEALTH_HOME_SETTINGS")
            } else {
                Intent("androidx.health.ACTION_HEALTH_CONNECT_SETTINGS")
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    internal fun validSamples(samples: Sequence<HeartRateRecord.Sample>, start: Instant, now: Instant) =
        samples.filter { it.time >= start && it.time <= now && it.beatsPerMinute in 30L..240L }.toList()

    /**
     * Peak-preserving chronological downsampling for intra-day heart-rate series:
     * keeps up to [maxPoints] representative samples while preserving min/max peaks and latest point.
     */
    internal fun downsampleHeartRateSamples(
        samples: List<HeartRateRecord.Sample>,
        maxPoints: Int = 96
    ): List<LocalHeartRateSample> {
        if (samples.isEmpty()) return emptyList()
        val sorted = samples.sortedBy { it.time }
        if (sorted.size <= maxPoints) {
            return sorted.map { LocalHeartRateSample(ISO_FMT.format(it.time), it.beatsPerMinute.toInt()) }
        }
        val bucketCount = (maxPoints / 2).coerceAtLeast(1)
        val bucketSize = (sorted.size + bucketCount - 1) / bucketCount
        val picked = LinkedHashSet<HeartRateRecord.Sample>()
        picked.add(sorted.first())
        var idx = 0
        while (idx < sorted.size) {
            val end = (idx + bucketSize).coerceAtMost(sorted.size)
            val slice = sorted.subList(idx, end)
            slice.minByOrNull { it.beatsPerMinute }?.let { picked.add(it) }
            slice.maxByOrNull { it.beatsPerMinute }?.let { picked.add(it) }
            idx = end
        }
        picked.add(sorted.last())
        return picked
            .sortedBy { it.time }
            .takeLast(maxPoints)
            .map { LocalHeartRateSample(ISO_FMT.format(it.time), it.beatsPerMinute.toInt()) }
    }

    private suspend fun readGroup(label: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppDebugLog.w("LIFE", "Health Connect $label 读取失败 · ${e.javaClass.simpleName}")
        }
    }

    private suspend fun <T : Record> HealthConnectClient.readAll(type: KClass<T>, range: TimeRangeFilter): List<T> {
        val records = mutableListOf<T>()
        var token: String? = null
        do {
            val page = readRecords(ReadRecordsRequest(type, timeRangeFilter = range, pageToken = token))
            records.addAll(page.records)
            token = page.pageToken
        } while (token != null)
        return records
    }

    suspend fun collectToday(context: Context): LocalHealthSnapshot? = withContext(Dispatchers.IO) {
        val today = LocalDate.now(SHANGHAI)
        val todayIso = today.toString()
        val startOfDay = today.atStartOfDay(SHANGHAI).toInstant()
        val nowInstant = Instant.now()

        var hcSteps: Int? = null
        var hcDistanceKm: Double? = null
        var hcCalories: Int? = null
        var hcActiveMinutes: Int? = null
        var workouts: List<LocalWorkout> = emptyList()
        var heartRate: LocalHeartRate? = null
        var sleep: LocalSleep? = null
        var usedHealthConnect = false
        var latestOriginPkg = ""
        var latestModified: Instant? = null

        fun noteRecordMeta(record: Record) {
            val pkg = runCatching { record.metadata.dataOrigin.packageName }.getOrDefault("").trim()
            val mod = runCatching { record.metadata.lastModifiedTime }.getOrNull()
            if (mod != null && (latestModified == null || mod.isAfter(latestModified))) {
                latestModified = mod
                if (pkg.isNotBlank()) latestOriginPkg = pkg
            } else if (latestOriginPkg.isBlank() && pkg.isNotBlank()) {
                latestOriginPkg = pkg
            }
        }

        if (isHealthConnectAvailable(context)) {
            readGroup("连接") {
                val client = HealthConnectClient.getOrCreate(context)
                val granted = client.permissionController.getGrantedPermissions()
                val dayRange = TimeRangeFilter.between(startOfDay, nowInstant)

                // 1) Steps / Distance / Active Calories aggregate
                val metrics = buildSet {
                    if (HealthPermission.getReadPermission(StepsRecord::class) in granted) add(StepsRecord.COUNT_TOTAL)
                    if (HealthPermission.getReadPermission(DistanceRecord::class) in granted) add(DistanceRecord.DISTANCE_TOTAL)
                    if (HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class) in granted) {
                        add(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL)
                    }
                }
                if (metrics.isNotEmpty()) readGroup("运动汇总") {
                    usedHealthConnect = true
                    val agg = client.aggregate(AggregateRequest(metrics = metrics, timeRangeFilter = dayRange))
                    agg[StepsRecord.COUNT_TOTAL]?.let { hcSteps = it.toInt().coerceAtLeast(0) }
                    agg[DistanceRecord.DISTANCE_TOTAL]?.let {
                        hcDistanceKm = ((it.inKilometers * 10.0).roundToInt() / 10.0).coerceAtLeast(0.0)
                    }
                    agg[ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL]?.let {
                        hcCalories = it.inKilocalories.roundToInt().coerceAtLeast(0)
                    }
                }

                // 2) Exercise sessions today
                if (HealthPermission.getReadPermission(ExerciseSessionRecord::class) in granted) readGroup("锻炼") {
                    usedHealthConnect = true
                    val resp = client.readRecords(ReadRecordsRequest(ExerciseSessionRecord::class, timeRangeFilter = dayRange))
                    val parsed = resp.records.mapNotNull { rec ->
                        val mins = Duration.between(rec.startTime, rec.endTime).toMinutes().toInt()
                        if (mins <= 0) null else LocalWorkout(
                            type = rec.title?.takeIf { it.isNotBlank() } ?: exerciseTypeLabel(rec.exerciseType),
                            durationMinutes = mins,
                            startedAt = ISO_FMT.format(rec.startTime)
                        )
                    }
                    workouts = parsed
                    if (parsed.isNotEmpty()) {
                        hcActiveMinutes = parsed.sumOf { it.durationMinutes }
                    }
                }

                // 3) Heart rate + resting heart rate today
                var latestBpm: Int? = null
                var avgBpm: Int? = null
                var minBpm: Int? = null
                var maxBpm: Int? = null
                var restingBpm: Int? = null
                var measuredAt = ""
                var hrSeries: List<LocalHeartRateSample> = emptyList()

                if (HealthPermission.getReadPermission(HeartRateRecord::class) in granted) readGroup("心率") {
                    usedHealthConnect = true
                    val hrRecords = client.readAll(HeartRateRecord::class, dayRange)
                    hrRecords.forEach(::noteRecordMeta)
                    val samples = validSamples(hrRecords
                        .asSequence().flatMap { it.samples.asSequence() }, startOfDay, nowInstant)
                    val latest = samples.maxByOrNull { it.time }
                    if (latest != null) {
                        val values = samples.map { it.beatsPerMinute.toInt() }
                        latestBpm = latest.beatsPerMinute.toInt()
                        minBpm = values.min()
                        maxBpm = values.max()
                        avgBpm = values.average().roundToInt()
                        measuredAt = ISO_FMT.format(latest.time)
                        hrSeries = downsampleHeartRateSamples(samples)
                    }
                }
                if (HealthPermission.getReadPermission(RestingHeartRateRecord::class) in granted) readGroup("静息心率") {
                    usedHealthConnect = true
                    val rStart = startOfDay.minus(Duration.ofHours(24))
                    val restRecords = client.readAll(RestingHeartRateRecord::class, TimeRangeFilter.between(rStart, nowInstant))
                    restRecords.forEach(::noteRecordMeta)
                    val lastRest = restRecords
                        .filter { it.time <= nowInstant }.maxByOrNull { it.time }
                    if (lastRest != null) {
                        restingBpm = lastRest.beatsPerMinute.toInt()
                    }
                }
                if (latestBpm != null || restingBpm != null) {
                    heartRate = LocalHeartRate(
                        latestBpm = latestBpm,
                        avgBpm = avgBpm,
                        minBpm = minBpm,
                        maxBpm = maxBpm,
                        restingBpm = restingBpm,
                        measuredAt = measuredAt,
                        samples = hrSeries
                    )
                }

                // 4) Last night's sleep (sessions ending between yesterday 18:00 and now)
                if (HealthPermission.getReadPermission(SleepSessionRecord::class) in granted) readGroup("睡眠") {
                    usedHealthConnect = true
                    val sleepWindowStart = today.minusDays(1).atTime(18, 0).atZone(SHANGHAI).toInstant()
                    val nightSessions = client.readAll(SleepSessionRecord::class, TimeRangeFilter.between(sleepWindowStart, nowInstant))
                        .filter { it.endTime > startOfDay.minus(Duration.ofHours(2)) && it.endTime <= nowInstant }
                        .sortedBy { it.startTime }
                    nightSessions.forEach(::noteRecordMeta)
                    if (nightSessions.isNotEmpty()) {
                        var totalMin = 0
                        var deepMin = 0
                        var lightMin = 0
                        var remMin = 0
                        var awakeMin = 0
                        var hasStages = false
                        val earliestBed = nightSessions.minOf { it.startTime }
                        val latestWake = nightSessions.maxOf { it.endTime }
                        val sessionList = mutableListOf<LocalSleepSession>()

                        for (sess in nightSessions) {
                            var sTotal = 0
                            var sDeep = 0
                            var sLight = 0
                            var sRem = 0
                            var sAwake = 0
                            var sHasStages = false
                            if (sess.stages.isNotEmpty()) {
                                hasStages = true
                                sHasStages = true
                                for (st in sess.stages) {
                                    val m = Duration.between(st.startTime, st.endTime).toMinutes().toInt().coerceAtLeast(0)
                                    when (st.stage) {
                                        SleepSessionRecord.STAGE_TYPE_DEEP -> { deepMin += m; totalMin += m; sDeep += m; sTotal += m }
                                        SleepSessionRecord.STAGE_TYPE_LIGHT -> { lightMin += m; totalMin += m; sLight += m; sTotal += m }
                                        SleepSessionRecord.STAGE_TYPE_REM -> { remMin += m; totalMin += m; sRem += m; sTotal += m }
                                        SleepSessionRecord.STAGE_TYPE_SLEEPING -> { totalMin += m; sTotal += m }
                                        SleepSessionRecord.STAGE_TYPE_AWAKE,
                                        SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> { awakeMin += m; sAwake += m }
                                    }
                                }
                            } else {
                                sTotal = Duration.between(sess.startTime, sess.endTime).toMinutes().toInt().coerceAtLeast(0)
                                totalMin += sTotal
                            }
                            if (sTotal > 0) {
                                sessionList.add(
                                    LocalSleepSession(
                                        bedtime = ISO_FMT.format(sess.startTime),
                                        wakeTime = ISO_FMT.format(sess.endTime),
                                        totalMinutes = sTotal,
                                        deepMinutes = if (sHasStages && sDeep > 0) sDeep else null,
                                        lightMinutes = if (sHasStages && sLight > 0) sLight else null,
                                        remMinutes = if (sHasStages && sRem > 0) sRem else null,
                                        awakeMinutes = if (sHasStages && sAwake > 0) sAwake else null
                                    )
                                )
                            }
                        }
                        if (totalMin > 0) {
                            sleep = LocalSleep(
                                totalMinutes = totalMin,
                                deepMinutes = if (hasStages && deepMin > 0) deepMin else null,
                                lightMinutes = if (hasStages && lightMin > 0) lightMin else null,
                                remMinutes = if (hasStages && remMin > 0) remMin else null,
                                awakeMinutes = if (hasStages && awakeMin > 0) awakeMin else null,
                                bedtime = ISO_FMT.format(earliestBed),
                                wakeTime = ISO_FMT.format(latestWake),
                                sessions = sessionList
                            )
                        }
                    }
                }
            }
        }

        // Fallback: built-in hardware step counter when Health Connect didn't provide steps
        var finalSteps = hcSteps
        var finalDistanceKm = hcDistanceKm
        var sourceLabel = if (usedHealthConnect) "health_connect" else "step_sensor"
        if (finalSteps == null) {
            val sensorSteps = readDailyHardwareSteps(context, todayIso)
            if (sensorSteps != null) {
                finalSteps = sensorSteps
                if (finalDistanceKm == null && sensorSteps > 0) {
                    finalDistanceKm = ((sensorSteps * 0.00072) * 10.0).roundToInt() / 10.0
                }
                sourceLabel = if (usedHealthConnect) "health_connect+sensor" else "step_sensor"
            }
        }

        if (finalSteps == null && workouts.isEmpty() && heartRate == null && sleep == null && hcCalories == null) {
            return@withContext null
        }

        if (latestOriginPkg.isNotBlank()) {
            saveOriginPackage(context, latestOriginPkg)
        }

        LocalHealthSnapshot(
            date = todayIso,
            steps = finalSteps,
            distanceKm = finalDistanceKm,
            activeCaloriesKcal = hcCalories,
            activeMinutes = hcActiveMinutes,
            workouts = workouts,
            heartRate = heartRate,
            sleep = sleep,
            fromHealthConnect = usedHealthConnect && hcSteps != null,
            source = sourceLabel,
            originPackage = latestOriginPkg,
            lastSyncedAt = latestModified?.let { ISO_FMT.format(it) }.orEmpty()
        )
    }

    private suspend fun readDailyHardwareSteps(context: Context, todayIso: String): Int? {
        if (!hasActivityRecognitionPermission(context)) return null
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return null
        val sensor = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return null

        val rawCounter = withTimeoutOrNull(1800L) {
            suspendCancellableCoroutine<Float?> { cont ->
                val listener = object : SensorEventListener {
                    override fun onSensorChanged(event: SensorEvent?) {
                        val v = event?.values?.firstOrNull()
                        sm.unregisterListener(this)
                        if (cont.isActive) cont.resume(v)
                    }
                    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                }
                cont.invokeOnCancellation { sm.unregisterListener(listener) }
                val ok = sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
                if (!ok && cont.isActive) {
                    sm.unregisterListener(listener)
                    cont.resume(null)
                }
            }
        } ?: return null

        val totalSinceBoot = rawCounter.toLong().coerceAtLeast(0L)
        val prefs = context.applicationContext.getSharedPreferences(STEP_PREFS, Context.MODE_PRIVATE)
        val savedDate = prefs.getString("date", "")
        var baseline = prefs.getLong("baseline", -1L)
        var carry = prefs.getLong("carry", 0L)

        if (savedDate != todayIso || baseline < 0L) {
            baseline = totalSinceBoot
            carry = 0L
            prefs.edit()
                .putString("date", todayIso)
                .putLong("baseline", baseline)
                .putLong("carry", carry)
                .putLong("last_raw", totalSinceBoot)
                .apply()
            return 0
        }

        val lastRaw = prefs.getLong("last_raw", baseline)
        if (totalSinceBoot < lastRaw) {
            // Device rebooted today: carry prior delta and reset baseline to 0
            carry += (lastRaw - baseline).coerceAtLeast(0L)
            baseline = 0L
        }
        val todaySteps = (carry + (totalSinceBoot - baseline).coerceAtLeast(0L)).toInt()
        prefs.edit()
            .putLong("baseline", baseline)
            .putLong("carry", carry)
            .putLong("last_raw", totalSinceBoot)
            .apply()
        return todaySteps
    }

    private fun exerciseTypeLabel(type: Int): String = when (type) {
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING,
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "跑步"
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "步行/快走"
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "徒步/爬山"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING,
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> "骑行"
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL,
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER -> "游泳"
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING,
        ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING -> "力量训练"
        ExerciseSessionRecord.EXERCISE_TYPE_YOGA -> "瑜伽"
        ExerciseSessionRecord.EXERCISE_TYPE_BADMINTON -> "羽毛球"
        ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL -> "篮球"
        ExerciseSessionRecord.EXERCISE_TYPE_TABLE_TENNIS -> "乒乓球"
        ExerciseSessionRecord.EXERCISE_TYPE_TENNIS -> "网球"
        ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AMERICAN,
        ExerciseSessionRecord.EXERCISE_TYPE_SOCCER -> "足球"
        ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS -> "徒手训练"
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING -> "爬楼"
        else -> "运动锻炼"
    }
}
