package com.halna.voicediary.security

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Encrypted settings store backed by Android Keystore AES-256-GCM.
 *
 * Credentials (server URL, bearer token, transport key) are never stored in plaintext on disk.
 * Decrypted values are cached in memory and persisted asynchronously on Dispatchers.IO so UI
 * transitions (e.g. opening/closing SettingsSheet) never block the main thread on Keystore IPC.
 */
class SecurePrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("vd_secure_prefs_v1", Context.MODE_PRIVATE)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initLock = Any()

    @Volatile
    private var secretsLoaded = false

    @Volatile
    private var cachedServerUrl: String = DEFAULT_SERVER_URL

    @Volatile
    private var cachedBearerToken: String = ""

    @Volatile
    private var cachedTransportEncKey: String = ""

    @Volatile
    private var cachedAutoRecord: Boolean = prefs.getBoolean(KEY_AUTO_RECORD, true)

    @Volatile
    private var cachedSkipSilence: Boolean = prefs.getBoolean(KEY_SKIP_SILENCE, true)

    @Volatile
    private var cachedScreenSecure: Boolean = prefs.getBoolean(KEY_SCREEN_SECURE, true)

    @Volatile
    private var cachedTransitEnc: Boolean = prefs.getBoolean(KEY_TRANSIT_ENC, true)

    @Volatile
    private var cachedSegmentSec: Int = run {
        val migrated = prefs.getBoolean(KEY_SEGMENT_MIGRATED_V2, false)
        val raw = prefs.getInt(KEY_SEGMENT_SEC, DEFAULT_SEGMENT_SEC)
        if (!migrated) {
            val upgraded = if (raw <= 180) DEFAULT_SEGMENT_SEC else raw.coerceIn(MIN_SEGMENT_SEC, MAX_SEGMENT_SEC)
            prefs.edit()
                .putInt(KEY_SEGMENT_SEC, upgraded)
                .putBoolean(KEY_SEGMENT_MIGRATED_V2, true)
                .apply()
            upgraded
        } else {
            raw.coerceIn(MIN_SEGMENT_SEC, MAX_SEGMENT_SEC)
        }
    }

    @Volatile
    private var cachedAutoSplitOnPause: Boolean = prefs.getBoolean(KEY_AUTO_SPLIT_PAUSE, false)

    @Volatile
    private var cachedTimelineViewMode: Int = prefs.getInt(KEY_TIMELINE_VIEW_MODE, 0).coerceIn(0, 2)

    @Volatile
    private var cachedNoiseMode: Int = prefs.getInt(KEY_NOISE_MODE, NOISE_MODE_STANDARD).coerceIn(0, 2)

    @Volatile
    private var cachedBackgroundPowerSaver: Boolean = prefs.getBoolean(KEY_BG_POWER_SAVER, true)

    @Volatile
    private var cachedKeepAlive: Boolean = prefs.getBoolean(KEY_KEEP_ALIVE, true)

    private val _automaticFootprints = MutableStateFlow(prefs.getBoolean(KEY_FOOTPRINTS, false))
    val automaticFootprints = _automaticFootprints.asStateFlow()

    fun setAutomaticFootprints(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FOOTPRINTS, enabled).apply()
        _automaticFootprints.value = enabled
    }

    // Never infer permission for remote refresh from the old local timer preference.
    private val _agentRefresh = MutableStateFlow(prefs.getBoolean(KEY_AGENT_REFRESH, false))
    val agentRefresh = _agentRefresh.asStateFlow()
    private val _agentConnection = MutableStateFlow(0L)
    val agentConnection = _agentConnection.asStateFlow()

    fun setAgentRefresh(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AGENT_REFRESH, enabled).apply()
        _agentRefresh.value = enabled
        updateAgentConnection()
    }

    private fun updateAgentConnection() {
        _agentConnection.value = if (_agentRefresh.value && cachedKeepAlive &&
            cachedTransitEnc && cachedServerUrl.startsWith("https://", ignoreCase = true) &&
            cachedBearerToken.isNotBlank() && cachedTransportEncKey.isNotBlank()
        ) _agentConnection.value + 1L else 0L
    }

    @Volatile
    private var cachedRootKeepAlive: Boolean = prefs.getBoolean(KEY_ROOT_KEEP_ALIVE, false)

    @Volatile
    private var cachedRootWakeHealthSource: Boolean = prefs.getBoolean(KEY_ROOT_WAKE_HEALTH, true)

    @Volatile
    private var cachedExcludeFromRecents: Boolean = prefs.getBoolean(KEY_EXCLUDE_FROM_RECENTS, false)

    @Volatile
    private var cachedStopOnSwipeAway: Boolean = prefs.getBoolean(KEY_STOP_ON_SWIPE, true)

    @Volatile
    private var cachedCaptureVoiceInputText: Boolean = prefs.getBoolean(KEY_CAPTURE_VOICE_INPUT, true)

    private val _isServerConfigured = MutableStateFlow(false)
    val isServerConfiguredFlow: StateFlow<Boolean> = _isServerConfigured.asStateFlow()

    /**
     * Pre-decrypts credentials on Dispatchers.IO at app startup so UI threads read from RAM in 0ms.
     */
    fun warmUpAsync() {
        ioScope.launch {
            ensureSecretsLoaded()
        }
    }

    private fun ensureSecretsLoaded() {
        if (secretsLoaded) return
        synchronized(initLock) {
            if (secretsLoaded) return
            cachedServerUrl = VaultCrypto.decryptString(prefs.getString(KEY_SERVER_URL, null))
                .ifBlank { DEFAULT_SERVER_URL }
            cachedBearerToken = VaultCrypto.decryptString(prefs.getString(KEY_TOKEN, null))
            cachedTransportEncKey = VaultCrypto.decryptString(prefs.getString(KEY_ENC_KEY, null))
            secretsLoaded = true
            updateConfiguredFlag()
        }
    }

    private fun updateConfiguredFlag() {
        updateAgentConnection()
        _isServerConfigured.value = cachedServerUrl.isNotBlank() && cachedBearerToken.isNotBlank()
    }

    var serverUrl: String
        get() {
            ensureSecretsLoaded()
            return cachedServerUrl
        }
        set(value) {
            ensureSecretsLoaded()
            val cleaned = value.trim().trimEnd('/').ifBlank { DEFAULT_SERVER_URL }
            if (cleaned == cachedServerUrl) return
            if (_automaticFootprints.value) setAutomaticFootprints(false)
            if (_agentRefresh.value) setAgentRefresh(false)
            cachedServerUrl = cleaned
            updateConfiguredFlag()
            ioScope.launch {
                val enc = VaultCrypto.encryptString(cleaned)
                prefs.edit().putString(KEY_SERVER_URL, enc).apply()
            }
        }

    var bearerToken: String
        get() {
            ensureSecretsLoaded()
            return cachedBearerToken
        }
        set(value) {
            ensureSecretsLoaded()
            val cleaned = value.trim()
            if (cleaned == cachedBearerToken) return
            if (_automaticFootprints.value) setAutomaticFootprints(false)
            if (_agentRefresh.value) setAgentRefresh(false)
            cachedBearerToken = cleaned
            updateConfiguredFlag()
            ioScope.launch {
                val enc = VaultCrypto.encryptString(cleaned)
                prefs.edit().putString(KEY_TOKEN, enc).apply()
            }
        }

    var transportEncKey: String
        get() {
            ensureSecretsLoaded()
            return cachedTransportEncKey
        }
        set(value) {
            ensureSecretsLoaded()
            val cleaned = value.trim()
            if (cleaned == cachedTransportEncKey) return
            if (_automaticFootprints.value) setAutomaticFootprints(false)
            if (_agentRefresh.value) setAgentRefresh(false)
            cachedTransportEncKey = cleaned
            updateConfiguredFlag()
            ioScope.launch {
                val enc = VaultCrypto.encryptString(cleaned)
                prefs.edit().putString(KEY_ENC_KEY, enc).apply()
            }
        }

    var autoRecordOnOpen: Boolean
        get() = cachedAutoRecord
        set(value) {
            cachedAutoRecord = value
            prefs.edit().putBoolean(KEY_AUTO_RECORD, value).apply()
        }

    var skipSilenceSegments: Boolean
        get() = cachedSkipSilence
        set(value) {
            cachedSkipSilence = value
            prefs.edit().putBoolean(KEY_SKIP_SILENCE, value).apply()
        }

    var screenSecurityEnabled: Boolean
        get() = cachedScreenSecure
        set(value) {
            cachedScreenSecure = value
            prefs.edit().putBoolean(KEY_SCREEN_SECURE, value).apply()
        }

    var transitEncryptionEnabled: Boolean
        get() = cachedTransitEnc
        set(value) {
            cachedTransitEnc = value
            updateAgentConnection()
            prefs.edit().putBoolean(KEY_TRANSIT_ENC, value).apply()
        }

    var segmentDurationSec: Int
        get() = cachedSegmentSec
        set(value) {
            val clamped = value.coerceIn(MIN_SEGMENT_SEC, MAX_SEGMENT_SEC)
            cachedSegmentSec = clamped
            prefs.edit().putInt(KEY_SEGMENT_SEC, clamped).apply()
        }

    var autoSplitOnPause: Boolean
        get() = cachedAutoSplitOnPause
        set(value) {
            cachedAutoSplitOnPause = value
            prefs.edit().putBoolean(KEY_AUTO_SPLIT_PAUSE, value).apply()
        }

    /** 0 = 按天折叠, 1 = 周视图, 2 = 月视图 */
    var timelineViewMode: Int
        get() = cachedTimelineViewMode
        set(value) {
            val clamped = value.coerceIn(0, 2)
            cachedTimelineViewMode = clamped
            prefs.edit().putInt(KEY_TIMELINE_VIEW_MODE, clamped).apply()
        }

    /**
     * 0 = Raw MIC, 1 = Voice Recognition (moderate DSP), 2 = Strong Hardware VoIP Noise Suppression (default).
     */
    var noiseSuppressionMode: Int
        get() = cachedNoiseMode
        set(value) {
            val clamped = value.coerceIn(0, 2)
            cachedNoiseMode = clamped
            prefs.edit().putInt(KEY_NOISE_MODE, clamped).apply()
        }

    var backgroundPowerSaver: Boolean
        get() = cachedBackgroundPowerSaver
        set(value) {
            cachedBackgroundPowerSaver = value
            prefs.edit().putBoolean(KEY_BG_POWER_SAVER, value).apply()
        }

    var keepAliveEnabled: Boolean
        get() = cachedKeepAlive
        set(value) {
            cachedKeepAlive = value
            updateAgentConnection()
            prefs.edit().putBoolean(KEY_KEEP_ALIVE, value).apply()
        }

    var rootKeepAliveEnabled: Boolean
        get() = cachedRootKeepAlive
        set(value) {
            cachedRootKeepAlive = value
            prefs.edit().putBoolean(KEY_ROOT_KEEP_ALIVE, value).apply()
        }

    var rootWakeHealthSource: Boolean
        get() = cachedRootWakeHealthSource
        set(value) {
            cachedRootWakeHealthSource = value
            prefs.edit().putBoolean(KEY_ROOT_WAKE_HEALTH, value).apply()
        }

    var excludeFromRecents: Boolean
        get() = cachedExcludeFromRecents
        set(value) {
            cachedExcludeFromRecents = value
            prefs.edit().putBoolean(KEY_EXCLUDE_FROM_RECENTS, value).apply()
        }

    var stopRecordingOnSwipeAway: Boolean
        get() = cachedStopOnSwipeAway
        set(value) {
            cachedStopOnSwipeAway = value
            prefs.edit().putBoolean(KEY_STOP_ON_SWIPE, value).apply()
        }

    var captureVoiceInputText: Boolean
        get() = cachedCaptureVoiceInputText
        set(value) {
            cachedCaptureVoiceInputText = value
            prefs.edit().putBoolean(KEY_CAPTURE_VOICE_INPUT, value).apply()
        }

    fun isServerConfigured(): Boolean {
        ensureSecretsLoaded()
        return _isServerConfigured.value
    }

    companion object {
        const val DEFAULT_SERVER_URL = "http://192.168.6.99:8765"
        const val MIN_SEGMENT_SEC = 60
        const val MAX_SEGMENT_SEC = 3600
        const val DEFAULT_SEGMENT_SEC = 1800
        const val NOISE_MODE_RAW = 0
        const val NOISE_MODE_STANDARD = 1
        const val NOISE_MODE_STRONG = 2
        private const val KEY_SERVER_URL = "enc_server_url"
        private const val KEY_TOKEN = "enc_bearer_token"
        private const val KEY_ENC_KEY = "enc_transport_key"
        private const val KEY_AUTO_RECORD = "auto_record_on_open"
        private const val KEY_SKIP_SILENCE = "skip_silence"
        private const val KEY_SCREEN_SECURE = "screen_secure"
        private const val KEY_TRANSIT_ENC = "transit_enc"
        private const val KEY_SEGMENT_SEC = "segment_sec"
        private const val KEY_SEGMENT_MIGRATED_V2 = "segment_sec_migrated_v2"
        private const val KEY_AUTO_SPLIT_PAUSE = "auto_split_on_pause"
        private const val KEY_TIMELINE_VIEW_MODE = "timeline_view_mode"
        private const val KEY_NOISE_MODE = "noise_suppression_mode"
        private const val KEY_BG_POWER_SAVER = "bg_power_saver"
        private const val KEY_KEEP_ALIVE = "keep_alive_enabled"
        private const val KEY_FOOTPRINTS = "automatic_footprints"
        private const val KEY_AGENT_REFRESH = "agent_refresh_enabled"
        private const val KEY_ROOT_KEEP_ALIVE = "root_keep_alive_enabled"
        private const val KEY_ROOT_WAKE_HEALTH = "root_wake_health_source"
        private const val KEY_EXCLUDE_FROM_RECENTS = "exclude_from_recents"
        private const val KEY_STOP_ON_SWIPE = "stop_on_swipe_away"
        private const val KEY_CAPTURE_VOICE_INPUT = "capture_voice_input_text"
    }
}
