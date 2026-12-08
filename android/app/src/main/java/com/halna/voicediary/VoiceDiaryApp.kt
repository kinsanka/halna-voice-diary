package com.halna.voicediary

import android.app.Application
import android.os.Build
import com.halna.voicediary.data.RecordingRepository
import java.io.File

class VoiceDiaryApp : Application() {
    lateinit var repository: RecordingRepository
        private set

    fun hasRepository(): Boolean = ::repository.isInitialized

    override fun onCreate() {
        super.onCreate()
        // Keep the isolated :shortcut accessibility process ultra-lightweight
        if (currentProcessName().endsWith(":shortcut")) {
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
