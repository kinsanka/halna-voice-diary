package com.halna.voicediary.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.halna.voicediary.VoiceDiaryApp

/**
 * Restores background keep-alive resident service, refreshes the Quick Settings tile,
 * and retries any pending encrypted uploads after device reboot or app update.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }
        val app = context.applicationContext as? VoiceDiaryApp ?: return
        if (app.hasRepository()) {
            val repo = app.repository
            if (repo.prefs.keepAliveEnabled) {
                KeepAliveService.start(context.applicationContext)
            }
            repo.triggerSync()
        }
        QuickRecordTileService.requestSync(context.applicationContext)
    }
}
