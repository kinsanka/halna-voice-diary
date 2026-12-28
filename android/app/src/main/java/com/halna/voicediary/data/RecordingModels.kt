package com.halna.voicediary.data

import org.json.JSONArray
import org.json.JSONObject

data class TranscriptSegment(
    val startSec: Double,
    val endSec: Double,
    val speaker: String,
    val text: String
)

data class RecordingEntry(
    val clientId: String,
    val serverId: String? = null,
    val localEncPath: String? = null,
    val startedAt: String,
    val endedAt: String,
    val durationMs: Long,
    val fileSizeBytes: Long = 0L,
    val status: String = STATUS_LOCAL_PENDING,
    val transcript: String = "",
    val summary: String = "",
    val mood: String = "",
    val scene: String = "",
    val speakers: List<String> = emptyList(),
    val segments: List<TranscriptSegment> = emptyList(),
    val diarySynced: Boolean = false,
    val diaryPaths: List<String> = emptyList(),
    val errorMessage: String? = null,
    val createdAtMs: Long = System.currentTimeMillis()
) {
    val displayTitle: String
        get() = when {
            summary.isNotBlank() -> summary
            transcript.isNotBlank() -> transcript.take(28)
            status == STATUS_UPLOADING -> "正在加密上传…"
            status == STATUS_QUEUED || status == STATUS_TRANSCRIBING -> "Captioner 转写中…"
            status == STATUS_PENDING_KEY -> "已加密保存 · 待配置百炼 Key"
            status == STATUS_FAILED -> "转写失败 · 点击重试"
            else -> "本地加密录音"
        }

    companion object {
        const val STATUS_LOCAL_PENDING = "local_pending"
        const val STATUS_UPLOADING = "uploading"
        const val STATUS_QUEUED = "queued"
        const val STATUS_TRANSCRIBING = "transcribing"
        const val STATUS_COMPLETED = "completed"
        const val STATUS_PENDING_KEY = "pending_key"
        const val STATUS_FAILED = "failed"

        fun segmentsToJson(segments: List<TranscriptSegment>): String {
            val arr = JSONArray()
            for (s in segments) {
                arr.put(
                    JSONObject().apply {
                        put("start_sec", s.startSec)
                        put("end_sec", s.endSec)
                        put("speaker", s.speaker)
                        put("text", s.text)
                    }
                )
            }
            return arr.toString()
        }

        fun segmentsFromJson(raw: String?): List<TranscriptSegment> {
            if (raw.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(
                            TranscriptSegment(
                                startSec = o.optDouble("start_sec", 0.0),
                                endSec = o.optDouble("end_sec", 0.0),
                                speaker = o.optString("speaker", ""),
                                text = o.optString("text", "")
                            )
                        )
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun stringListToJson(list: List<String>): String = JSONArray(list).toString()

        fun stringListFromJson(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val v = arr.optString(i, "")
                        if (v.isNotBlank()) add(v)
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}

data class HealthStatus(
    val ok: Boolean,
    val version: String = "",
    val captionerConfigured: Boolean = false,
    val model: String = "",
    val obsidianVaultExists: Boolean = false,
    val message: String = ""
)

data class CoachTask(
    val id: String,
    val title: String,
    val reason: String? = null,
    val completionNote: String? = null,
    val status: String = "todo",
    val willingness: String = "neutral",
    val dueAt: String? = null,
    val overdue: Boolean = false,
    val postponeCount: Int = 0,
    val createdAt: String = "",
    val completedAt: String? = null
)

data class CoachFeedback(
    val id: String,
    val mood: String = "calm",
    val triggerKind: String = "",
    val title: String = "",
    val message: String = "",
    val createdAt: String = ""
)

data class CoachStats(
    val todoCount: Int = 0,
    val doneToday: Int = 0,
    val overdueCount: Int = 0,
    val avoidingCount: Int = 0,
    val wantCount: Int = 0
)

data class AppUsageItem(
    val packageName: String,
    val label: String,
    val totalMinutes: Int,
    val recentMinutes: Int = 0,
    val lastUsedAt: String = ""
)

data class UsageSnapshot(
    val date: String = "",
    val totalMinutes: Int = 0,
    val recentWindowMin: Int = 30,
    val apps: List<AppUsageItem> = emptyList(),
    val updatedAt: String = ""
)

data class CoachOverview(
    val todos: List<CoachTask> = emptyList(),
    val done: List<CoachTask> = emptyList(),
    val latestFeedback: CoachFeedback? = null,
    val recentFeedback: List<CoachFeedback> = emptyList(),
    val usageToday: UsageSnapshot? = null,
    val stats: CoachStats = CoachStats()
)

data class LifeLocation(
    val lat: Double? = null,
    val lon: Double? = null,
    val accuracyM: Double? = null,
    val placeId: String? = null,
    val placeName: String = "",
    val category: String = "other",
    val address: String = "",
    val city: String = "",
    val district: String = "",
    val poi: String = "",
    val recordedAt: String = ""
)

data class LifeWeather(
    val temperatureC: Double? = null,
    val apparentC: Double? = null,
    val humidityPct: Int? = null,
    val windKmh: Double? = null,
    val condition: String = "",
    val icon: String = "🌡️",
    val tempMaxC: Double? = null,
    val tempMinC: Double? = null,
    val rainProbabilityPct: Int? = null,
    val advice: String = "",
    val fetchedAt: String = ""
)

data class SavedPlace(
    val id: String,
    val category: String = "custom",
    val name: String,
    val lat: Double,
    val lon: Double,
    val radiusM: Int = 250,
    val address: String = ""
)

data class PlaceStay(
    val placeId: String? = null,
    val placeName: String,
    val category: String = "other",
    val address: String = "",
    val startedAt: String = "",
    val endedAt: String = "",
    val durationMinutes: Int = 0
)

data class PlaceTotal(
    val placeName: String,
    val category: String = "other",
    val totalMinutes: Int = 0,
    val visits: Int = 1
)

data class LifeWorkout(
    val type: String,
    val durationMinutes: Int,
    val caloriesKcal: Int? = null,
    val startedAt: String = ""
)

data class HeartRateSample(
    val time: String,
    val bpm: Int
)

data class LifeHeartRate(
    val latestBpm: Int? = null,
    val avgBpm: Int? = null,
    val minBpm: Int? = null,
    val maxBpm: Int? = null,
    val restingBpm: Int? = null,
    val measuredAt: String = "",
    val samples: List<HeartRateSample> = emptyList()
)

data class SleepSessionItem(
    val bedtime: String = "",
    val wakeTime: String = "",
    val totalMinutes: Int = 0,
    val deepMinutes: Int? = null,
    val lightMinutes: Int? = null,
    val remMinutes: Int? = null,
    val awakeMinutes: Int? = null
)

data class LifeSleep(
    val totalMinutes: Int = 0,
    val deepMinutes: Int? = null,
    val lightMinutes: Int? = null,
    val remMinutes: Int? = null,
    val awakeMinutes: Int? = null,
    val bedtime: String = "",
    val wakeTime: String = "",
    val sessions: List<SleepSessionItem> = emptyList()
)

data class LifeHealth(
    val date: String = "",
    val steps: Int? = null,
    val distanceKm: Double? = null,
    val activeCaloriesKcal: Int? = null,
    val activeMinutes: Int? = null,
    val workouts: List<LifeWorkout> = emptyList(),
    val heartRate: LifeHeartRate? = null,
    val sleep: LifeSleep? = null,
    val source: String = "",
    val updatedAt: String = ""
)

data class LifeOverview(
    val date: String = "",
    val currentLocation: LifeLocation? = null,
    val weather: LifeWeather? = null,
    val savedPlaces: List<SavedPlace> = emptyList(),
    val stays: List<PlaceStay> = emptyList(),
    val placeTotals: List<PlaceTotal> = emptyList(),
    val health: LifeHealth? = null,
    val healthHistory: List<LifeHealth> = emptyList()
)

data class FootprintRefresh(val busy: Boolean = false, val message: String = "")

internal fun LifeOverview.withFootprints(remote: LifeOverview) = copy(
    date = remote.date,
    currentLocation = remote.currentLocation,
    weather = remote.weather,
    stays = remote.stays,
    placeTotals = remote.placeTotals
)
