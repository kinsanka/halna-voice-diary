package com.halna.voicediary

import android.app.Application
import android.os.Build
import android.os.Process
import com.halna.voicediary.data.AppDebugLog
import com.halna.voicediary.data.RecordingRepository
import java.io.File

class VoiceDiaryApp : Application() {
    lateinit var repository: RecordingRepository
        private set

    fun hasRepository(): Boolean = ::repository.isInitialized

    override fun onCreate() {
        super.onCreate()
        val isShortcut = currentProcessName().endsWith(":shortcut")
        AppDebugLog.installCrashHandler(this, if (isShortcut) "SHORTCUT" else "MAIN")
        // Keep the isolated :shortcut accessibility process ultra-lightweight
        if (isShortcut) {
            AppDebugLog.recordProcessDiag("SHORTCUT", "Process onCreate (pid=${Process.myPid()})")
            return
        }
        repository = RecordingRepository(this)
        repository.prefs.warmUpAsync()
        repository.wipePlaybackCacheAsync()
        repository.recoverOrphanedPcmFilesAsync()
    }

    private fun currentProcessName(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return getProcessName() ?: ""
        }
        return runCatching {
            File("/proc/self/cmdline").readText().trim('\u0000', ' ', '\n')
        }.getOrDefault("")
    }
}
