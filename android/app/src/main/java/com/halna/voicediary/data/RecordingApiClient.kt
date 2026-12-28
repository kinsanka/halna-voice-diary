package com.halna.voicediary.data

import android.util.Base64
import com.halna.voicediary.BuildConfig
import com.halna.voicediary.security.SecurePrefs
import com.halna.voicediary.security.TransportCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class ApiClient(private val prefs: SecurePrefs) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()

    private fun activeEncKey(): ByteArray? {
        if (!prefs.transitEncryptionEnabled) return null
        val raw = prefs.transportEncKey
        if (raw.isBlank()) return null
        return runCatching { TransportCrypto.decodeKey(raw) }.getOrNull()
    }

    private fun baseBuilder(path: String, needAuth: Boolean = true): Request.Builder {
        val url = "${prefs.serverUrl.trimEnd('/')}$path"
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "HalnaVoiceDiary/${BuildConfig.VERSION_NAME} (Android)")
        if (needAuth && prefs.bearerToken.isNotBlank()) {
            builder.header("Authorization", "Bearer ${prefs.bearerToken}")
        }
        if (activeEncKey() != null) {
            builder.header("X-VD-Accept-Enc", "aes-256-gcm")
        }
        return builder
    }

    /**
     * Wraps AES-256-GCM ciphertext in a pure ASCII JSON envelope (`{"enc":"<b64>"}`) with
     * `X-VD-Body-Enc: aes-256-gcm-b64` so reverse-proxy WAFs never false-positive on raw
     * high-entropy binary POST payloads.
     */
    private fun attachEncryptedJsonBody(reqBuilder: Request.Builder, plainBytes: ByteArray) {
        val encKey = activeEncKey()
        if (encKey != null) {
            val cipher = TransportCrypto.encrypt(plainBytes, encKey)
            val b64 = Base64.encodeToString(cipher, Base64.NO_WRAP)
            val envelopeBytes = JSONObject().apply { put("enc", b64) }
                .toString()
                .toByteArray(Charsets.UTF_8)
            reqBuilder.header("X-VD-Body-Enc", "aes-256-gcm-b64")
            reqBuilder.post(envelopeBytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
        } else {
            reqBuilder.post(plainBytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
        }
    }

    private fun formatHttpError(action: String, resp: okhttp3.Response, decodedBody: String): String {
        val server = resp.header("Server")?.take(48)
        val cfRay = resp.header("CF-Ray")?.take(32)
        val ct = resp.header("Content-Type")?.substringBefore(';')?.trim()
        val snippet = decodedBody
            .replace(Regex("<[^>]+>"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(180)
        val meta = listOfNotNull(
            server?.let { "server=$it" },
            cfRay?.let { "cf-ray=$it" },
            ct?.let { "type=$it" }
        ).joinToString(", ")
        return buildString {
            append("$action (${resp.code})")
            if (meta.isNotEmpty()) append(" [$meta]")
            if (snippet.isNotEmpty()) append(": $snippet")
        }
    }

    private suspend fun <T> withTransientRetry(
        maxAttempts: Int = 2,
        backoffMs: Long = 1800L,
        block: () -> T
    ): T {
        var lastError: Exception? = null
        for (attempt in 1..maxAttempts) {
            try {
                return block()
            } catch (e: Exception) {
                lastError = e
                val msg = e.message.orEmpty()
                val retryable = e is java.io.IOException ||
                    msg.contains("(403)") ||
                    msg.contains("(429)") ||
                    msg.contains("(502)") ||
                    msg.contains("(503)") ||
                    msg.contains("(504)")
                if (!retryable || attempt >= maxAttempts) throw e
                delay(backoffMs * attempt)
            }
        }
        throw lastError ?: IllegalStateException("请求失败")
    }

    private fun decodeResponseBytes(resp: okhttp3.Response): ByteArray {
        val raw = resp.body?.bytes() ?: ByteArray(0)
        val encHeader = resp.header("X-VD-Body-Enc")
        if (encHeader.equals("aes-256-gcm", ignoreCase = true) && raw.isNotEmpty()) {
            val key = activeEncKey()
                ?: throw IllegalStateException("服务器返回了加密载荷，但本地未配置传输加密密钥")
            return TransportCrypto.decrypt(raw, key)
        }
        return raw
    }

    private val refreshClient by lazy {
        client.newBuilder().readTimeout(330, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).build()
    }

    // Waiting for a ticket never calls the device collectors. Cancel the HTTP call on opt-out.
    suspend fun waitForAgentRefresh(): String = suspendCancellableCoroutine { cont ->
        val req = baseBuilder("/api/v1/life/refresh/wait").get().build()
        check(req.isHttps && activeEncKey() != null)
        val call = refreshClient.newCall(req)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                cont.resumeWith(Result.failure(e))
            }
            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                cont.resumeWith(runCatching {
                    response.use {
                        check(it.isSuccessful && it.header("X-VD-Body-Enc") == "aes-256-gcm")
                        val ticket = JSONObject(String(decodeResponseBytes(it), Charsets.UTF_8)).getString("ticket")
                        check(ticket.isEmpty() || ticket.matches(Regex("[a-f0-9]{32}")))
                        ticket
                    }
                })
            }
        })
    }

    suspend fun finishAgentRefresh(ticket: String, status: String) = withContext(Dispatchers.IO) {
        val builder = baseBuilder("/api/v1/life/refresh/finish")
        val body = JSONObject().put("ticket", ticket).put("status", status)
        attachEncryptedJsonBody(builder, body.toString().toByteArray(Charsets.UTF_8))
        refreshClient.newCall(builder.build()).execute().use { check(it.isSuccessful) }
    }

    suspend fun checkHealth(): HealthStatus = withContext(Dispatchers.IO) {
        try {
            val req = baseBuilder("/api/v1/health", needAuth = false).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext HealthStatus(ok = false, message = "HTTP ${resp.code}")
                }
                val json = JSONObject(String(decodeResponseBytes(resp), Charsets.UTF_8))
                HealthStatus(
                    ok = json.optString("status") == "ok",
                    version = json.optString("version", ""),
                    captionerConfigured = json.optBoolean("captioner_configured", false),
                    model = json.optString("model", ""),
                    obsidianVaultExists = json.optBoolean("obsidian_vault_exists", false),
                    message = "连接正常"
                )
            }
        } catch (e: Exception) {
            HealthStatus(ok = false, message = e.message ?: "无法连接服务器")
        }
    }

    private class ProgressByteArrayBody(
        private val data: ByteArray,
        private val contentType: MediaType,
        private val onProgress: ((Float) -> Unit)?
    ) : RequestBody() {
        override fun contentType(): MediaType = contentType
        override fun contentLength(): Long = data.size.toLong()
        override fun writeTo(sink: BufferedSink) {
            val total = data.size.coerceAtLeast(1)
            val chunk = 16 * 1024
            var offset = 0
            var lastReported = -1
            onProgress?.invoke(0.05f)
            while (offset < data.size) {
                val len = minOf(chunk, data.size - offset)
                sink.write(data, offset, len)
                offset += len
                val pct = (offset * 100) / total
                if (pct != lastReported && (pct - lastReported >= 3 || offset >= data.size)) {
                    lastReported = pct
                    onProgress?.invoke((offset.toFloat() / total.toFloat()).coerceIn(0.05f, 0.98f))
                }
            }
        }
    }

    suspend fun uploadRecording(
        entry: RecordingEntry,
        plainAudioBytes: ByteArray,
        onProgress: ((Float) -> Unit)? = null
    ): RecordingEntry =
        withContext(Dispatchers.IO) {
            withTransientRetry(maxAttempts = 2, backoffMs = 2000L) {
                val encKey = activeEncKey()
                val payloadBytes: ByteArray
                val filename: String
                val mediaType: String
                if (encKey != null) {
                    payloadBytes = TransportCrypto.encrypt(
                        plainAudioBytes,
                        encKey,
                        aad = entry.clientId.toByteArray(Charsets.UTF_8)
                    )
                    filename = "${entry.clientId}.m4a.enc"
                    mediaType = "application/octet-stream"
                } else {
                    payloadBytes = plainAudioBytes
                    filename = "${entry.clientId}.m4a"
                    mediaType = "audio/mp4"
                }

                val fileBody = ProgressByteArrayBody(payloadBytes, mediaType.toMediaType(), onProgress)
                val body = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("audio", filename, fileBody)
                    .addFormDataPart("client_id", entry.clientId)
                    .addFormDataPart("started_at", entry.startedAt)
                    .addFormDataPart("ended_at", entry.endedAt)
                    .addFormDataPart("duration_ms", entry.durationMs.toString())
                    .build()

                val reqBuilder = baseBuilder("/api/v1/recordings")
                    .post(body)
                if (encKey != null) {
                    reqBuilder.header("X-VD-Audio-Enc", "aes-256-gcm")
                    reqBuilder.header("X-VD-Audio-Mime", "audio/mp4")
                }

                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val bytes = decodeResponseBytes(resp)
                    val text = String(bytes, Charsets.UTF_8)
                    if (!resp.isSuccessful) {
                        throw IllegalStateException(formatHttpError("上传录音失败", resp, text))
                    }
                    parseRecordingItem(JSONObject(text), fallbackLocalPath = entry.localEncPath, fallbackCreated = entry.createdAtMs)
                }
            }
        }

    suspend fun listRecordings(limit: Int = 200, offset: Int = 0): List<RecordingEntry> = withContext(Dispatchers.IO) {
        val req = baseBuilder("/api/v1/recordings?limit=$limit&offset=$offset").get().build()
        client.newCall(req).execute().use { resp ->
            val bytes = decodeResponseBytes(resp)
            val text = String(bytes, Charsets.UTF_8)
            if (!resp.isSuccessful) {
                throw IllegalStateException("拉取列表失败 (${resp.code})")
            }
            val root = JSONObject(text)
            val arr = root.optJSONArray("items") ?: return@withContext emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    add(parseRecordingItem(item))
                }
            }
        }
    }

    suspend fun getRecording(serverId: String): RecordingEntry = withContext(Dispatchers.IO) {
        val req = baseBuilder("/api/v1/recordings/$serverId").get().build()
        client.newCall(req).execute().use { resp ->
            val bytes = decodeResponseBytes(resp)
            val text = String(bytes, Charsets.UTF_8)
            if (!resp.isSuccessful) {
                throw IllegalStateException("读取详情失败 (${resp.code})")
            }
            parseRecordingItem(JSONObject(text))
        }
    }

    suspend fun retryRecording(serverId: String): RecordingEntry = withContext(Dispatchers.IO) {
        val req = baseBuilder("/api/v1/recordings/$serverId/retry")
            .post(ByteArray(0).toRequestBody(null))
            .build()
        client.newCall(req).execute().use { resp ->
            val bytes = decodeResponseBytes(resp)
            val text = String(bytes, Charsets.UTF_8)
            if (!resp.isSuccessful) {
                throw IllegalStateException("重试失败 (${resp.code})")
            }
            parseRecordingItem(JSONObject(text))
        }
    }

    suspend fun deleteRecording(serverId: String): Boolean = withContext(Dispatchers.IO) {
        val req = baseBuilder("/api/v1/recordings/$serverId").delete().build()
        client.newCall(req).execute().use { resp ->
            resp.isSuccessful || resp.code == 404
        }
    }

    data class AudioChunk(
        val bytes: ByteArray,
        val totalSize: Long,
        val rangeStart: Long
    )

    suspend fun downloadAudio(serverId: String): ByteArray = withContext(Dispatchers.IO) {
        val req = baseBuilder("/api/v1/recordings/$serverId/audio").get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("下载音频失败 (${resp.code})")
            }
            decodeResponseBytes(resp)
        }
    }

    /**
     * Fetches an AES-256-GCM encrypted byte-range chunk for real-time streaming playback
     * directly from server/NAS without downloading the entire file to phone storage.
     */
    fun downloadAudioChunkBlocking(serverId: String, start: Long, endInclusive: Long): AudioChunk {
        val req = baseBuilder("/api/v1/recordings/$serverId/audio")
            .header("Range", "bytes=$start-$endInclusive")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val plain = decodeResponseBytes(resp)
            if (!resp.isSuccessful && resp.code != 206) {
                val errText = String(plain, Charsets.UTF_8)
                throw IllegalStateException(formatHttpError("串流音频失败", resp, errText))
            }
            val total = resp.header("X-VD-Total-Size")?.toLongOrNull()
                ?: if (resp.code == 200) plain.size.toLong() else (start + plain.size)
            val actualStart = resp.header("X-VD-Range-Start")?.toLongOrNull()
                ?: if (resp.code == 200) 0L else start
            return AudioChunk(bytes = plain, totalSize = total, rangeStart = actualStart)
        }
    }

    suspend fun fetchCoachOverview(): CoachOverview = withContext(Dispatchers.IO) {
        val req = baseBuilder("/api/v1/coach/overview").get().build()
        client.newCall(req).execute().use { resp ->
            val text = String(decodeResponseBytes(resp), Charsets.UTF_8)
            if (!resp.isSuccessful) {
                throw IllegalStateException("获取待办失败 (${resp.code})")
            }
            val root = JSONObject(text)
            val todos = parseTaskArray(root.optJSONArray("todos"))
            val done = parseTaskArray(root.optJSONArray("done"))
            val recentFb = parseFeedbackArray(root.optJSONArray("recent_feedback"))
            val latestFb = root.optJSONObject("latest_feedback")?.let { parseFeedback(it) } ?: recentFb.firstOrNull()
            val usageObj = root.optJSONObject("usage_today")?.let { parseUsageSnapshot(it) }
            val st = root.optJSONObject("stats")
            CoachOverview(
                todos = todos,
                done = done,
                latestFeedback = latestFb,
                recentFeedback = recentFb,
                usageToday = usageObj,
                stats = CoachStats(
                    todoCount = st?.optInt("todo_count", todos.size) ?: todos.size,
                    doneToday = st?.optInt("done_today", 0) ?: 0,
                    overdueCount = st?.optInt("overdue_count", 0) ?: 0,
                    avoidingCount = st?.optInt("avoiding_count", 0) ?: 0,
                    wantCount = st?.optInt("want_count", 0) ?: 0
                )
            )
        }
    }

    suspend fun uploadDictationText(
        clientId: String,
        startedAt: String,
        endedAt: String,
        text: String,
        sourceApp: String = "",
        sourcePackage: String = ""
    ): RecordingEntry = withContext(Dispatchers.IO) {
        val plainBytes = JSONObject().apply {
            put("client_id", clientId)
            put("started_at", startedAt)
            put("ended_at", endedAt)
            put("text", text)
            if (sourceApp.isNotBlank()) put("source_app", sourceApp)
            if (sourcePackage.isNotBlank()) put("source_package", sourcePackage)
            put("source_kind", "voice_input")
        }.toString().toByteArray(Charsets.UTF_8)

        withTransientRetry(maxAttempts = 2, backoffMs = 1800L) {
            val reqBuilder = baseBuilder("/api/v1/recordings/text")
            attachEncryptedJsonBody(reqBuilder, plainBytes)

            client.newCall(reqBuilder.build()).execute().use { resp ->
                val respText = String(decodeResponseBytes(resp), Charsets.UTF_8)
                if (!resp.isSuccessful) {
                    throw IllegalStateException(formatHttpError("上传语音输入文字失败", resp, respText))
                }
                parseRecordingItem(JSONObject(respText))
            }
        }
    }

    data class PairingCredentials(
        val token: String,
        val encryptionKey: String,
        val model: String = "",
        val requireEncryption: Boolean = true
    )

    suspend fun claimPairingCode(serverUrlOverride: String, code: String): PairingCredentials = withContext(Dispatchers.IO) {
        val base = serverUrlOverride.trim().trimEnd('/').ifBlank { prefs.serverUrl }
        val bodyBytes = JSONObject().apply {
            put("code", code.trim())
        }.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url("$base/api/v1/pair/claim")
            .post(bodyBytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val detail = runCatching { JSONObject(text).optString("detail", "") }.getOrDefault("")
                throw IllegalStateException(detail.ifBlank { "配对失败 (${resp.code})" })
            }
            val obj = JSONObject(text)
            val token = obj.optString("token", "").trim()
            val encKey = obj.optString("encryption_key", "").trim()
            if (token.isBlank() || encKey.isBlank()) {
                throw IllegalStateException("服务器返回凭证不完整")
            }
            PairingCredentials(
                token = token,
                encryptionKey = encKey,
                model = obj.optString("model", ""),
                requireEncryption = obj.optBoolean("require_encryption", true)
            )
        }
    }

    suspend fun fetchLifeOverview(date: String? = null): LifeOverview = withContext(Dispatchers.IO) {
        val path = if (date.isNullOrBlank()) "/api/v1/life/overview" else "/api/v1/life/overview?date=$date"
        val req = baseBuilder(path).get().build()
        client.newCall(req).execute().use { resp ->
            val text = String(decodeResponseBytes(resp), Charsets.UTF_8)
            if (!resp.isSuccessful) {
                throw IllegalStateException("获取位置与健康失败 (${resp.code})")
            }
            parseLifeOverview(JSONObject(text))
        }
    }

    suspend fun uploadLifeTelemetry(
        location: com.halna.voicediary.recording.LocalLocationPing?,
        health: com.halna.voicediary.recording.LocalHealthSnapshot?
    ): LifeOverview = withContext(Dispatchers.IO) {
        val root = JSONObject()
        if (location != null) {
            root.put("location", JSONObject().apply {
                put("lat", location.lat)
                put("lon", location.lon)
                location.accuracyM?.let { put("accuracy_m", it.toDouble()) }
                put("recorded_at", location.recordedAt)
                if (location.address.isNotBlank()) put("address", location.address)
                if (location.city.isNotBlank()) put("city", location.city)
                if (location.district.isNotBlank()) put("district", location.district)
                if (location.poi.isNotBlank()) put("poi", location.poi)
                if (location.provider.isNotBlank()) put("provider", location.provider)
            })
        }
        if (health != null) {
            root.put("health", JSONObject().apply {
                put("date", health.date)
                health.steps?.let { put("steps", it) }
                health.distanceKm?.let { put("distance_km", it) }
                health.activeCaloriesKcal?.let { put("active_calories_kcal", it) }
                health.activeMinutes?.let { put("active_minutes", it) }
                put("from_health_connect", health.fromHealthConnect)
                put("source", health.source)
                if (health.workouts.isNotEmpty()) {
                    val arr = org.json.JSONArray()
                    for (w in health.workouts) {
                        arr.put(JSONObject().apply {
                            put("type", w.type)
                            put("duration_minutes", w.durationMinutes)
                            w.caloriesKcal?.let { put("calories_kcal", it) }
                            if (w.startedAt.isNotBlank()) put("started_at", w.startedAt)
                        })
                    }
                    put("workouts", arr)
                }
                health.heartRate?.let { hr ->
                    put("heart_rate", JSONObject().apply {
                        hr.latestBpm?.let { put("latest_bpm", it) }
                        hr.avgBpm?.let { put("avg_bpm", it) }
                        hr.minBpm?.let { put("min_bpm", it) }
                        hr.maxBpm?.let { put("max_bpm", it) }
                        hr.restingBpm?.let { put("resting_bpm", it) }
                        if (hr.measuredAt.isNotBlank()) put("measured_at", hr.measuredAt)
                        if (hr.samples.isNotEmpty()) {
                            val sArr = org.json.JSONArray()
                            for (pt in hr.samples) {
                                sArr.put(JSONObject().apply {
                                    put("time", pt.time)
                                    put("bpm", pt.bpm)
                                })
                            }
                            put("samples", sArr)
                        }
                    })
                }
                health.sleep?.let { sl ->
                    put("sleep", JSONObject().apply {
                        put("total_minutes", sl.totalMinutes)
                        sl.deepMinutes?.let { put("deep_minutes", it) }
                        sl.lightMinutes?.let { put("light_minutes", it) }
                        sl.remMinutes?.let { put("rem_minutes", it) }
                        sl.awakeMinutes?.let { put("awake_minutes", it) }
                        if (sl.bedtime.isNotBlank()) put("bedtime", sl.bedtime)
                        if (sl.wakeTime.isNotBlank()) put("wake_time", sl.wakeTime)
                        if (sl.sessions.isNotEmpty()) {
                            val segArr = org.json.JSONArray()
                            for (seg in sl.sessions) {
                                segArr.put(JSONObject().apply {
                                    put("bedtime", seg.bedtime)
                                    put("wake_time", seg.wakeTime)
                                    put("total_minutes", seg.totalMinutes)
                                    seg.deepMinutes?.let { put("deep_minutes", it) }
                                    seg.lightMinutes?.let { put("light_minutes", it) }
                                    seg.remMinutes?.let { put("rem_minutes", it) }
                                    seg.awakeMinutes?.let { put("awake_minutes", it) }
                                })
                            }
                            put("sessions", segArr)
                        }
                    })
                }
            })
        }

        val plainBytes = root.toString().toByteArray(Charsets.UTF_8)
        val reqBuilder = baseBuilder("/api/v1/life/telemetry")
        attachEncryptedJsonBody(reqBuilder, plainBytes)

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val text = String(decodeResponseBytes(resp), Charsets.UTF_8)
            if (!resp.isSuccessful) {
                throw IllegalStateException(formatHttpError("上传位置与健康失败", resp, text))
            }
            parseLifeOverview(JSONObject(text))
        }
    }

    suspend fun saveLifePlace(
        category: String,
        name: String,
        lat: Double,
        lon: Double,
        address: String = "",
        radiusM: Int = 250
    ): LifeOverview = withContext(Dispatchers.IO) {
        val plainBytes = JSONObject().apply {
            put("category", category)
            put("name", name)
            put("lat", lat)
            put("lon", lon)
            put("radius_m", radiusM)
            if (address.isNotBlank()) put("address", address)
        }.toString().toByteArray(Charsets.UTF_8)

        val reqBuilder = baseBuilder("/api/v1/life/places")
        attachEncryptedJsonBody(reqBuilder, plainBytes)

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val text = String(decodeResponseBytes(resp), Charsets.UTF_8)
            if (!resp.isSuccessful) {
                throw IllegalStateException(formatHttpError("保存地点失败", resp, text))
            }
            parseLifeOverview(JSONObject(text))
        }
    }

    suspend fun deleteLifePlace(placeId: String): LifeOverview = withContext(Dispatchers.IO) {
        val req = baseBuilder("/api/v1/life/places/$placeId").delete().build()
        client.newCall(req).execute().use { resp ->
            val text = String(decodeResponseBytes(resp), Charsets.UTF_8)
            if (!resp.isSuccessful) {
                throw IllegalStateException("删除地点失败 (${resp.code})")
            }
            parseLifeOverview(JSONObject(text))
        }
    }

    private fun parseLifeOverview(root: JSONObject): LifeOverview {
        fun JSONObject.optNullableInt(k: String): Int? = if (has(k) && !isNull(k)) optInt(k) else null
        fun JSONObject.optNullableDouble(k: String): Double? = if (has(k) && !isNull(k)) optDouble(k) else null

        val locObj = root.optJSONObject("current_location")
        val curLoc = locObj?.let {
            LifeLocation(
                lat = it.optNullableDouble("lat"),
                lon = it.optNullableDouble("lon"),
                accuracyM = it.optNullableDouble("accuracy_m"),
                placeId = it.optString("place_id", "").ifBlank { null },
                placeName = it.optString("place_name", ""),
                category = it.optString("category", "other"),
                address = it.optString("address", ""),
                city = it.optString("city", ""),
                district = it.optString("district", ""),
                poi = it.optString("poi", ""),
                recordedAt = it.optString("recorded_at", "")
            )
        }
        val wObj = root.optJSONObject("weather")
        val weather = wObj?.let {
            LifeWeather(
                temperatureC = it.optNullableDouble("temperature_c"),
                apparentC = it.optNullableDouble("apparent_c"),
                humidityPct = it.optNullableInt("humidity_pct"),
                windKmh = it.optNullableDouble("wind_kmh"),
                condition = it.optString("condition", ""),
                icon = it.optString("icon", "🌡️"),
                tempMaxC = it.optNullableDouble("temp_max_c"),
                tempMinC = it.optNullableDouble("temp_min_c"),
                rainProbabilityPct = it.optNullableInt("rain_probability_pct"),
                advice = it.optString("advice", ""),
                fetchedAt = it.optString("fetched_at", "")
            )
        }
        val placesArr = root.optJSONArray("saved_places")
        val places = buildList {
            if (placesArr != null) {
                for (i in 0 until placesArr.length()) {
                    val o = placesArr.optJSONObject(i) ?: continue
                    add(
                        SavedPlace(
                            id = o.optString("id", ""),
                            category = o.optString("category", "custom"),
                            name = o.optString("name", ""),
                            lat = o.optDouble("lat", 0.0),
                            lon = o.optDouble("lon", 0.0),
                            radiusM = o.optInt("radius_m", 250),
                            address = o.optString("address", "")
                        )
                    )
                }
            }
        }
        val staysArr = root.optJSONArray("stays")
        val stays = buildList {
            if (staysArr != null) {
                for (i in 0 until staysArr.length()) {
                    val o = staysArr.optJSONObject(i) ?: continue
                    add(
                        PlaceStay(
                            placeId = o.optString("place_id", "").ifBlank { null },
                            placeName = o.optString("place_name", ""),
                            category = o.optString("category", "other"),
                            address = o.optString("address", ""),
                            startedAt = o.optString("started_at", ""),
                            endedAt = o.optString("ended_at", ""),
                            durationMinutes = o.optInt("duration_minutes", 0)
                        )
                    )
                }
            }
        }
        val totalsArr = root.optJSONArray("place_totals")
        val placeTotals = buildList {
            if (totalsArr != null) {
                for (i in 0 until totalsArr.length()) {
                    val o = totalsArr.optJSONObject(i) ?: continue
                    add(
                        PlaceTotal(
                            placeName = o.optString("place_name", ""),
                            category = o.optString("category", "other"),
                            totalMinutes = o.optInt("total_minutes", 0),
                            visits = o.optInt("visits", 1)
                        )
                    )
                }
            }
        }
        fun parseHealthObj(h: JSONObject): LifeHealth {
            val wArr = h.optJSONArray("workouts")
            val workouts = buildList {
                if (wArr != null) {
                    for (i in 0 until wArr.length()) {
                        val w = wArr.optJSONObject(i) ?: continue
                        add(
                            LifeWorkout(
                                type = w.optString("type", "运动"),
                                durationMinutes = w.optInt("duration_minutes", 0),
                                caloriesKcal = w.optNullableInt("calories_kcal"),
                                startedAt = w.optString("started_at", "")
                            )
                        )
                    }
                }
            }
            val hrObj = h.optJSONObject("heart_rate")
            val hr = hrObj?.let {
                val sampleArr = it.optJSONArray("samples")
                val samples = buildList {
                    if (sampleArr != null) {
                        for (i in 0 until sampleArr.length()) {
                            val pt = sampleArr.optJSONObject(i) ?: continue
                            val t = pt.optString("time", "")
                            val b = pt.optNullableInt("bpm") ?: continue
                            if (t.isNotBlank()) add(HeartRateSample(t, b))
                        }
                    }
                }
                LifeHeartRate(
                    latestBpm = it.optNullableInt("latest_bpm"),
                    avgBpm = it.optNullableInt("avg_bpm"),
                    minBpm = it.optNullableInt("min_bpm"),
                    maxBpm = it.optNullableInt("max_bpm"),
                    restingBpm = it.optNullableInt("resting_bpm"),
                    measuredAt = it.optString("measured_at", ""),
                    samples = samples
                )
            }
            val slObj = h.optJSONObject("sleep")
            val sl = slObj?.let {
                val segArr = it.optJSONArray("sessions")
                val sessions = buildList {
                    if (segArr != null) {
                        for (i in 0 until segArr.length()) {
                            val seg = segArr.optJSONObject(i) ?: continue
                            add(
                                SleepSessionItem(
                                    bedtime = seg.optString("bedtime", ""),
                                    wakeTime = seg.optString("wake_time", ""),
                                    totalMinutes = seg.optInt("total_minutes", 0),
                                    deepMinutes = seg.optNullableInt("deep_minutes"),
                                    lightMinutes = seg.optNullableInt("light_minutes"),
                                    remMinutes = seg.optNullableInt("rem_minutes"),
                                    awakeMinutes = seg.optNullableInt("awake_minutes")
                                )
                            )
                        }
                    }
                }
                LifeSleep(
                    totalMinutes = it.optInt("total_minutes", 0),
                    deepMinutes = it.optNullableInt("deep_minutes"),
                    lightMinutes = it.optNullableInt("light_minutes"),
                    remMinutes = it.optNullableInt("rem_minutes"),
                    awakeMinutes = it.optNullableInt("awake_minutes"),
                    bedtime = it.optString("bedtime", ""),
                    wakeTime = it.optString("wake_time", ""),
                    sessions = sessions
                )
            }
            return LifeHealth(
                date = h.optString("date", ""),
                steps = h.optNullableInt("steps"),
                distanceKm = h.optNullableDouble("distance_km"),
                activeCaloriesKcal = h.optNullableInt("active_calories_kcal"),
                activeMinutes = h.optNullableInt("active_minutes"),
                workouts = workouts,
                heartRate = hr,
                sleep = sl,
                source = h.optString("source", ""),
                updatedAt = h.optString("updated_at", "")
            )
        }

        val health = root.optJSONObject("health")?.let(::parseHealthObj)
        val histArr = root.optJSONArray("health_history")
        val healthHistory = buildList {
            if (histArr != null) {
                for (i in 0 until histArr.length()) {
                    val item = histArr.optJSONObject(i) ?: continue
                    add(parseHealthObj(item))
                }
            }
        }
        return LifeOverview(
            date = root.optString("date", ""),
            currentLocation = curLoc,
            weather = weather,
            savedPlaces = places,
            stays = stays,
            placeTotals = placeTotals,
            health = health,
            healthHistory = healthHistory
        )
    }

    suspend fun uploadUsageSnapshot(snapshot: UsageSnapshot): UsageSnapshot = withContext(Dispatchers.IO) {
        val appsArr = org.json.JSONArray()
        for (item in snapshot.apps) {
            appsArr.put(
                JSONObject().apply {
                    put("package", item.packageName)
                    put("label", item.label)
                    put("total_minutes", item.totalMinutes)
                    put("recent_minutes", item.recentMinutes)
                    put("last_used_at", item.lastUsedAt)
                }
            )
        }
        val plainBytes = JSONObject().apply {
            put("date", snapshot.date)
            put("total_minutes", snapshot.totalMinutes)
            put("recent_window_min", snapshot.recentWindowMin)
            put("apps", appsArr)
        }.toString().toByteArray(Charsets.UTF_8)

        val reqBuilder = baseBuilder("/api/v1/coach/usage")
        attachEncryptedJsonBody(reqBuilder, plainBytes)

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val text = String(decodeResponseBytes(resp), Charsets.UTF_8)
            if (!resp.isSuccessful) {
                throw IllegalStateException(formatHttpError("上传使用时长失败", resp, text))
            }
            parseUsageSnapshot(JSONObject(text))
        }
    }

    private fun parseUsageSnapshot(o: JSONObject): UsageSnapshot {
        val arr = o.optJSONArray("apps")
        val apps = buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    add(
                        AppUsageItem(
                            packageName = item.optString("package", ""),
                            label = item.optString("label", ""),
                            totalMinutes = item.optInt("total_minutes", 0),
                            recentMinutes = item.optInt("recent_minutes", 0),
                            lastUsedAt = item.optString("last_used_at", "")
                        )
                    )
                }
            }
        }
        return UsageSnapshot(
            date = o.optString("date", ""),
            totalMinutes = o.optInt("total_minutes", 0),
            recentWindowMin = o.optInt("recent_window_min", 30),
            apps = apps,
            updatedAt = o.optString("updated_at", "")
        )
    }

    suspend fun toggleCoachTask(taskId: String): CoachTask = withContext(Dispatchers.IO) {
        val req = baseBuilder("/api/v1/coach/tasks/$taskId/toggle")
            .post(ByteArray(0).toRequestBody(null))
            .build()
        client.newCall(req).execute().use { resp ->
            val text = String(decodeResponseBytes(resp), Charsets.UTF_8)
            if (!resp.isSuccessful) {
                throw IllegalStateException("切换任务状态失败 (${resp.code})")
            }
            parseTask(JSONObject(text))
        }
    }

    suspend fun deleteCoachTask(taskId: String): Boolean = withContext(Dispatchers.IO) {
        val req = baseBuilder("/api/v1/coach/tasks/$taskId").delete().build()
        client.newCall(req).execute().use { resp -> resp.isSuccessful || resp.code == 404 }
    }

    suspend fun uploadDebugLogs(
        logsText: String,
        entryCount: Int,
        appVersion: String,
        deviceModel: String,
        androidVersion: String,
        note: String = ""
    ): String = withContext(Dispatchers.IO) {
        val bodyObj = JSONObject()
            .put("logs", logsText.take(400_000))
            .put("entry_count", entryCount)
            .put("app_version", appVersion)
            .put("device_model", deviceModel)
            .put("android_version", androidVersion)
        if (note.isNotBlank()) {
            bodyObj.put("note", note.take(300))
        }
        val plainBytes = bodyObj.toString().toByteArray(Charsets.UTF_8)
        val reqBuilder = baseBuilder("/api/v1/debug/logs")
        attachEncryptedJsonBody(reqBuilder, plainBytes)

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val text = String(decodeResponseBytes(resp), Charsets.UTF_8)
            if (!resp.isSuccessful) {
                throw IllegalStateException(formatHttpError("上传调试日志失败", resp, text))
            }
            val obj = JSONObject(text)
            obj.optString("filename", "uploaded.log")
        }
    }

    private fun parseTaskArray(arr: org.json.JSONArray?): List<CoachTask> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(parseTask(o))
            }
        }
    }

    private fun JSONObject.optNullableString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val v = optString(key, "").trim()
        return if (v.isBlank() || v.equals("null", ignoreCase = true)) null else v
    }

    private fun parseTask(o: JSONObject): CoachTask = CoachTask(
        id = o.optString("id", ""),
        title = o.optString("title", ""),
        reason = o.optNullableString("reason"),
        completionNote = o.optNullableString("completion_note"),
        status = o.optString("status", "todo"),
        willingness = o.optString("willingness", "neutral"),
        dueAt = o.optNullableString("due_at"),
        overdue = o.optBoolean("overdue", false),
        postponeCount = o.optInt("postpone_count", 0),
        createdAt = o.optString("created_at", ""),
        completedAt = o.optNullableString("completed_at")
    )

    private fun parseFeedbackArray(arr: org.json.JSONArray?): List<CoachFeedback> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(parseFeedback(o))
            }
        }
    }

    private fun parseFeedback(o: JSONObject): CoachFeedback = CoachFeedback(
        id = o.optString("id", ""),
        mood = o.optString("mood", "calm"),
        triggerKind = o.optString("trigger_kind", ""),
        title = o.optString("title", ""),
        message = o.optString("message", ""),
        createdAt = o.optString("created_at", "")
    )

    private fun parseRecordingItem(
        obj: JSONObject,
        fallbackLocalPath: String? = null,
        fallbackCreated: Long = System.currentTimeMillis()
    ): RecordingEntry {
        val serverId = obj.optNullableString("id")
        val clientId = obj.optNullableString("client_id") ?: serverId ?: "srv_${System.currentTimeMillis()}"
        val speakersArr = obj.optJSONArray("speakers")
        val speakers = buildList {
            if (speakersArr != null) {
                for (i in 0 until speakersArr.length()) {
                    val s = speakersArr.optString(i, "")
                    if (s.isNotBlank()) add(s)
                }
            }
        }
        val segArr = obj.optJSONArray("segments")
        val segments = buildList {
            if (segArr != null) {
                for (i in 0 until segArr.length()) {
                    val s = segArr.optJSONObject(i) ?: continue
                    add(
                        TranscriptSegment(
                            startSec = s.optDouble("start_sec", 0.0),
                            endSec = s.optDouble("end_sec", 0.0),
                            speaker = s.optString("speaker", ""),
                            text = s.optString("text", "")
                        )
                    )
                }
            }
        }
        val diaryArr = obj.optJSONArray("diary_paths")
        val diaryPaths = buildList {
            if (diaryArr != null) {
                for (i in 0 until diaryArr.length()) {
                    val p = diaryArr.optString(i, "")
                    if (p.isNotBlank()) add(p)
                }
            }
        }
        return RecordingEntry(
            clientId = clientId,
            serverId = serverId,
            localEncPath = fallbackLocalPath,
            startedAt = obj.optString("started_at", ""),
            endedAt = obj.optString("ended_at", ""),
            durationMs = obj.optLong("duration_ms", 0L),
            fileSizeBytes = obj.optLong("file_size_bytes", 0L),
            status = obj.optString("status", RecordingEntry.STATUS_QUEUED),
            transcript = obj.optString("transcript", ""),
            summary = obj.optString("summary", ""),
            mood = obj.optString("mood", ""),
            scene = obj.optString("scene", ""),
            speakers = speakers,
            segments = segments,
            diarySynced = obj.optBoolean("diary_synced", false),
            diaryPaths = diaryPaths,
            errorMessage = obj.optNullableString("error_message"),
            createdAtMs = fallbackCreated
        )
    }
}
