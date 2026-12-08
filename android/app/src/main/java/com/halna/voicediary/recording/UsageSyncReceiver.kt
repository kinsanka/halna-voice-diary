package com.halna.voicediary.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.halna.voicediary.VoiceDiaryApp

/**
 * Receives lightweight periodic pings from KeepAliveService (`:shortcut`) and triggers an
 * encrypted UsageStats snapshot upload from the main process so Haruna sees phone usage
 * even while the user stays inside other apps.
 */
class UsageSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_SYNC_USAGE) return
        val app = context.applicationContext as? VoiceDiaryApp ?: return
        if (app.hasRepository()) {
            app.repository.triggerUsageSync()
        }
    }

    companion object {
        const val ACTION_SYNC_USAGE = "com.halna.voicediary.action.SYNC_USAGE"
    }
}
