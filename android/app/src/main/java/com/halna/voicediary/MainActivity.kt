package com.halna.voicediary

import android.Manifest
import android.app.ActivityManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.halna.voicediary.data.AppUpdater
import com.halna.voicediary.data.RecordingEntry
import com.halna.voicediary.data.ReleaseInfo
import com.halna.voicediary.recording.AudioPlayerController
import com.halna.voicediary.recording.HealthDataCollector
import com.halna.voicediary.recording.KeepAliveService
import com.halna.voicediary.recording.LocationCollector
import com.halna.voicediary.recording.RecordingForegroundService
import com.halna.voicediary.recording.RecordingStateHolder
import com.halna.voicediary.recording.RootWatchdogManager
import com.halna.voicediary.ui.DebugLogSheet
import com.halna.voicediary.ui.HomeScreen
import com.halna.voicediary.ui.RecordingDetailSheet
import com.halna.voicediary.ui.SettingsSheet
import com.halna.voicediary.ui.UpdateSheet
import com.halna.voicediary.ui.theme.VoiceDiaryTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val repo get() = (application as VoiceDiaryApp).repository
    private lateinit var player: AudioPlayerController
    private var hasMicPermission by mutableStateOf(false)
    private var hasLocationPermission by mutableStateOf(false)
    private var hasBackgroundLocation by mutableStateOf(false)
    private var hasActivityPermission by mutableStateOf(false)
    private var healthConnectAvailable by mutableStateOf(false)
    private var hasHealthConnectPermission by mutableStateOf(false)
    private var latestRelease by mutableStateOf<ReleaseInfo?>(null)
    private var autoStartAttempted = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        hasMicPermission = grants[Manifest.permission.RECORD_AUDIO] == true || checkMicGranted()
        refreshLifePermissionStates()
        if (hasMicPermission && repo.prefs.autoRecordOnOpen && !RecordingStateHolder.state.value.isRecording) {
            RecordingForegroundService.start(this, vibrate = true)
        }
    }

    private val lifePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        refreshLifePermissionStates()
        if (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        ) {
            repo.refreshFootprints()
        } else if (grants.values.any { it }) repo.triggerTelemetrySync(permissionGranted = true)
    }

    private val healthConnectLauncher = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        hasHealthConnectPermission = granted.isNotEmpty()
        refreshLifePermissionStates()
        if (granted.isNotEmpty()) repo.triggerTelemetrySync(permissionGranted = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        applyScreenSecurity(repo.prefs.screenSecurityEnabled)
        applyExcludeFromRecents(repo.prefs.excludeFromRecents)

        player = AudioPlayerController(repo)
        hasMicPermission = checkMicGranted()
        refreshLifePermissionStates()
        lifecycleScope.launch {
            runCatching { AppUpdater.checkLatestRelease() }.getOrNull()?.let { if (latestRelease == null) latestRelease = it }
        }

        if (repo.prefs.keepAliveEnabled) {
            KeepAliveService.start(this)
        }
        lifecycleScope.launch(Dispatchers.IO) {
            RootWatchdogManager.ensureStateFiles(this@MainActivity)
            RootWatchdogManager.setKeepAliveFlag(this@MainActivity, repo.prefs.keepAliveEnabled)
            RootWatchdogManager.setFootprintsFlag(this@MainActivity, repo.prefs.automaticFootprints.value)
            RootWatchdogManager.ensureStartedIfEnabled(this@MainActivity, repo.prefs.rootKeepAliveEnabled)
        }

        if (!hasMicPermission) {
            requestRequiredPermissions()
        } else if (repo.prefs.autoRecordOnOpen && !autoStartAttempted) {
            autoStartAttempted = true
            RecordingForegroundService.start(this, vibrate = false)
        }

        setContent {
            VoiceDiaryTheme {
                val recordings by repo.recordings.collectAsStateWithLifecycle()
                val coachOverview by repo.coachOverview.collectAsStateWithLifecycle()
                val lifeOverview by repo.lifeOverview.collectAsStateWithLifecycle()
                val footprintRefresh by repo.footprintRefresh.collectAsStateWithLifecycle()
                val healthRefresh by repo.healthRefresh.collectAsStateWithLifecycle()
                val playbackState by player.state.collectAsStateWithLifecycle()
                val uploadProgress by repo.uploadProgress.collectAsStateWithLifecycle()
                val health by repo.health.collectAsStateWithLifecycle()
                val isSyncing by repo.isSyncing.collectAsStateWithLifecycle()
                val isServerConfigured by repo.prefs.isServerConfiguredFlow.collectAsStateWithLifecycle()

                var selectedClientId by remember { mutableStateOf<String?>(null) }
                var showSettings by remember { mutableStateOf(false) }
                var showUpdater by remember { mutableStateOf(false) }
                var showDebugLog by remember { mutableStateOf(false) }

                val selectedEntry: RecordingEntry? = selectedClientId?.let { id ->
                    recordings.firstOrNull { it.clientId == id }
                }

                HomeScreen(
                    recordings = recordings,
                    coachOverview = coachOverview,
                    lifeOverview = lifeOverview,
                    playbackState = playbackState,
                    uploadProgress = uploadProgress,
                    health = health,
                    isSyncing = isSyncing,
                    hasMicPermission = hasMicPermission,
                    hasLocationPermission = hasLocationPermission,
                    hasBackgroundLocation = hasBackgroundLocation,
                    hasActivityPermission = hasActivityPermission,
                    healthConnectAvailable = healthConnectAvailable,
                    hasHealthConnectPermission = hasHealthConnectPermission,
                    hasAppUpdate = latestRelease?.isUpdateAvailable == true,
                    isServerConfigured = isServerConfigured,
                    initialViewMode = repo.prefs.timelineViewMode,
                    onViewModeChanged = { mode -> repo.prefs.timelineViewMode = mode },
                    onToggleRecording = { wantStart ->
                        if (wantStart) {
                            if (!checkMicGranted()) {
                                requestRequiredPermissions()
                            } else {
                                RecordingForegroundService.start(this, vibrate = true)
                            }
                        } else {
                            RecordingForegroundService.stop(this, vibrate = true)
                        }
                    },
                    onSplitNow = { RecordingForegroundService.splitNow(this) },
                    onRequestMicPermission = { requestRequiredPermissions() },
                    onRequestLocationPermission = { requestLocationPermissions() },
                    onRequestBackgroundLocation = { requestBackgroundLocationPermission() },
                    onRequestActivityPermission = { requestActivityPermission() },
                    onRequestHealthConnect = { requestHealthConnectPermissions() },
                    onOpenHealthConnectSettings = { HealthDataCollector.openHealthConnectSettings(this) },
                    onRefresh = { repo.triggerSync(manual = true) },
                    onRefreshCoach = { repo.triggerTelemetrySync() },
                    footprintRefresh = footprintRefresh,
                    onRefreshFootprints = {
                        if (LocationCollector.hasLocationPermission(this)) repo.refreshFootprints()
                        else requestLocationPermissions()
                    },
                    healthRefresh = healthRefresh,
                    onRefreshHealth = { repo.refreshHealthOnly() },
                    onOpenLifeStatus = { repo.triggerTelemetrySync(wakeHealth = true) },
                    onSavePlace = { cat, name -> repo.saveCurrentPlace(cat, name) },
                    onDeletePlace = { id -> repo.deleteSavedPlace(id) },
                    onOpenSettings = { showSettings = true },
                    onOpenUpdater = { showUpdater = true },
                    onOpenDebugLog = { showDebugLog = true },
                    onSelectRecording = { entry ->
                        selectedClientId = entry.clientId
                        repo.triggerTelemetrySync()
                    },
                    onRetryRecording = { entry -> repo.retryRecording(entry) },
                    onRetryRecordingsAll = { entries -> repo.retryRecordingsSequentially(entries) },
                    onTogglePlay = { entry -> player.togglePlay(entry) },
                    onTogglePauseResume = { player.togglePauseResume() },
                    onStopPlayback = { player.stop() },
                    onClearPlaybackError = { player.clearError() },
                    onToggleCoachTask = { id -> repo.toggleCoachTask(id) },
                    onDeleteCoachTask = { id -> repo.deleteCoachTask(id) }
                )

                if (selectedEntry != null) {
                    RecordingDetailSheet(
                        entry = selectedEntry,
                        playbackState = playbackState,
                        uploadProgress = uploadProgress[selectedEntry.clientId],
                        onDismiss = { selectedClientId = null },
                        onTogglePlay = { player.togglePlay(selectedEntry) },
                        onSeek = { ms -> player.seekTo(ms) },
                        onRetry = { repo.retryRecording(selectedEntry) },
                        onOpenDebugLog = {
                            selectedClientId = null
                            showDebugLog = true
                        },
                        onDelete = {
                            if (playbackState.playingClientId == selectedEntry.clientId) {
                                player.stop()
                            }
                            repo.deleteRecording(selectedEntry)
                        }
                    )
                }

                AnimatedVisibility(
                    visible = showSettings,
                    enter = slideInHorizontally(tween(250)) { it },
                    exit = slideOutHorizontally(tween(220)) { it }
                ) {
                    SettingsSheet(
                        repository = repo,
                        latestRelease = latestRelease,
                        onOpenUpdater = {
                            showSettings = false
                            showUpdater = true
                        },
                        onOpenDebugLog = {
                            showSettings = false
                            showDebugLog = true
                        },
                        onDismiss = { showSettings = false },
                        onScreenSecurityChanged = { enabled -> applyScreenSecurity(enabled) },
                        onExcludeFromRecentsChanged = { exclude -> applyExcludeFromRecents(exclude) }
                    )
                }

                if (showUpdater) {
                    UpdateSheet(
                        onReleaseChecked = { info -> latestRelease = info },
                        onDismiss = { showUpdater = false }
                    )
                }

                if (showDebugLog) {
                    DebugLogSheet(
                        onUploadLogs = { entries -> repo.uploadDebugLogs(entries) },
                        onDismiss = { showDebugLog = false }
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        player.setUiVisible(true)
        RecordingStateHolder.isUiForeground = true
        repo.triggerTelemetrySync(wakeHealth = true)
    }

    override fun onStop() {
        player.setUiVisible(false)
        RecordingStateHolder.isUiForeground = false
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        com.halna.voicediary.recording.FootprintService.restoreIfNeeded(this)
        hasMicPermission = checkMicGranted()
        refreshLifePermissionStates()
        repo.triggerSync()
    }

    private fun refreshLifePermissionStates() {
        hasLocationPermission = LocationCollector.hasLocationPermission(this)
        hasBackgroundLocation = LocationCollector.hasBackgroundLocationPermission(this)
        hasActivityPermission = HealthDataCollector.hasActivityRecognitionPermission(this)
        healthConnectAvailable = HealthDataCollector.isHealthConnectAvailable(this)
        if (healthConnectAvailable) {
            lifecycleScope.launch {
                hasHealthConnectPermission = HealthDataCollector.hasAnyHealthConnectPermission(this@MainActivity)
            }
        } else {
            hasHealthConnectPermission = false
        }
    }

    private fun requestLocationPermissions() {
        lifePermissionLauncher.launch(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        )
    }

    private fun requestBackgroundLocationPermission() {
        if (!LocationCollector.hasLocationPermission(this)) {
            requestLocationPermissions()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            lifePermissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        }
    }

    private fun requestActivityPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            lifePermissionLauncher.launch(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION))
        }
    }

    private fun requestHealthConnectPermissions() {
        if (HealthDataCollector.isHealthConnectAvailable(this)) {
            runCatching {
                healthConnectLauncher.launch(HealthDataCollector.HEALTH_CONNECT_PERMISSIONS)
            }.onFailure {
                HealthDataCollector.openHealthConnectSettings(this)
            }
        } else {
            HealthDataCollector.openHealthConnectSettings(this)
        }
    }

    override fun onDestroy() {
        player.stop()
        super.onDestroy()
    }

    private fun checkMicGranted(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestRequiredPermissions() {
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun applyScreenSecurity(enabled: Boolean) {
        if (enabled) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun applyExcludeFromRecents(exclude: Boolean) {
        runCatching {
            val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager ?: return
            am.appTasks.forEach { task ->
                task.setExcludeFromRecents(exclude)
            }
        }
    }
}
